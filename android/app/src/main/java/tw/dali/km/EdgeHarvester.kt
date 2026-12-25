package tw.dali.km

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.util.Base64
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URLEncoder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class NativeSettings(
    val openrouterApiKey: String,
    val geminiApiKey: String,
    val aiProvider: String,
    val geminiModel: String,
    val geminiThinkingLevel: String = "medium",
    val githubPat: String,
    val githubOwner: String,
    val githubRepo: String,
    val githubBranch: String
)

object EdgeHarvester {
    private const val OPENROUTER_MODEL = "openrouter/free"
    private const val DEFAULT_GEMINI_MODEL = "gemini-3.8-flash"
    private const val DEFAULT_THINKING_TIER = "medium"
    private val THINKING_TIERS = listOf("minimal", "low", "medium", "high", "xhigh")
    private val MODEL_THINKING_SUPPORT = linkedMapOf(
        "gemini-helium" to listOf("minimal", "low", "medium", "high", "xhigh"),
        "gemini-3.8-flash" to listOf("low", "medium", "high"),
        "gemini-4-hydrogen" to listOf("low", "medium", "high")
    )
    private const val CHROME_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val http = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(180, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var activeThinkingLevel: String = DEFAULT_THINKING_TIER

    private val YT_CLIENT_STRATEGIES: List<String?> = listOf(
        null,
        "youtube:player_client=android_vr,tv_simply,web",
        "youtube:player_client=tv,ios,android"
    )

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var ytdlReady = false

    @Volatile
    private var ytdlUpdated = false

    @Volatile
    private var ytdlForceUpdated = false

    private fun isYoutubeUrl(url: String): Boolean {
        val low = url.lowercase(Locale.US)
        return low.contains("youtube.com/") || low.contains("youtu.be/")
    }

    internal fun clampThinkingTier(rawModel: String, rawTier: String): String {
        val model = rawModel.trim().replace(Regex("^models/", RegexOption.IGNORE_CASE), "").lowercase()
        val desired = rawTier.trim().lowercase().ifBlank { DEFAULT_THINKING_TIER }
        val supported = MODEL_THINKING_SUPPORT.entries
            .sortedByDescending { it.key.length }
            .firstOrNull { model == it.key || model.startsWith(it.key) }
            ?.value ?: return desired
        if (desired in supported) return desired
        val desiredIdx = THINKING_TIERS.indexOf(desired)
        if (desiredIdx < 0) return desired
        var best = supported.first()
        var bestIdx = THINKING_TIERS.indexOf(best)
        var bestDist = kotlin.math.abs(bestIdx - desiredIdx)
        for (cand in supported.drop(1)) {
            val candIdx = THINKING_TIERS.indexOf(cand)
            val dist = kotlin.math.abs(candIdx - desiredIdx)
            if (dist < bestDist || (dist == bestDist && candIdx < bestIdx)) {
                best = cand
                bestIdx = candIdx
                bestDist = dist
            }
        }
        return best
    }

    private fun buildGenerationConfig(model: String): JSONObject {
        val effectiveTier = clampThinkingTier(model, activeThinkingLevel)
        return JSONObject()
            .put("temperature", 0.2)
            .put("responseMimeType", "application/json")
            .put("thinkingConfig", JSONObject().put("thinkingLevel", effectiveTier))
    }

    @Synchronized
    fun ensureInitialized(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        if (!ytdlReady) {
            YoutubeDL.getInstance().init(ctx)
            FFmpeg.getInstance().init(ctx)
            ytdlReady = true
        }
        if (!ytdlUpdated) {
            ytdlUpdated = true
            try {
                YoutubeDL.getInstance().updateYoutubeDL(
                    ctx,
                    YoutubeDL.UpdateChannel._NIGHTLY
                )
            } catch (_: Exception) {
                try {
                    YoutubeDL.getInstance().updateYoutubeDL(
                        ctx,
                        YoutubeDL.UpdateChannel._STABLE
                    )
                } catch (_: Exception) {
                    // Ignore update failures (e.g. offline or rate limit) and continue
                }
            }
        }
    }

    @Synchronized
    private fun tryForceUpdateYtDlpNightly(): Boolean {
        if (ytdlForceUpdated) return false
        val ctx = appContext ?: return false
        ytdlForceUpdated = true
        return try {
            YoutubeDL.getInstance().updateYoutubeDL(ctx, YoutubeDL.UpdateChannel._NIGHTLY)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun cancel(processId: String?) {
        if (!processId.isNullOrBlank()) {
            try {
                YoutubeDL.getInstance().destroyProcessById(processId)
            } catch (_: Exception) {
            }
            for (call in http.dispatcher.queuedCalls()) {
                if (call.request().tag() == processId) call.cancel()
            }
            for (call in http.dispatcher.runningCalls()) {
                if (call.request().tag() == processId) call.cancel()
            }
        }
    }

    private fun checkCancelled(cancelled: AtomicBoolean) {
        if (cancelled.get() || Thread.currentThread().isInterrupted) {
            throw CancellationException("使用者已手動停止分析。")
        }
    }

    fun processUrl(
        context: Context,
        settings: NativeSettings,
        payloadJson: String,
        processId: String,
        cancelled: AtomicBoolean,
        onProgress: (stage: String, message: String) -> Unit
    ) {
        val geminiKey = settings.geminiApiKey.trim()
        val openrouterKey = settings.openrouterApiKey.trim()

        val payload = JSONObject(payloadJson)
        val sourceType = payload.optString("source_type", "youtube")
        val sourceUrl = payload.optString("source_url", "").trim()
        val userSummary = payload.optString("user_summary", "").trim()
        val customTitle = payload.optString("title", "").trim()
        val detailLevel = payload.optString("detail_level", "detailed")
        val tagsArr = payload.optJSONArray("tags") ?: JSONArray()

        val aiProvider = payload.optString("ai_provider", settings.aiProvider)
            .ifBlank { settings.aiProvider }
            .ifBlank { "gemini" }
        val geminiModel = payload.optString("gemini_model", settings.geminiModel)
            .ifBlank { settings.geminiModel }
            .ifBlank { DEFAULT_GEMINI_MODEL }
        val geminiThinkingLevel = clampThinkingTier(
            geminiModel,
            payload.optString("gemini_thinking_level", settings.geminiThinkingLevel)
                .trim()
                .lowercase()
                .ifBlank { settings.geminiThinkingLevel.ifBlank { "medium" } }
        )
        activeThinkingLevel = geminiThinkingLevel

        if (aiProvider == "openrouter") {
            if (openrouterKey.isBlank()) {
                onProgress("error", "請先在「04 設定」填入 OpenRouter API Key！")
                return
            }
        } else {
            if (geminiKey.isBlank()) {
                onProgress("error", "請先在「04 設定」填入 Gemini API Key！")
                return
            }
        }

        if (settings.githubPat.isBlank() || settings.githubOwner.isBlank()) {
            onProgress("error", "請先在「04 設定」填入 GitHub PAT 與帳號！")
            return
        }

        val workDir = File(context.cacheDir, "harvester_${System.currentTimeMillis()}").apply { mkdirs() }
        val startTimeMs = System.currentTimeMillis()
        try {
            checkCancelled(cancelled)

            val tz = TimeZone.getTimeZone("Asia/Taipei")
            val now = Date()
            val noteId = generateNoteId(sourceUrl, now, tz)
            val monthDir = SimpleDateFormat("yyyy-MM", Locale.US).apply { timeZone = tz }.format(now)
            val createdAt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'+08:00'", Locale.US)
                .apply { timeZone = tz }
                .format(now)

            val lowUrl = sourceUrl.lowercase(Locale.US)
            val isXUrl = lowUrl.contains("x.com/") || lowUrl.contains("twitter.com/")
            val isThreadsUrl = lowUrl.contains("threads.com/") || lowUrl.contains("threads.net/")
            val isFbUrl = lowUrl.contains("facebook.com/") || lowUrl.contains("fb.watch/")
            val isPureIgUrl = lowUrl.contains("instagram.com/")
            val isIgUrl = isPureIgUrl || isFbUrl
            val effectiveSourceType = when {
                isXUrl -> "x"
                isThreadsUrl -> "threads"
                isFbUrl -> "facebook"
                isPureIgUrl -> "ig_video"
                else -> sourceType
            }

            var structured = JSONObject()
            var keyFrames = JSONArray()
            var usedProvider = if (aiProvider == "openrouter") "openrouter" else "gemini"
            var usedModel = if (aiProvider == "openrouter") OPENROUTER_MODEL else geminiModel
            var oembedTitle = ""
            var coverImage = ""
            var handled = false
            var hasVideoContent = false

            if (isXUrl) {
                onProgress("fetching", "正在手機端直連擷取 X (Twitter) 推文與影片...")
                val xPost = fetchXPostData(sourceUrl)
                checkCancelled(cancelled)
                val author = xPost.optString("author", "")
                val tweetText = xPost.optString("text", "")
                val xVideoUrl = xPost.optString("video_url", "")
                coverImage = xPost.optString("cover_image", "")
                oembedTitle = if (author.isNotBlank()) "$author: ${tweetText.take(36)}" else tweetText.take(40)

                if (xVideoUrl.isNotBlank() && geminiKey.isNotBlank()) {
                    onProgress("downloading", "偵測到 X 推文附帶影片，正在下載至手機...")
                    val xVideoFile = downloadDirectMp4(xVideoUrl, File(workDir, "x_video.mp4"), cancelled)
                    if (xVideoFile != null) {
                        hasVideoContent = true
                        usedProvider = "gemini"
                        usedModel = geminiModel
                        onProgress("gemini", "上傳 X 影片至 Gemini ($geminiModel) 進行多模態分析...")
                        val fileUri = uploadToGeminiFileApi(xVideoFile, geminiKey, processId, cancelled)
                        checkCancelled(cancelled)
                        val combinedSummary = listOf(
                            if (author.isNotBlank()) "推文作者：$author" else "",
                            if (tweetText.isNotBlank()) "推文內容：$tweetText" else "",
                            userSummary
                        ).filter { it.isNotBlank() }.joinToString("\n")
                        structured = analyzeMediaWithGemini(
                            fileUri = fileUri,
                            apiKey = geminiKey,
                            model = geminiModel,
                            userSummary = combinedSummary,
                            detailLevel = detailLevel,
                            processId = processId
                        )
                        checkCancelled(cancelled)
                        onProgress("keyframes", "依 AI 時間戳在本機擷取重點畫面...")
                        ensureInitialized(context)
                        val keyPoints = structured.optJSONArray("key_points") ?: JSONArray()
                        keyFrames = extractKeyFrames(xVideoFile, keyPoints, workDir, noteId, monthDir)
                        handled = true
                    }
                }

                if (!handled) {
                    val fullText = listOf(
                        if (author.isNotBlank()) "作者：$author" else "",
                        tweetText
                    ).filter { it.isNotBlank() }.joinToString("\n\n")
                    if (fullText.isBlank()) {
                        throw IllegalStateException("無法擷取此 X 貼文內容，請確認貼文是否為公開。")
                    }
                    onProgress("gemini", "已取得 X 推文內容，正在進行結構化分析...")
                    structured = if (aiProvider == "openrouter") {
                        analyzeTextWithOpenRouter(
                            transcriptText = fullText,
                            titleHint = customTitle.ifBlank { oembedTitle },
                            apiKey = openrouterKey,
                            userSummary = userSummary,
                            detailLevel = detailLevel,
                            processId = processId,
                            isVideoSource = false
                        )
                    } else {
                        analyzeTextWithGemini(
                            transcriptText = fullText,
                            titleHint = customTitle.ifBlank { oembedTitle },
                            apiKey = geminiKey,
                            model = geminiModel,
                            userSummary = userSummary,
                            detailLevel = detailLevel,
                            processId = processId,
                            isVideoSource = false
                        )
                    }
                    handled = true
                }
            } else if (isThreadsUrl) {
                onProgress("fetching", "正在手機端擷取 Threads 貼文內容...")
                val og = fetchMetaOpenGraph(sourceUrl)
                checkCancelled(cancelled)
                val ogTitle = og.first
                val ogDesc = og.second
                if (og.third.isNotBlank()) coverImage = og.third
                oembedTitle = ogTitle
                val fullText = listOf(ogTitle, ogDesc).filter { it.isNotBlank() }.joinToString("\n\n")
                if (ogDesc.isBlank() && fullText.isBlank()) {
                    throw IllegalStateException("無法擷取此 Threads 貼文內容，請確認貼文是否為公開。")
                }
                onProgress("gemini", "已取得 Threads 貼文，正在進行結構化分析...")
                structured = if (aiProvider == "openrouter") {
                    analyzeTextWithOpenRouter(
                        transcriptText = fullText,
                        titleHint = customTitle.ifBlank { ogTitle },
                        apiKey = openrouterKey,
                        userSummary = userSummary,
                        detailLevel = detailLevel,
                        processId = processId,
                        isVideoSource = false
                    )
                } else {
                    analyzeTextWithGemini(
                        transcriptText = fullText,
                        titleHint = customTitle.ifBlank { ogTitle },
                        apiKey = geminiKey,
                        model = geminiModel,
                        userSummary = userSummary,
                        detailLevel = detailLevel,
                        processId = processId,
                        isVideoSource = false
                    )
                }
                handled = true
            }

            if (!handled) {
                // 1. 3-Layer subtitle extraction: (A) Direct Watch HTML, (B) InnerTube Android/iOS API, (C) yt-dlp
                var subtitleText = ""
                var scrapedTitle = ""
                val videoId = extractYoutubeVideoId(sourceUrl)
                if (videoId != null) {
                    onProgress("fetching", "正在直連擷取 YouTube 字幕與影片資訊...")
                    val direct = tryFetchYoutubeCaptionsDirect(videoId, processId)
                    subtitleText = direct.first
                    scrapedTitle = direct.second
                    checkCancelled(cancelled)
                }

                var igOgDesc = ""
                if (isIgUrl) {
                    onProgress("fetching", "正在擷取 Instagram 貼文說明與影片...")
                    val igOg = fetchMetaOpenGraph(sourceUrl)
                    if (igOg.first.isNotBlank()) scrapedTitle = igOg.first
                    igOgDesc = igOg.second
                    if (igOg.third.isNotBlank()) coverImage = igOg.third
                    checkCancelled(cancelled)
                }

                if (subtitleText.isBlank() && !isIgUrl) {
                    onProgress("fetching", "初始化手機端 yt-dlp 與 FFmpeg 引擎嘗試擷取字幕...")
                    ensureInitialized(context)
                    checkCancelled(cancelled)
                    subtitleText = tryExtractSubtitlesYtDlp(sourceUrl, workDir, processId)
                    checkCancelled(cancelled)
                }

                oembedTitle = scrapedTitle.ifBlank {
                    if (videoId != null) fetchYoutubeOembedTitle(sourceUrl, processId) else ""
                }
                checkCancelled(cancelled)

                if (subtitleText.isNotBlank()) {
                    val engineLabel = if (aiProvider == "openrouter") {
                        "OpenRouter ($OPENROUTER_MODEL)"
                    } else {
                        "Gemini ($geminiModel)"
                    }
                    onProgress("gemini", "已取得字幕，使用 $engineLabel 進行結構化分析...")
                    structured = if (aiProvider == "openrouter") {
                        analyzeTextWithOpenRouter(
                            transcriptText = subtitleText,
                            titleHint = customTitle.ifBlank { oembedTitle },
                            apiKey = openrouterKey,
                            userSummary = userSummary,
                            detailLevel = detailLevel,
                            processId = processId
                        )
                    } else {
                        analyzeTextWithGemini(
                            transcriptText = subtitleText,
                            titleHint = customTitle.ifBlank { oembedTitle },
                            apiKey = geminiKey,
                            model = geminiModel,
                            userSummary = userSummary,
                            detailLevel = detailLevel,
                            processId = processId
                        )
                    }
                    structured.put("transcript", buildTranscriptFromSubtitles(subtitleText))
                    hasVideoContent = true
                    if (videoId != null) {
                        checkCancelled(cancelled)
                        onProgress("keyframes", "依 AI 時間戳擷取 YouTube 重點畫面（最多 20 張）...")
                        ensureInitialized(context)
                        val keyPoints = structured.optJSONArray("key_points") ?: JSONArray()
                        val canonicalUrl = "https://www.youtube.com/watch?v=$videoId"
                        val kfPair = extractYoutubeKeyFramesForSubtitlePath(
                            sourceUrl = canonicalUrl,
                            videoId = videoId,
                            keyPoints = keyPoints,
                            workDir = workDir,
                            noteId = noteId,
                            monthDir = monthDir,
                            processId = processId,
                            cancelled = cancelled
                        )
                        keyFrames = kfPair.first
                        if (kfPair.second.isNotBlank()) {
                            val prevNote = structured.optString("limited_note", "").trim()
                            structured.put(
                                "limited_note",
                                listOf(prevNote, kfPair.second).filter { it.isNotBlank() }.joinToString("；")
                            )
                        }
                    }
                } else {
                    // 2. Fallback: Gemini native YouTube URL multimodal analysis (no download required)
                    if (geminiKey.isBlank()) {
                        throw IllegalStateException("此影片無公開字幕，需使用 Gemini API 進行多模態分析，請先在「04 設定」填入 Gemini API Key。")
                    }
                    hasVideoContent = true
                    usedProvider = "gemini"
                    usedModel = geminiModel
                    var directYtDone = false
                    var directYtErr = ""
                    if (videoId != null) {
                        val canonicalUrl = "https://www.youtube.com/watch?v=$videoId"
                        onProgress("gemini", "此影片無公開字幕，直接交由 Gemini ($geminiModel) 多模態分析 YouTube 連結...")
                        try {
                            structured = analyzeYoutubeUrlDirectlyWithGemini(
                                youtubeUrl = canonicalUrl,
                                titleHint = customTitle.ifBlank { oembedTitle },
                                apiKey = geminiKey,
                                model = geminiModel,
                                userSummary = userSummary,
                                detailLevel = detailLevel,
                                processId = processId
                            )
                            directYtDone = true
                            checkCancelled(cancelled)
                            onProgress("keyframes", "依 AI 時間戳擷取 YouTube 重點畫面（最多 20 張）...")
                            ensureInitialized(context)
                            val keyPoints = structured.optJSONArray("key_points") ?: JSONArray()
                            val kfPair = extractYoutubeKeyFramesForSubtitlePath(
                                sourceUrl = canonicalUrl,
                                videoId = videoId,
                                keyPoints = keyPoints,
                                workDir = workDir,
                                noteId = noteId,
                                monthDir = monthDir,
                                processId = processId,
                                cancelled = cancelled
                            )
                            keyFrames = kfPair.first
                            if (kfPair.second.isNotBlank()) {
                                val prevNote = structured.optString("limited_note", "").trim()
                                structured.put(
                                    "limited_note",
                                    listOf(prevNote, kfPair.second).filter { it.isNotBlank() }.joinToString("；")
                                )
                            }
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            directYtErr = e.message ?: "Gemini 直讀失敗"
                        }
                    }

                    if (!directYtDone) {
                        val dlUrl = if (videoId != null) "https://www.youtube.com/watch?v=$videoId" else sourceUrl
                        onProgress(
                            "downloading",
                            if (directYtErr.isNotBlank()) "Gemini 直讀受限，改用手機端下載影片（<=480p）..."
                            else "此影片無公開字幕，改用手機端下載影片（<=480p）..."
                        )
                        ensureInitialized(context)
                        checkCancelled(cancelled)
                        var isAudioOnly = false
                        var videoDlErr = ""
                        var mediaFile = try {
                            downloadVideoWithYtDlp(dlUrl, workDir, processId)
                        } catch (e: Exception) {
                            videoDlErr = e.message ?: "影片下載失敗"
                            null
                        }
                        var audioDlErr = ""
                        if (mediaFile == null && !isIgUrl) {
                            checkCancelled(cancelled)
                            onProgress("downloading", "影片下載受限，改為下載純音訊進行語音分析...")
                            mediaFile = try {
                                downloadAudioWithYtDlp(dlUrl, workDir, processId)
                            } catch (e: Exception) {
                                audioDlErr = e.message ?: "音訊下載失敗"
                                null
                            }
                            if (mediaFile != null) isAudioOnly = true
                        }
                        if (mediaFile == null) {
                            if (isIgUrl && igOgDesc.isNotBlank()) {
                                hasVideoContent = false
                                onProgress("gemini", "無法下載 IG/FB 影片，改以貼文說明進行結構化分析...")
                                val igText = listOf(scrapedTitle, igOgDesc).filter { it.isNotBlank() }.joinToString("\n\n")
                                structured = analyzeTextWithGemini(
                                    transcriptText = igText,
                                    titleHint = customTitle.ifBlank { scrapedTitle },
                                    apiKey = geminiKey,
                                    model = geminiModel,
                                    userSummary = userSummary,
                                    detailLevel = detailLevel,
                                    processId = processId,
                                    isVideoSource = false
                                )
                            } else {
                                val detail = listOf(
                                    if (directYtErr.isNotBlank()) "Gemini 直讀：$directYtErr" else "",
                                    if (videoDlErr.isNotBlank()) "影片下載：${videoDlErr.take(120)}" else "",
                                    if (audioDlErr.isNotBlank()) "音訊下載：${audioDlErr.take(120)}" else ""
                                ).filter { it.isNotBlank() }.joinToString(" | ")
                                throw IllegalStateException("無法分析或下載此影片（${detail.ifBlank { "請確認連結是否公開有效" }}）")
                            }
                        } else {
                            checkCancelled(cancelled)
                            onProgress(
                                "gemini",
                                if (isAudioOnly) "上傳音訊至 Gemini ($geminiModel) 進行語音結構化分析..."
                                else "上傳影片至 Gemini ($geminiModel) 進行多模態聽覺+視覺分析..."
                            )
                            val fileUri = uploadToGeminiFileApi(mediaFile, geminiKey, processId, cancelled)
                            checkCancelled(cancelled)
                            val combinedSummary = if (igOgDesc.isNotBlank()) {
                                listOf("IG 貼文說明：$igOgDesc", userSummary).filter { it.isNotBlank() }.joinToString("\n")
                            } else {
                                userSummary
                            }
                            structured = analyzeMediaWithGemini(
                                fileUri = fileUri,
                                apiKey = geminiKey,
                                model = geminiModel,
                                userSummary = combinedSummary,
                                detailLevel = detailLevel,
                                processId = processId
                            )

                            checkCancelled(cancelled)
                            if (!isAudioOnly) {
                                onProgress("keyframes", "依 AI 時間戳在本機擷取重點畫面...")
                                val keyPoints = structured.optJSONArray("key_points") ?: JSONArray()
                                keyFrames = extractKeyFrames(mediaFile, keyPoints, workDir, noteId, monthDir)
                            }
                        }
                    }
                }
            }

            if (!hasVideoContent && keyFrames.length() == 0 && effectiveSourceType in setOf("x", "threads", "facebook", "article")) {
                stripNonVideoTimestamps(structured)
            }

            checkCancelled(cancelled)
            onProgress("uploading", "正在同步筆記與素材至 GitHub Vault...")
            val rawAssets = JSONArray()
            for (i in 0 until keyFrames.length()) {
                checkCancelled(cancelled)
                val kf = keyFrames.getJSONObject(i)
                val localFile = File(kf.getString("_local_path"))
                val repoAssetPath = "assets/$monthDir/${localFile.name}"
                putGitHubFile(
                    settings = settings,
                    repoPath = repoAssetPath,
                    bytes = localFile.readBytes(),
                    commitMsg = "feat(edge): add keyframe ${localFile.name}",
                    processId = processId
                )
                rawAssets.put(kf.getString("image_path"))
                kf.remove("_local_path")
            }

            val rawTranscriptArr = structured.optJSONArray("transcript")
            if (rawTranscriptArr != null && needsZhTwTranslation(rawTranscriptArr)) {
                checkCancelled(cancelled)
                onProgress("gemini", "偵測到英文逐字稿，正在自動翻譯為繁體中文...")
                val translatedArr = translateTranscriptEntries(
                    entries = rawTranscriptArr,
                    aiProvider = aiProvider,
                    geminiKey = geminiKey,
                    geminiModel = geminiModel,
                    openrouterKey = openrouterKey,
                    processId = processId,
                    cancelled = cancelled
                )
                structured.put("transcript", translatedArr)
            }

            val totalTokens = structured.optInt("_total_tokens", 0)
            val tokenEstimated = structured.optBoolean("_token_estimated", totalTokens == 0)
            structured.remove("_total_tokens")
            structured.remove("_token_estimated")
            val durationMs = (System.currentTimeMillis() - startTimeMs).coerceAtLeast(1L)
            val executionStats = JSONObject()
                .put("provider", usedProvider)
                .put("model", usedModel)
                .put("duration_ms", durationMs)
                .put("total_tokens", totalTokens)
                .put("token_estimated", tokenEstimated)

            val finalTitle = customTitle
                .ifBlank { structured.optString("title", "") }
                .ifBlank { oembedTitle }
                .ifBlank { "手機端影音筆記" }
            val finalCat = structured.optString("category", "影音筆記").ifBlank { "影音筆記" }
            val mergedTags = mergeTags(tagsArr, structured.optJSONArray("tags")).toMutableList().apply {
                if (lowUrl.contains("/shorts/") && none { it.equals("Shorts", ignoreCase = true) }) {
                    add("Shorts")
                }
            }

            val noteMd = buildStructuredMarkdown(
                noteId = noteId,
                title = finalTitle,
                sourceType = effectiveSourceType,
                category = finalCat,
                tags = mergedTags,
                sourceUrl = sourceUrl,
                rawAssets = rawAssets,
                userSummary = userSummary,
                createdAt = createdAt,
                structured = structured,
                keyFrames = keyFrames,
                executionStats = executionStats,
                coverImage = coverImage
            )

            checkCancelled(cancelled)
            putGitHubFile(
                settings = settings,
                repoPath = "notes/$noteId.md",
                bytes = noteMd.toByteArray(Charsets.UTF_8),
                commitMsg = "feat(edge): ingest $noteId via Android Edge Harvester",
                processId = processId
            )

            val indexUpdated = updateSearchIndexImmediate(
                settings = settings,
                noteId = noteId,
                title = finalTitle,
                sourceType = effectiveSourceType,
                category = finalCat,
                tags = mergedTags,
                sourceUrl = sourceUrl,
                rawAssets = rawAssets,
                userSummary = userSummary,
                oneLineSummary = structured.optString("one_line_summary", ""),
                hasKeyframes = keyFrames.length() > 0,
                hasTranscript = (structured.optJSONArray("transcript")?.length() ?: 0) > 0,
                createdAt = createdAt,
                structured = structured,
                processId = processId
            )
            if (!indexUpdated) {
                triggerRebuildIndex(settings, processId)
            }
            val kfNote = if (keyFrames.length() > 0) "與 ${keyFrames.length()} 張重點畫面" else ""
            onProgress("done", "完成！筆記「$finalTitle」$kfNote 已同步至知識庫。")
        } catch (ce: CancellationException) {
            onProgress("cancelled", ce.message ?: "使用者已手動停止分析。")
        } catch (e: Exception) {
            if (cancelled.get()) {
                onProgress("cancelled", "使用者已手動停止分析。")
            } else {
                onProgress("error", "手機端處理失敗：${e.message ?: "未知錯誤"}")
            }
        } finally {
            workDir.deleteRecursively()
        }
    }

    private fun fetchXPostData(url: String): JSONObject {
        val m = Regex("""https?://(?:www\.|mobile\.)?(?:x\.com|twitter\.com)/[^/]+/status/(\d+)""").find(url.trim())
            ?: throw IllegalArgumentException("無法從 X 網址解析推文 ID：$url")
        val tweetId = m.groupValues[1]

        // 1. Try Syndication API
        try {
            val req = Request.Builder()
                .url("https://cdn.syndication.twimg.com/tweet-result?id=$tweetId&lang=zh-tw&token=x")
                .addHeader("User-Agent", CHROME_UA)
                .get()
                .build()
            http.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val data = JSONObject(resp.body?.string() ?: "{}")
                    val text = data.optString("text", "").trim()
                    if (text.isNotBlank()) {
                        val user = data.optJSONObject("user") ?: JSONObject()
                        val author = "${user.optString("name", "")} (@${user.optString("screen_name", "")})".trim()
                        var fullText = text
                        val quoted = data.optJSONObject("quoted_tweet")
                        if (quoted != null && quoted.optString("text", "").isNotBlank()) {
                            val qUser = quoted.optJSONObject("user")?.optString("screen_name", "") ?: ""
                            fullText += "\n\n[引用 @$qUser]: ${quoted.optString("text", "")}"
                        }
                        var videoUrl = ""
                        val variants = data.optJSONObject("video")?.optJSONArray("variants")
                        if (variants != null) {
                            for (i in 0 until variants.length()) {
                                val v = variants.optJSONObject(i) ?: continue
                                if (v.optString("type") == "video/mp4" && v.optString("src").isNotBlank()) {
                                    videoUrl = v.optString("src")
                                }
                            }
                        }
                        var coverImg = ""
                        val photos = data.optJSONArray("photos")
                        if (photos != null && photos.length() > 0) {
                            coverImg = photos.optJSONObject(0)?.optString("url", "") ?: ""
                        }
                        if (coverImg.isBlank()) {
                            coverImg = data.optJSONObject("video")?.optString("poster", "") ?: ""
                        }
                        return JSONObject()
                            .put("author", author)
                            .put("text", fullText)
                            .put("video_url", videoUrl)
                            .put("cover_image", coverImg)
                    }
                }
            }
        } catch (_: Exception) {
        }

        // 2. Fallback to FxTwitter API
        try {
            val req = Request.Builder()
                .url("https://api.fxtwitter.com/status/$tweetId")
                .addHeader("User-Agent", CHROME_UA)
                .get()
                .build()
            http.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val tweet = JSONObject(resp.body?.string() ?: "{}").optJSONObject("tweet")
                    val text = tweet?.optString("text", "")?.trim() ?: ""
                    if (tweet != null && text.isNotBlank()) {
                        val authorObj = tweet.optJSONObject("author") ?: JSONObject()
                        val author = "${authorObj.optString("name", "")} (@${authorObj.optString("screen_name", "")})".trim()
                        var videoUrl = ""
                        val videos = tweet.optJSONObject("media")?.optJSONArray("videos")
                        if (videos != null && videos.length() > 0) {
                            videoUrl = videos.optJSONObject(0)?.optString("url", "") ?: ""
                        }
                        var coverImg = ""
                        val photos = tweet.optJSONObject("media")?.optJSONArray("photos")
                        if (photos != null && photos.length() > 0) {
                            coverImg = photos.optJSONObject(0)?.optString("url", "") ?: ""
                        }
                        if (coverImg.isBlank() && videos != null && videos.length() > 0) {
                            coverImg = videos.optJSONObject(0)?.optString("thumbnail_url", "") ?: ""
                        }
                        return JSONObject()
                            .put("author", author)
                            .put("text", text)
                            .put("video_url", videoUrl)
                            .put("cover_image", coverImg)
                    }
                }
            }
        } catch (_: Exception) {
        }

        throw IllegalStateException("無法從 X/Twitter 擷取推文 $tweetId，請確認貼文是否公開。")
    }

    private fun downloadDirectMp4(videoUrl: String, destFile: File, cancelled: AtomicBoolean): File? {
        return try {
            val req = Request.Builder()
                .url(videoUrl)
                .addHeader("User-Agent", CHROME_UA)
                .get()
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body ?: return null
                var total = 0L
                body.byteStream().use { input ->
                    destFile.outputStream().use { out ->
                        val buf = ByteArray(32768)
                        while (true) {
                            checkCancelled(cancelled)
                            val n = input.read(buf)
                            if (n <= 0) break
                            total += n
                            if (total > 48L * 1024L * 1024L) {
                                destFile.delete()
                                return null
                            }
                            out.write(buf, 0, n)
                        }
                    }
                }
            }
            if (destFile.exists() && destFile.length() > 1024L) destFile else null
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchMetaOpenGraph(url: String): Triple<String, String, String> {
        return try {
            val req = Request.Builder()
                .url(url)
                .addHeader("User-Agent", "facebookexternalhit/1.1")
                .addHeader("Accept-Language", "zh-TW,zh;q=0.9,en-US;q=0.8,en;q=0.7")
                .get()
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return Triple("", "", "")
                val html = resp.body?.string() ?: return Triple("", "", "")
                val title = extractMetaContent(html, "og:title")
                val desc = extractMetaContent(html, "og:description")
                    .ifBlank { extractMetaContent(html, "description", "name") }
                val img = extractMetaContent(html, "og:image")
                Triple(title, desc, img)
            }
        } catch (_: Exception) {
            Triple("", "", "")
        }
    }

    private fun extractMetaContent(html: String, prop: String, attr: String = "property"): String {
        val esc = Regex.escape(prop)
        val p1 = Regex("""<meta[^>]*\b$attr\s*=\s*["']$esc["'][^>]*\bcontent\s*=\s*["']([^"']*)["'][^>]*>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        val p2 = Regex("""<meta[^>]*\bcontent\s*=\s*["']([^"']*)["'][^>]*\b$attr\s*=\s*["']$esc["'][^>]*>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        val raw = p1.find(html)?.groupValues?.get(1) ?: p2.find(html)?.groupValues?.get(1) ?: return ""
        return unescapeHtml(raw).trim()
    }

    private fun extractYoutubeVideoId(url: String): String? {
        val patterns = listOf(
            Regex("""(?:youtube\.com/watch\?.*?v=|youtu\.be/|youtube\.com/shorts/|youtube\.com/live/|youtube\.com/embed/)([A-Za-z0-9_-]{11})""")
        )
        for (p in patterns) {
            val m = p.find(url)
            if (m != null) return m.groupValues[1]
        }
        return null
    }

    private fun tryFetchYoutubeCaptionsDirect(videoId: String, processId: String): Pair<String, String> {
        // Layer 1: Watch page ytInitialPlayerResponse
        try {
            val req = Request.Builder()
                .url("https://www.youtube.com/watch?v=$videoId&hl=zh-TW")
                .addHeader("User-Agent", CHROME_UA)
                .addHeader("Accept-Language", "zh-TW,zh;q=0.9,en;q=0.8")
                .tag(processId)
                .get()
                .build()
            val html = http.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.string() ?: "" else ""
            }
            val playerJson = extractBalancedJsonAfterMarker(html, "ytInitialPlayerResponse = ")
                ?: extractBalancedJsonAfterMarker(html, "\"ytInitialPlayerResponse\":")
            if (playerJson != null) {
                val res = parseCaptionsFromPlayerJson(playerJson, processId)
                if (res.first.isNotBlank()) return res
                val titleOnly = res.second
                // Layer 2 fallback even if title was found
                val innerRes = tryFetchYoutubeCaptionsInnerTube(videoId, processId)
                if (innerRes.first.isNotBlank()) {
                    return Pair(innerRes.first, innerRes.second.ifBlank { titleOnly })
                }
                if (titleOnly.isNotBlank()) return Pair("", titleOnly)
            }
        } catch (_: Exception) {
        }

        // Layer 2: InnerTube ANDROID client
        return tryFetchYoutubeCaptionsInnerTube(videoId, processId)
    }

    private fun tryFetchYoutubeCaptionsInnerTube(videoId: String, processId: String): Pair<String, String> {
        val clients = listOf(
            Triple(
                "ANDROID",
                "20.10.38",
                "com.google.android.youtube/20.10.38 (Linux; U; Android 15; zh_TW)"
            ),
            Triple(
                "IOS",
                "20.10.4",
                "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_1 like Mac OS X)"
            )
        )
        var fallbackTitle = ""
        for ((clientName, clientVersion, userAgent) in clients) {
            try {
                val body = JSONObject()
                    .put("videoId", videoId)
                    .put(
                        "context",
                        JSONObject().put(
                            "client",
                            JSONObject()
                                .put("clientName", clientName)
                                .put("clientVersion", clientVersion)
                                .put("hl", "zh-TW")
                                .put("gl", "TW")
                        )
                    )
                val req = Request.Builder()
                    .url("https://www.youtube.com/youtubei/v1/player?prettyPrint=false")
                    .addHeader("User-Agent", userAgent)
                    .addHeader("Content-Type", "application/json")
                    .tag(processId)
                    .post(body.toString().toRequestBody("application/json".toMediaType()))
                    .build()
                val jsonStr = http.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) resp.body?.string() ?: "" else ""
                }
                if (jsonStr.isBlank()) continue
                val res = parseCaptionsFromPlayerJson(JSONObject(jsonStr), processId)
                if (res.first.isNotBlank()) return res
                if (fallbackTitle.isBlank() && res.second.isNotBlank()) fallbackTitle = res.second
            } catch (_: Exception) {
            }
        }
        return Pair("", fallbackTitle)
    }

    private fun extractBalancedJsonAfterMarker(source: String, marker: String): JSONObject? {
        val idx = source.indexOf(marker)
        if (idx < 0) return null
        val start = source.indexOf('{', idx + marker.length)
        if (start < 0) return null
        var depth = 0
        var inString = false
        var escape = false
        for (i in start until source.length) {
            val c = source[i]
            if (inString) {
                if (escape) {
                    escape = false
                } else if (c == '\\') {
                    escape = true
                } else if (c == '"') {
                    inString = false
                }
            } else {
                when (c) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) {
                            return try {
                                JSONObject(source.substring(start, i + 1))
                            } catch (_: Exception) {
                                null
                            }
                        }
                    }
                }
            }
        }
        return null
    }

    private fun parseCaptionsFromPlayerJson(player: JSONObject, processId: String): Pair<String, String> {
        val title = player.optJSONObject("videoDetails")?.optString("title", "")?.trim() ?: ""
        val tracks = player.optJSONObject("captions")
            ?.optJSONObject("playerCaptionsTracklistRenderer")
            ?.optJSONArray("captionTracks")
            ?: return Pair("", title)
        if (tracks.length() == 0) return Pair("", title)

        val preferred = listOf("zh-TW", "zh-Hant", "zh-HK", "zh-Hans", "zh", "en", "en-US", "ja")
        var chosenBaseUrl = ""
        for (lang in preferred) {
            for (i in 0 until tracks.length()) {
                val t = tracks.getJSONObject(i)
                val code = t.optString("languageCode", "")
                if (code.equals(lang, ignoreCase = true) || code.startsWith("$lang-", ignoreCase = true)) {
                    chosenBaseUrl = t.optString("baseUrl", "")
                    if (chosenBaseUrl.isNotBlank()) break
                }
            }
            if (chosenBaseUrl.isNotBlank()) break
        }
        if (chosenBaseUrl.isBlank()) {
            chosenBaseUrl = tracks.getJSONObject(0).optString("baseUrl", "")
        }
        if (chosenBaseUrl.isBlank()) return Pair("", title)

        // Try json3 first, then raw XML
        val json3Url = if (chosenBaseUrl.contains("fmt=")) chosenBaseUrl else "$chosenBaseUrl&fmt=json3"
        try {
            val req = Request.Builder()
                .url(json3Url)
                .addHeader("User-Agent", CHROME_UA)
                .tag(processId)
                .get()
                .build()
            val raw = http.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.string() ?: "" else ""
            }
            val parsed = parseJson3String(raw)
            if (parsed.isNotBlank()) return Pair(parsed, title)
        } catch (_: Exception) {
        }

        // Fallback to timedtext XML
        try {
            val req = Request.Builder()
                .url(chosenBaseUrl)
                .addHeader("User-Agent", CHROME_UA)
                .tag(processId)
                .get()
                .build()
            val xml = http.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.string() ?: "" else ""
            }
            val parsed = parseCaptionXmlString(xml)
            if (parsed.isNotBlank()) return Pair(parsed, title)
        } catch (_: Exception) {
        }

        return Pair("", title)
    }

    private fun fetchYoutubeOembedTitle(url: String, processId: String): String {
        if (!url.contains("youtube.com") && !url.contains("youtu.be")) return ""
        return try {
            val encoded = URLEncoder.encode(url, "UTF-8")
            val req = Request.Builder()
                .url("https://www.youtube.com/oembed?url=$encoded&format=json")
                .tag(processId)
                .get()
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return ""
                val body = resp.body?.string() ?: return ""
                JSONObject(body).optString("title", "").trim()
            }
        } catch (_: Exception) {
            ""
        }
    }

    private fun tryExtractSubtitlesYtDlp(url: String, outDir: File, processId: String): String {
        return try {
            val req = YoutubeDLRequest(url).apply {
                addOption("--no-playlist")
                addOption("--no-cache-dir")
                addOption("--retries", "3")
                addOption("--socket-timeout", "15")
                addOption("--skip-download")
                addOption("--write-subs")
                addOption("--write-auto-subs")
                addOption("--sub-langs", "zh-TW,zh-Hant,zh-HK,zh-Hans,zh,en,en-US,ja")
                addOption("--sub-format", "json3/vtt/srt/srv3/best")
                addOption("-o", File(outDir, "sub.%(ext)s").absolutePath)
            }
            YoutubeDL.getInstance().execute(req, processId, null)
            val subFiles = outDir.listFiles()?.filter { it.isFile && it.length() > 40 } ?: emptyList()
            for (f in subFiles) {
                val text = when {
                    f.name.endsWith(".json3", true) -> parseJson3String(f.readText(Charsets.UTF_8))
                    f.name.endsWith(".vtt", true) || f.name.endsWith(".srt", true) -> parseVttOrSrtString(f.readText(Charsets.UTF_8))
                    f.name.endsWith(".srv3", true) || f.name.endsWith(".xml", true) -> parseCaptionXmlString(f.readText(Charsets.UTF_8))
                    else -> ""
                }
                if (text.isNotBlank()) return text
            }
            ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun parseJson3String(raw: String): String {
        if (!raw.trimStart().startsWith("{")) return ""
        return try {
            val root = JSONObject(raw)
            val events = root.optJSONArray("events") ?: return ""
            val sb = StringBuilder()
            for (i in 0 until events.length()) {
                val ev = events.getJSONObject(i)
                val segs = ev.optJSONArray("segs") ?: continue
                val line = buildString {
                    for (j in 0 until segs.length()) {
                        append(segs.getJSONObject(j).optString("utf8", ""))
                    }
                }.replace("\n", " ").trim()
                if (line.isBlank()) continue
                val ms = ev.optLong("tStartMs", 0L)
                val totalSec = (ms / 1000L).toInt()
                sb.append(String.format(Locale.US, "[%02d:%02d] %s\n", totalSec / 60, totalSec % 60, line))
                if (sb.length > 45_000) break
            }
            sb.toString().trim()
        } catch (_: Exception) {
            ""
        }
    }

    private fun parseCaptionXmlString(xml: String): String {
        if (!xml.contains("<text")) return ""
        return try {
            val rx = Regex("""<text[^>]*start="([0-9.]+)"[^>]*>(.*?)</text>""", RegexOption.DOT_MATCHES_ALL)
            val sb = StringBuilder()
            for (m in rx.findAll(xml)) {
                val sec = m.groupValues[1].toDoubleOrNull()?.toInt() ?: 0
                val text = unescapeHtml(m.groupValues[2].replace(Regex("<[^>]+>"), " ")).replace(Regex("\\s+"), " ").trim()
                if (text.isBlank()) continue
                sb.append(String.format(Locale.US, "[%02d:%02d] %s\n", sec / 60, sec % 60, text))
                if (sb.length > 45_000) break
            }
            sb.toString().trim()
        } catch (_: Exception) {
            ""
        }
    }

    private fun parseVttOrSrtString(raw: String): String {
        val sb = StringBuilder()
        var currentTs = "00:00"
        val tsRx = Regex("""(?:(\d{1,2}):)?(\d{2}):(\d{2})[.,]\d{3}\s*-->""")
        for (line in raw.lines()) {
            val trimmed = line.trim()
            if (trimmed.isBlank() || trimmed == "WEBVTT" || trimmed.startsWith("Kind:") || trimmed.startsWith("Language:")) continue
            if (trimmed.all { it.isDigit() }) continue
            val m = tsRx.find(trimmed)
            if (m != null) {
                val hh = m.groupValues[1].toIntOrNull() ?: 0
                val mm = m.groupValues[2].toIntOrNull() ?: 0
                val ss = m.groupValues[3].toIntOrNull() ?: 0
                val totalMm = hh * 60 + mm
                currentTs = String.format(Locale.US, "%02d:%02d", totalMm, ss)
                continue
            }
            val clean = unescapeHtml(trimmed.replace(Regex("<[^>]+>"), "")).trim()
            if (clean.isNotBlank()) {
                sb.append("[$currentTs] $clean\n")
                if (sb.length > 45_000) break
            }
        }
        return sb.toString().trim()
    }

    private fun unescapeHtml(s: String): String =
        s.replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("\n", " ")

    private fun downloadVideoWithYtDlp(url: String, outDir: File, processId: String): File? {
        val strategies = if (isYoutubeUrl(url)) YT_CLIENT_STRATEGIES else listOf(null)
        var lastError: Exception? = null

        fun runOnce(clientArg: String?): File? {
            val req = YoutubeDLRequest(url).apply {
                addOption("--no-playlist")
                addOption("--no-cache-dir")
                addOption("--retries", "3")
                addOption("--socket-timeout", "20")
                if (!clientArg.isNullOrBlank()) {
                    addOption("--extractor-args", clientArg)
                }
                addOption("-f", "best[ext=mp4][height<=480]/best[height<=480]/best")
                addOption("--max-filesize", "45M")
                addOption("-o", File(outDir, "media.%(ext)s").absolutePath)
            }
            YoutubeDL.getInstance().execute(req, processId, null)
            return outDir.listFiles()?.firstOrNull {
                it.isFile && it.length() > 1024 && it.extension.lowercase() in setOf("mp4", "mkv", "webm", "m4a")
            }
        }

        for (strategy in strategies) {
            try {
                val file = runOnce(strategy)
                if (file != null) return file
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                lastError = e
            }
        }
        if (isYoutubeUrl(url) && tryForceUpdateYtDlpNightly()) {
            try {
                val file = runOnce(null)
                if (file != null) return file
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                lastError = e
            }
        }
        if (lastError != null) throw lastError
        return null
    }

    private fun downloadAudioWithYtDlp(url: String, outDir: File, processId: String): File? {
        val strategies = if (isYoutubeUrl(url)) YT_CLIENT_STRATEGIES else listOf(null)
        var lastError: Exception? = null

        fun runOnce(clientArg: String?): File? {
            val req = YoutubeDLRequest(url).apply {
                addOption("--no-playlist")
                addOption("--no-cache-dir")
                addOption("--retries", "3")
                addOption("--socket-timeout", "20")
                if (!clientArg.isNullOrBlank()) {
                    addOption("--extractor-args", clientArg)
                }
                addOption("-f", "worstaudio[ext=m4a]/bestaudio[ext=m4a]/bestaudio")
                addOption("--max-filesize", "120M")
                addOption("-o", File(outDir, "audio.%(ext)s").absolutePath)
            }
            YoutubeDL.getInstance().execute(req, processId, null)
            return outDir.listFiles()?.firstOrNull {
                it.isFile && it.name.startsWith("audio.") && it.length() > 1024 &&
                    it.extension.lowercase() in setOf("m4a", "mp3", "webm", "opus", "ogg")
            }
        }

        for (strategy in strategies) {
            try {
                val file = runOnce(strategy)
                if (file != null) return file
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                lastError = e
            }
        }
        if (isYoutubeUrl(url) && tryForceUpdateYtDlpNightly()) {
            try {
                val file = runOnce(null)
                if (file != null) return file
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                lastError = e
            }
        }
        if (lastError != null) throw lastError
        return null
    }

    private fun buildTextAnalysisPrompt(
        transcriptText: String,
        titleHint: String,
        userSummary: String,
        detailLevel: String,
        isVideoSource: Boolean = true
    ): String {
        val countHint = if (detailLevel == "detailed") "10 到 20 條" else "5 到 8 條"
        val tsLine = if (isVideoSource) {
            """{"section": "段落名稱", "point": "精煉重點", "detail": "1~3句補充說明", "timestamp": "MM:SS"}"""
        } else {
            """{"section": "段落名稱", "point": "精煉重點", "detail": "1~3句補充說明", "timestamp": ""}"""
        }
        val tsRequirement = if (isVideoSource) {
            "要求：key_points 請列出 $countHint 並附正確 timestamp（MM:SS）。"
        } else {
            "要求：key_points 請列出 $countHint；此為非影片文字來源，timestamp 請一律留空字串 \"\"，嚴禁捏造 00:05 等時間軸。"
        }
        return """
            你是專業的繁體中文（台灣用語）知識庫內容分析助理。
            請根據以下內容，產出完整結構化筆記。
            標題提示：${titleHint.ifBlank { "未提供" }}
            使用者備忘：${userSummary.ifBlank { "無" }}
            嚴格輸出單一 JSON 物件（不要有 markdown 圍欄），欄位如下：
            {
              "title": "精簡繁體中文標題",
              "one_line_summary": "一句話核心結論（40字以內）",
              "category": "分類（如 AI科技、投資理財、影音筆記、生活健康）",
              "tags": ["標籤1", "標籤2", "標籤3"],
              "limited_note": "",
              "key_points": [
                $tsLine
              ],
              "key_info": [{"label": "關鍵數據/工具/人名", "value": "內容"}],
              "reference_links": [{"title": "重要參考連結名稱", "url": "https://..."}]
            }
            $tsRequirement
            若內容中提到重要外部參考網址（工具官網、報告、研究、Repo、延伸資源），請列入 reference_links（無則回傳空陣列）。
            
            === 原始內容 ===
            $transcriptText
        """.trimIndent()
    }

    private fun formatGeminiError(prefix: String, code: Int, body: String, apiKey: String): String {
        val trimmedKey = apiKey.trim()
        val apiMsg = try {
            JSONObject(body).optJSONObject("error")?.optString("message", "") ?: ""
        } catch (_: Exception) {
            ""
        }
        if ((code == 401 || code == 403) && trimmedKey.startsWith("AQ.")) {
            return "$prefix HTTP $code：您的 AQ. 開頭 Auth Key 未通過驗證。請確認該金鑰在 Google AI Studio / Cloud Console 未被限制僅供 Agent Platform 使用、未過期、且沒有複製到多餘空白；若仍失敗可於 AI Studio 檢查金鑰權限。"
        }
        if (code == 401) {
            return "$prefix HTTP 401（金鑰驗證未通過）：${apiMsg.ifBlank { "請檢查「04 設定」的 Gemini API Key 是否正確，且前後無多餘空白。" }}"
        }
        return "$prefix HTTP $code${if (apiMsg.isNotBlank()) "：$apiMsg" else ": ${body.take(200)}"}"
    }

    private fun analyzeTextWithGemini(
        transcriptText: String,
        titleHint: String,
        apiKey: String,
        model: String,
        userSummary: String,
        detailLevel: String,
        processId: String,
        isVideoSource: Boolean = true
    ): JSONObject {
        val key = apiKey.trim()
        val prompt = buildTextAnalysisPrompt(transcriptText, titleHint, userSummary, detailLevel, isVideoSource)
        val body = JSONObject().put(
            "contents",
            JSONArray().put(
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", prompt))
                )
            )
        ).put(
            "generationConfig",
            buildGenerationConfig(model)
        )

        val req = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
            .addHeader("x-goog-api-key", key)
            .tag(processId)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()

        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string() ?: ""
            if (!resp.isSuccessful) {
                throw IllegalStateException(formatGeminiError("Gemini ($model) 分析失敗", resp.code, raw, key))
            }
            val root = JSONObject(raw)
            val text = root
                .getJSONArray("candidates")
                .getJSONObject(0)
                .getJSONObject("content")
                .getJSONArray("parts")
                .getJSONObject(0)
                .getString("text")
            val parsed = parseJsonLenient(text)
            val actualTokens = root.optJSONObject("usageMetadata")?.optInt("totalTokenCount", 0) ?: 0
            val estimated = actualTokens <= 0
            val tokens = if (!estimated) actualTokens else ((prompt.length + text.length) / 3).coerceAtLeast(1)
            parsed.put("_total_tokens", tokens)
            parsed.put("_token_estimated", estimated)
            return parsed
        }
    }

    private fun analyzeTextWithOpenRouter(
        transcriptText: String,
        titleHint: String,
        apiKey: String,
        userSummary: String,
        detailLevel: String,
        processId: String,
        isVideoSource: Boolean = true
    ): JSONObject {
        val prompt = buildTextAnalysisPrompt(transcriptText, titleHint, userSummary, detailLevel, isVideoSource)
        val body = JSONObject()
            .put("model", OPENROUTER_MODEL)
            .put("temperature", 0.2)
            .put(
                "messages",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("content", prompt)
                )
            )

        val req = Request.Builder()
            .url("https://openrouter.ai/api/v1/chat/completions")
            .addHeader("Authorization", "Bearer ${apiKey.trim()}")
            .addHeader("HTTP-Referer", "https://bard0228.github.io/dali-km/")
            .addHeader("X-Title", "Dali KM Edge Harvester")
            .tag(processId)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()

        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string() ?: ""
            if (!resp.isSuccessful) throw IllegalStateException("OpenRouter 分析失敗 HTTP ${resp.code}: ${raw.take(220)}")
            val root = JSONObject(raw)
            val content = root
                .getJSONArray("choices")
                .getJSONObject(0)
                .getJSONObject("message")
                .getString("content")
            val parsed = parseJsonLenient(content)
            val actualTokens = root.optJSONObject("usage")?.optInt("total_tokens", 0) ?: 0
            val estimated = actualTokens <= 0
            val tokens = if (!estimated) actualTokens else ((prompt.length + content.length) / 3).coerceAtLeast(1)
            parsed.put("_total_tokens", tokens)
            parsed.put("_token_estimated", estimated)
            return parsed
        }
    }

    private fun parseJsonLenient(raw: String): JSONObject {
        val cleaned = raw.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        val slice = if (start >= 0 && end > start) cleaned.substring(start, end + 1) else cleaned
        return JSONObject(slice)
    }

    private fun needsZhTwTranslation(entries: JSONArray): Boolean {
        if (entries.length() == 0) return false
        val sb = StringBuilder()
        for (i in 0 until entries.length()) {
            val row = entries.optJSONObject(i) ?: continue
            sb.append(' ').append(row.optString("x", ""))
        }
        val cleaned = sb.toString()
            .replace(Regex("""https?://\S+"""), " ")
            .replace(Regex("""```[\s\S]*?```"""), " ")
        var cjkCount = 0
        var latinCount = 0
        for (ch in cleaned) {
            when {
                ch in '\u4E00'..'\u9FFF' -> cjkCount++
                ch in 'A'..'Z' || ch in 'a'..'z' -> latinCount++
            }
        }
        val total = cjkCount + latinCount
        if (latinCount < 80 || total == 0) return false
        return latinCount > cjkCount * 2 && (cjkCount.toDouble() / total.toDouble()) < 0.15
    }

    private fun translateTranscriptEntries(
        entries: JSONArray,
        aiProvider: String,
        geminiKey: String,
        geminiModel: String,
        openrouterKey: String,
        processId: String,
        cancelled: AtomicBoolean,
        batchSize: Int = 40
    ): JSONArray {
        val result = JSONArray()
        val total = entries.length()
        var start = 0
        while (start < total) {
            checkCancelled(cancelled)
            val end = minOf(start + batchSize, total)
            val batchInput = JSONArray()
            for (idx in start until end) {
                val item = entries.optJSONObject(idx) ?: continue
                batchInput.put(
                    JSONObject()
                        .put("i", idx - start)
                        .put("x", item.optString("x", ""))
                )
            }
            val prompt = """
                你是專業的繁體中文（台灣用語）字幕翻譯員。
                請將以下 JSON 陣列中每一筆的英文或外語逐字稿 `x` 翻譯為自然流暢的繁體中文（台灣用語），
                保留品牌、產品與技術專有名詞（如 Antigravity、Gemini、Claude、MCP、GitHub 等）原英文，並修正明顯語音辨識錯字。
                嚴格輸出單一 JSON 物件，不要有多餘文字，保留相同數量與索引 `i`：
                {"translations": [{"i": 0, "x": "繁體中文翻譯"}]}

                輸入：
                $batchInput
            """.trimIndent()

            val translatedMap = try {
                val parsed = if (aiProvider == "openrouter" && openrouterKey.isNotBlank()) {
                    translateTranscriptBatchWithOpenRouter(prompt, openrouterKey, processId)
                } else if (geminiKey.isNotBlank()) {
                    translateTranscriptBatchWithGemini(prompt, geminiKey, geminiModel, processId)
                } else if (openrouterKey.isNotBlank()) {
                    translateTranscriptBatchWithOpenRouter(prompt, openrouterKey, processId)
                } else {
                    null
                }
                val map = HashMap<Int, String>()
                val arr = parsed?.optJSONArray("translations")
                if (arr != null) {
                    for (j in 0 until arr.length()) {
                        val row = arr.optJSONObject(j) ?: continue
                        val idxKey = row.optInt("i", -1)
                        val tx = row.optString("x", "").trim()
                        if (idxKey >= 0 && tx.isNotEmpty()) {
                            map[idxKey] = tx
                        }
                    }
                }
                map
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                emptyMap<Int, String>()
            }

            for (idx in start until end) {
                val item = entries.optJSONObject(idx) ?: continue
                val origX = item.optString("x", "")
                result.put(
                    JSONObject()
                        .put("t", item.optString("t", ""))
                        .put("s", item.optString("s", ""))
                        .put("x", translatedMap[idx - start] ?: origX)
                )
            }
            start = end
        }
        return result
    }

    private fun translateTranscriptBatchWithGemini(
        prompt: String,
        apiKey: String,
        model: String,
        processId: String
    ): JSONObject {
        val key = apiKey.trim()
        val body = JSONObject().put(
            "contents",
            JSONArray().put(
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", prompt))
                )
            )
        ).put(
            "generationConfig",
            buildGenerationConfig(model)
        )
        val req = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
            .addHeader("x-goog-api-key", key)
            .tag(processId)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string() ?: ""
            if (!resp.isSuccessful) {
                throw IllegalStateException("Gemini 逐字稿翻譯失敗 HTTP ${resp.code}")
            }
            val text = JSONObject(raw)
                .getJSONArray("candidates")
                .getJSONObject(0)
                .getJSONObject("content")
                .getJSONArray("parts")
                .getJSONObject(0)
                .getString("text")
            return parseJsonLenient(text)
        }
    }

    private fun translateTranscriptBatchWithOpenRouter(
        prompt: String,
        apiKey: String,
        processId: String
    ): JSONObject {
        val body = JSONObject()
            .put("model", OPENROUTER_MODEL)
            .put("temperature", 0.2)
            .put(
                "messages",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("content", prompt)
                )
            )
        val req = Request.Builder()
            .url("https://openrouter.ai/api/v1/chat/completions")
            .addHeader("Authorization", "Bearer ${apiKey.trim()}")
            .addHeader("HTTP-Referer", "https://bard0228.github.io/dali-km/")
            .addHeader("X-Title", "Dali KM Edge Harvester")
            .tag(processId)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string() ?: ""
            if (!resp.isSuccessful) {
                throw IllegalStateException("OpenRouter 逐字稿翻譯失敗 HTTP ${resp.code}")
            }
            val content = JSONObject(raw)
                .getJSONArray("choices")
                .getJSONObject(0)
                .getJSONObject("message")
                .getString("content")
            return parseJsonLenient(content)
        }
    }

    private fun uploadToGeminiFileApi(
        file: File,
        apiKey: String,
        processId: String,
        cancelled: AtomicBoolean
    ): String {
        val key = apiKey.trim()
        val mime = when (file.extension.lowercase(Locale.US)) {
            "m4a" -> "audio/mp4"
            "mp3" -> "audio/mpeg"
            "webm" -> if (file.name.startsWith("audio.")) "audio/webm" else "video/webm"
            "opus", "ogg" -> "audio/ogg"
            else -> "video/mp4"
        }
        val startBody = JSONObject().put("file", JSONObject().put("display_name", file.name)).toString()
        val startReq = Request.Builder()
            .url("https://generativelanguage.googleapis.com/upload/v1beta/files")
            .addHeader("x-goog-api-key", key)
            .addHeader("X-Goog-Upload-Protocol", "resumable")
            .addHeader("X-Goog-Upload-Command", "start")
            .addHeader("X-Goog-Upload-Header-Content-Length", file.length().toString())
            .addHeader("X-Goog-Upload-Header-Content-Type", mime)
            .tag(processId)
            .post(startBody.toRequestBody("application/json".toMediaType()))
            .build()

        val uploadUrl = http.newCall(startReq).execute().use { resp ->
            val raw = resp.body?.string() ?: ""
            if (!resp.isSuccessful) {
                throw IllegalStateException(formatGeminiError("Gemini upload start", resp.code, raw, key))
            }
            resp.header("X-Goog-Upload-URL") ?: throw IllegalStateException("Missing X-Goog-Upload-URL")
        }

        checkCancelled(cancelled)
        val upReq = Request.Builder()
            .url(uploadUrl)
            .addHeader("x-goog-api-key", key)
            .addHeader("X-Goog-Upload-Offset", "0")
            .addHeader("X-Goog-Upload-Command", "upload, finalize")
            .tag(processId)
            .post(file.asRequestBody(mime.toMediaType()))
            .build()

        var fileUri = ""
        var fileName = ""
        var state = "ACTIVE"
        http.newCall(upReq).execute().use { resp ->
            val raw = resp.body?.string() ?: ""
            if (!resp.isSuccessful) {
                throw IllegalStateException(formatGeminiError("Gemini upload", resp.code, raw, key))
            }
            val fObj = JSONObject(raw).getJSONObject("file")
            fileUri = fObj.getString("uri")
            fileName = fObj.getString("name")
            state = fObj.optString("state", "ACTIVE")
        }

        val deadline = System.currentTimeMillis() + 180_000
        while (state == "PROCESSING" && System.currentTimeMillis() < deadline) {
            checkCancelled(cancelled)
            Thread.sleep(2500)
            val stReq = Request.Builder()
                .url("https://generativelanguage.googleapis.com/v1beta/$fileName")
                .addHeader("x-goog-api-key", key)
                .tag(processId)
                .get()
                .build()
            http.newCall(stReq).execute().use { resp ->
                if (resp.isSuccessful) {
                    val info = JSONObject(resp.body?.string() ?: "{}")
                    state = info.optString("state", state)
                    if (state == "FAILED") throw IllegalStateException("Gemini 影片處理失敗")
                }
            }
        }
        return fileUri
    }

    private fun analyzeMediaWithGemini(
        fileUri: String,
        apiKey: String,
        model: String,
        userSummary: String,
        detailLevel: String,
        processId: String
    ): JSONObject {
        val key = apiKey.trim()
        val countHint = if (detailLevel == "detailed") "10 到 20 條" else "5 到 8 條"
        val prompt = """
            你是專業的繁體中文（台灣用語）知識庫影音分析助理。
            請聽這部影片的語音並觀察畫面上的重要文字，產出完整結構化筆記。
            使用者備忘：${userSummary.ifBlank { "無" }}
            嚴格輸出單一 JSON 物件，欄位如下：
            {
              "title": "精簡繁體中文標題",
              "one_line_summary": "一句話核心結論（40字以內）",
              "category": "分類（如 AI科技、投資理財、影音筆記、生活健康）",
              "tags": ["標籤1", "標籤2", "標籤3"],
              "limited_note": "",
              "key_points": [
                {"section": "段落名稱", "point": "精煉重點", "detail": "1~3句補充說明", "timestamp": "MM:SS"}
              ],
              "key_info": [{"label": "關鍵數據/工具/人名", "value": "內容"}],
              "transcript": [{"t": "MM:SS", "s": "", "x": "完整繁體中文逐字稿段落（若原語音為英文或其他外語，請自動翻譯為自然流暢的繁體中文台灣用語，技術專有名詞可保留英文）"}]
            }
            要求：key_points 請列出 $countHint 並附正確 timestamp（MM:SS）；transcript 請依影片時間軸（約每 15~30 秒一段）盡可能完整記錄講者內容並一律以繁體中文（台灣用語）輸出。
        """.trimIndent()

        val body = JSONObject().put(
            "contents",
            JSONArray().put(
                JSONObject().put(
                    "parts",
                    JSONArray()
                        .put(
                            JSONObject().put(
                                "file_data",
                                JSONObject().put("mime_type", "video/mp4").put("file_uri", fileUri)
                            )
                        )
                        .put(JSONObject().put("text", prompt))
                )
            )
        ).put(
            "generationConfig",
            buildGenerationConfig(model)
        )

        val req = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
            .addHeader("x-goog-api-key", key)
            .tag(processId)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()

        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string() ?: ""
            if (!resp.isSuccessful) {
                throw IllegalStateException(formatGeminiError("Gemini ($model) 分析失敗", resp.code, raw, key))
            }
            val root = JSONObject(raw)
            val text = root
                .getJSONArray("candidates")
                .getJSONObject(0)
                .getJSONObject("content")
                .getJSONArray("parts")
                .getJSONObject(0)
                .getString("text")
            val parsed = parseJsonLenient(text)
            val actualTokens = root.optJSONObject("usageMetadata")?.optInt("totalTokenCount", 0) ?: 0
            val estimated = actualTokens <= 0
            val tokens = if (!estimated) actualTokens else ((prompt.length + text.length) / 3).coerceAtLeast(1)
            parsed.put("_total_tokens", tokens)
            parsed.put("_token_estimated", estimated)
            return parsed
        }
    }

    private fun stripNonVideoTimestamps(structured: JSONObject) {
        val tsRegex = Regex("""^\d{1,2}:\d{2}(?::\d{2})?$""")
        val kps = structured.optJSONArray("key_points") ?: return
        for (i in 0 until kps.length()) {
            val kp = kps.optJSONObject(i) ?: continue
            val ts = kp.optString("timestamp", "").trim()
            if (ts.isNotEmpty() && tsRegex.matches(ts)) {
                kp.put("timestamp", "")
            }
        }
    }

    private fun analyzeYoutubeUrlDirectlyWithGemini(
        youtubeUrl: String,
        titleHint: String,
        apiKey: String,
        model: String,
        userSummary: String,
        detailLevel: String,
        processId: String
    ): JSONObject {
        val key = apiKey.trim()
        val countHint = if (detailLevel == "detailed") "10 到 20 條" else "5 到 8 條"
        val prompt = """
            你是專業的繁體中文（台灣用語）知識庫影音分析助理。
            請觀看並聆聽這部 YouTube 影片，產出完整結構化筆記。
            影片標題提示：${titleHint.ifBlank { "未提供" }}
            使用者備忘：${userSummary.ifBlank { "無" }}
            嚴格輸出單一 JSON 物件，欄位如下：
            {
              "title": "精簡繁體中文標題",
              "one_line_summary": "一句話核心結論（40字以內）",
              "category": "分類（如 AI科技、投資理財、影音筆記、生活健康）",
              "tags": ["標籤1", "標籤2", "標籤3"],
              "limited_note": "",
              "key_points": [
                {"section": "段落名稱", "point": "精煉重點", "detail": "1~3句補充說明", "timestamp": "MM:SS"}
              ],
              "key_info": [{"label": "關鍵數據/工具/人名", "value": "內容"}],
              "reference_links": [{"title": "重要參考連結名稱", "url": "https://..."}],
              "transcript": [{"t": "MM:SS", "s": "", "x": "完整繁體中文逐字稿段落（若原影片為英文或其他外語，請自動翻譯為自然流暢的繁體中文台灣用語，技術專有名詞可保留英文）"}]
            }
            要求：key_points 請列出 $countHint 並附正確 timestamp（MM:SS）；transcript 請依影片時間軸盡可能完整記錄講者內容並一律以繁體中文（台灣用語）輸出。
        """.trimIndent()

        val body = JSONObject().put(
            "contents",
            JSONArray().put(
                JSONObject().put(
                    "parts",
                    JSONArray()
                        .put(
                            JSONObject().put(
                                "file_data",
                                JSONObject().put("file_uri", youtubeUrl)
                            )
                        )
                        .put(JSONObject().put("text", prompt))
                )
            )
        ).put(
            "generationConfig",
            buildGenerationConfig(model)
        )

        val req = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
            .addHeader("x-goog-api-key", key)
            .tag(processId)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()

        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string() ?: ""
            if (!resp.isSuccessful) {
                throw IllegalStateException(formatGeminiError("Gemini ($model) YouTube 直讀失敗", resp.code, raw, key))
            }
            val root = JSONObject(raw)
            val text = root
                .getJSONArray("candidates")
                .getJSONObject(0)
                .getJSONObject("content")
                .getJSONArray("parts")
                .getJSONObject(0)
                .getString("text")
            val parsed = parseJsonLenient(text)
            val actualTokens = root.optJSONObject("usageMetadata")?.optInt("totalTokenCount", 0) ?: 0
            val estimated = actualTokens <= 0
            val tokens = if (!estimated) actualTokens else ((prompt.length + text.length) / 3).coerceAtLeast(1)
            parsed.put("_total_tokens", tokens)
            parsed.put("_token_estimated", estimated)
            return parsed
        }
    }

    private fun extractKeyFramesFromYoutubeStoryboard(
        videoId: String,
        keyPoints: JSONArray,
        workDir: File,
        noteId: String,
        monthDir: String,
        processId: String,
        cancelled: AtomicBoolean
    ): JSONArray {
        val result = JSONArray()
        if (cancelled.get() || keyPoints.length() == 0) return result
        try {
            val watchReq = Request.Builder()
                .url("https://www.youtube.com/watch?v=$videoId&hl=zh-TW")
                .addHeader("User-Agent", CHROME_UA)
                .tag(processId)
                .get()
                .build()
            val html = http.newCall(watchReq).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.string() ?: "" else ""
            }
            val playerJson = extractBalancedJsonAfterMarker(html, "ytInitialPlayerResponse = ")
                ?: extractBalancedJsonAfterMarker(html, "\"ytInitialPlayerResponse\":")
                ?: return result
            val spec = playerJson
                .optJSONObject("storyboards")
                ?.optJSONObject("playerStoryboardSpecRenderer")
                ?.optString("spec", "")
                ?.trim()
                ?: ""
            if (spec.isBlank()) return result
            val durationSec = playerJson
                .optJSONObject("videoDetails")
                ?.optString("lengthSeconds", "0")
                ?.toIntOrNull()
                ?: 0

            val parts = spec.split("|")
            if (parts.size < 2) return result
            val baseTemplate = parts[0]
            // Pick highest resolution storyboard level (last entry)
            val levelIndex = parts.size - 2
            val levelTokens = parts.last().split("#")
            if (levelTokens.size < 8) return result

            val thumbW = levelTokens[0].toIntOrNull() ?: return result
            val thumbH = levelTokens[1].toIntOrNull() ?: return result
            val totalCount = levelTokens[2].toIntOrNull() ?: return result
            val cols = levelTokens[3].toIntOrNull() ?: return result
            val rows = levelTokens[4].toIntOrNull() ?: return result
            var intervalMs = levelTokens[5].toLongOrNull() ?: 0L
            val nameTemplate = levelTokens[6]
            val sigh = levelTokens[7]
            if (thumbW <= 0 || thumbH <= 0 || cols <= 0 || rows <= 0 || totalCount <= 0) return result
            if (intervalMs <= 0L && durationSec > 0) {
                intervalMs = (durationSec * 1000L) / totalCount.coerceAtLeast(1)
            }
            if (intervalMs <= 0L) intervalMs = 5000L

            val framesPerSheet = cols * rows
            val sheetCache = mutableMapOf<Int, Bitmap?>()
            val seenSecs = mutableListOf<Int>()

            try {
                for (i in 0 until keyPoints.length()) {
                    if (cancelled.get() || result.length() >= 20) break
                    val kp = keyPoints.optJSONObject(i) ?: continue
                    val ts = kp.optString("timestamp", "").trim()
                    val sec = parseTimestampSeconds(ts) ?: continue
                    if (seenSecs.any { kotlin.math.abs(it - sec) < 3 }) continue

                    val frameIdx = ((sec * 1000L) / intervalMs).toInt().coerceIn(0, totalCount - 1)
                    val sheetIdx = frameIdx / framesPerSheet
                    val localIdx = frameIdx % framesPerSheet
                    val row = localIdx / cols
                    val col = localIdx % cols

                    val sheetBmp = sheetCache.getOrPut(sheetIdx) {
                        val sheetName = nameTemplate.replace("\$M", sheetIdx.toString())
                        val sheetUrl = baseTemplate
                            .replace("\$L", levelIndex.toString())
                            .replace("\$N", sheetName) +
                            (if (baseTemplate.contains("?")) "&" else "?") + "sigh=$sigh"
                        try {
                            val req = Request.Builder().url(sheetUrl).addHeader("User-Agent", CHROME_UA).tag(processId).get().build()
                            http.newCall(req).execute().use { resp ->
                                val bytes = resp.body?.bytes()
                                if (resp.isSuccessful && bytes != null && bytes.size > 512) {
                                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                                } else null
                            }
                        } catch (_: Exception) {
                            null
                        }
                    } ?: continue

                    val cropX = col * thumbW
                    val cropY = row * thumbH
                    if (cropX + thumbW > sheetBmp.width || cropY + thumbH > sheetBmp.height) continue
                    val cropped = Bitmap.createBitmap(sheetBmp, cropX, cropY, thumbW, thumbH)
                    val outFile = File(workDir, "${noteId}_kf_${result.length() + 1}.jpg")
                    ByteArrayOutputStream().use { bos ->
                        cropped.compress(Bitmap.CompressFormat.JPEG, 88, bos)
                        outFile.writeBytes(bos.toByteArray())
                    }
                    cropped.recycle()
                    seenSecs.add(sec)
                    result.put(
                        JSONObject()
                            .put("timestamp", ts)
                            .put("caption", kp.optString("point", ""))
                            .put("image_path", "../assets/$monthDir/${outFile.name}")
                            .put("_local_path", outFile.absolutePath)
                    )
                }
            } finally {
                sheetCache.values.forEach { it?.recycle() }
            }
        } catch (_: Exception) {
        }
        return result
    }

    private fun extractYoutubeKeyFramesForSubtitlePath(
        sourceUrl: String,
        videoId: String,
        keyPoints: JSONArray,
        workDir: File,
        noteId: String,
        monthDir: String,
        processId: String,
        cancelled: AtomicBoolean
    ): Pair<JSONArray, String> {
        val result = JSONArray()
        if (cancelled.get()) return Pair(result, "")

        // 1. Try direct progressive MP4 stream URL via yt-dlp -g + MediaMetadataRetriever (no full download)
        var streamUrl = ""
        for (strategy in YT_CLIENT_STRATEGIES) {
            if (cancelled.get()) break
            val candidate = try {
                val req = YoutubeDLRequest(sourceUrl).apply {
                    addOption("--no-playlist")
                    addOption("--no-cache-dir")
                    addOption("--retries", "2")
                    addOption("--socket-timeout", "15")
                    if (!strategy.isNullOrBlank()) {
                        addOption("--extractor-args", strategy)
                    }
                    addOption("-f", "18/best[ext=mp4][height<=360]/best[ext=mp4][height<=480]/best[height<=480]/best")
                    addOption("-g")
                }
                val out = YoutubeDL.getInstance().execute(req, processId, null)
                out.out.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("http") } ?: ""
            } catch (_: Exception) {
                ""
            }
            if (candidate.isNotBlank()) {
                streamUrl = candidate
                break
            }
        }

        if (streamUrl.isNotBlank() && !cancelled.get()) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(
                    streamUrl,
                    hashMapOf("User-Agent" to "Mozilla/5.0 (Linux; Android 15; Pixel 10 Pro) AppleWebKit/537.36")
                )
                val seenSecs = mutableListOf<Int>()
                for (i in 0 until keyPoints.length()) {
                    if (cancelled.get() || result.length() >= 20) break
                    val kp = keyPoints.optJSONObject(i) ?: continue
                    val ts = kp.optString("timestamp", "").trim()
                    val sec = parseTimestampSeconds(ts) ?: continue
                    if (seenSecs.any { kotlin.math.abs(it - sec) < 3 }) continue

                    val bmp = retriever.getFrameAtTime(sec * 1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        ?: continue
                    val outFile = File(workDir, "${noteId}_kf_${result.length() + 1}.jpg")
                    ByteArrayOutputStream().use { bos ->
                        bmp.compress(Bitmap.CompressFormat.JPEG, 85, bos)
                        outFile.writeBytes(bos.toByteArray())
                    }
                    bmp.recycle()
                    seenSecs.add(sec)
                    result.put(
                        JSONObject()
                            .put("timestamp", ts)
                            .put("caption", kp.optString("point", ""))
                            .put("image_path", "../assets/$monthDir/${outFile.name}")
                            .put("_local_path", outFile.absolutePath)
                    )
                }
            } catch (_: Exception) {
            } finally {
                try {
                    retriever.release()
                } catch (_: Exception) {
                }
            }
        }

        if (result.length() > 0 || cancelled.get()) return Pair(result, "")

        // 2. Fallback: YouTube official Storyboard sprite sheets (fast, no yt-dlp required)
        val storyboardFrames = extractKeyFramesFromYoutubeStoryboard(
            videoId = videoId,
            keyPoints = keyPoints,
            workDir = workDir,
            noteId = noteId,
            monthDir = monthDir,
            processId = processId,
            cancelled = cancelled
        )
        if (storyboardFrames.length() > 0) {
            return Pair(
                storyboardFrames,
                "高清串流截圖受限，已改用 YouTube 官方分鏡圖擷取 ${storyboardFrames.length()} 張重點畫面。"
            )
        }

        if (cancelled.get()) return Pair(result, "")

        // 3. Final fallback: download YouTube thumbnail so keyframes are never empty
        val thumbCandidates = listOf(
            "https://i.ytimg.com/vi/$videoId/maxresdefault.jpg",
            "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
        )
        for (thumbUrl in thumbCandidates) {
            try {
                val req = Request.Builder().url(thumbUrl).tag(processId).get().build()
                http.newCall(req).execute().use { resp ->
                    val bytes = resp.body?.bytes()
                    if (resp.isSuccessful && bytes != null && bytes.size > 1024) {
                        val outFile = File(workDir, "${noteId}_kf_1.jpg")
                        outFile.writeBytes(bytes)
                        result.put(
                            JSONObject()
                                .put("timestamp", "封面")
                                .put("caption", "YouTube 影片封面")
                                .put("image_path", "../assets/$monthDir/${outFile.name}")
                                .put("_local_path", outFile.absolutePath)
                        )
                        return Pair(result, "串流與分鏡圖皆受限，僅保留 YouTube 影片封面。")
                    }
                }
            } catch (_: Exception) {
            }
        }
        return Pair(result, "無法擷取此影片之重點畫面。")
    }

    private fun extractKeyFrames(
        videoFile: File,
        keyPoints: JSONArray,
        workDir: File,
        noteId: String,
        monthDir: String
    ): JSONArray {
        val result = JSONArray()
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(videoFile.absolutePath)
            val seenSecs = mutableListOf<Int>()
            for (i in 0 until keyPoints.length()) {
                if (result.length() >= 20) break
                val kp = keyPoints.getJSONObject(i)
                val ts = kp.optString("timestamp", "").trim()
                val sec = parseTimestampSeconds(ts) ?: continue
                if (seenSecs.any { kotlin.math.abs(it - sec) < 3 }) continue

                val bmp = retriever.getFrameAtTime(sec * 1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    ?: continue
                val outFile = File(workDir, "${noteId}_kf_${result.length() + 1}.jpg")
                ByteArrayOutputStream().use { bos ->
                    bmp.compress(Bitmap.CompressFormat.JPEG, 85, bos)
                    outFile.writeBytes(bos.toByteArray())
                }
                bmp.recycle()
                seenSecs.add(sec)
                result.put(
                    JSONObject()
                        .put("timestamp", ts)
                        .put("caption", kp.optString("point", ""))
                        .put("image_path", "../assets/$monthDir/${outFile.name}")
                        .put("_local_path", outFile.absolutePath)
                )
            }
        } catch (_: Exception) {
        } finally {
            retriever.release()
        }
        return result
    }

    private fun parseTimestampSeconds(ts: String): Int? {
        val parts = ts.split(":").mapNotNull { it.trim().toIntOrNull() }
        return when (parts.size) {
            2 -> parts[0] * 60 + parts[1]
            3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
            else -> null
        }
    }

    private fun putGitHubFile(
        settings: NativeSettings,
        repoPath: String,
        bytes: ByteArray,
        commitMsg: String,
        processId: String
    ) {
        val url = "https://api.github.com/repos/${settings.githubOwner}/${settings.githubRepo}/contents/$repoPath"
        val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
        val body = JSONObject()
            .put("message", commitMsg)
            .put("content", b64)
            .put("branch", settings.githubBranch)

        val req = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer ${settings.githubPat}")
            .addHeader("Accept", "application/vnd.github+json")
            .tag(processId)
            .put(body.toString().toRequestBody("application/json".toMediaType()))
            .build()

        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("GitHub 上傳失敗 HTTP ${resp.code}: ${resp.body?.string()}")
            }
        }
    }

    private fun buildTranscriptFromSubtitles(subtitleText: String): JSONArray {
        val result = JSONArray()
        val lineRx = Regex("""^\[(\d{1,3}:\d{2})\]\s*(.+)$""")
        var paraTs = ""
        var paraStartSec = 0
        val paraBuf = StringBuilder()

        fun flushPara() {
            val txt = paraBuf.toString().trim()
            if (txt.isNotEmpty()) {
                result.put(
                    JSONObject()
                        .put("t", paraTs.ifBlank { "00:00" })
                        .put("s", "")
                        .put("x", txt)
                )
            }
            paraBuf.setLength(0)
        }

        for (rawLine in subtitleText.lines()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) continue
            val m = lineRx.find(trimmed)
            val ts = m?.groupValues?.get(1) ?: paraTs.ifBlank { "00:00" }
            val text = (m?.groupValues?.get(2) ?: trimmed).trim()
            if (text.isEmpty()) continue
            val sec = parseTimestampSeconds(ts) ?: paraStartSec

            if (paraBuf.isEmpty()) {
                paraTs = ts
                paraStartSec = sec
                paraBuf.append(text)
            } else if ((sec - paraStartSec >= 20) || (paraBuf.length + text.length > 120)) {
                flushPara()
                paraTs = ts
                paraStartSec = sec
                paraBuf.append(text)
            } else {
                val lastChar = paraBuf.last()
                val firstChar = text.first()
                if (lastChar.code < 128 && firstChar.code < 128) {
                    paraBuf.append(' ')
                }
                paraBuf.append(text)
            }
        }
        flushPara()
        return result
    }

    private fun updateSearchIndexImmediate(
        settings: NativeSettings,
        noteId: String,
        title: String,
        sourceType: String,
        category: String,
        tags: List<String>,
        sourceUrl: String,
        rawAssets: JSONArray,
        userSummary: String,
        oneLineSummary: String,
        hasKeyframes: Boolean,
        hasTranscript: Boolean,
        createdAt: String,
        structured: JSONObject,
        processId: String
    ): Boolean {
        val idxUrl = "https://api.github.com/repos/${settings.githubOwner}/${settings.githubRepo}/contents/index/search-index.json"
        val excerptSource = buildString {
            if (oneLineSummary.isNotBlank()) append(oneLineSummary).append(" ")
            val kps = structured.optJSONArray("key_points")
            if (kps != null) {
                for (i in 0 until minOf(3, kps.length())) {
                    append(kps.getJSONObject(i).optString("point", "")).append(" ")
                }
            }
        }.trim().take(180)

        val newEntry = JSONObject()
            .put("id", noteId)
            .put("title", title)
            .put("source_type", sourceType)
            .put("status", "completed")
            .put("category", category)
            .put("tags", JSONArray(tags))
            .put("source_url", sourceUrl)
            .put("raw_assets", rawAssets)
            .put("user_summary", userSummary)
            .put("one_line_summary", oneLineSummary)
            .put("has_keyframes", hasKeyframes)
            .put("has_transcript", hasTranscript)
            .put("has_fact_check", false)
            .put("created_at", createdAt)
            .put("path", "notes/$noteId.md")
            .put("excerpt", excerptSource)

        for (attempt in 0 until 2) {
            try {
                val getReq = Request.Builder()
                    .url("$idxUrl?ref=${URLEncoder.encode(settings.githubBranch, "UTF-8")}&_t=${System.currentTimeMillis()}")
                    .addHeader("Authorization", "Bearer ${settings.githubPat}")
                    .addHeader("Accept", "application/vnd.github+json")
                    .tag(processId)
                    .get()
                    .build()

                var existingSha: String? = null
                var existingNotes = JSONArray()
                var version = 1

                http.newCall(getReq).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val obj = JSONObject(resp.body?.string() ?: "{}")
                        existingSha = obj.optString("sha", "").ifBlank { null }
                        val b64 = obj.optString("content", "").replace("\\s".toRegex(), "")
                        val jsonText = if (b64.isNotBlank()) {
                            String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8)
                        } else {
                            val dlUrl = obj.optString("download_url", "")
                            if (dlUrl.isNotBlank()) {
                                val dlReq = Request.Builder().url(dlUrl).tag(processId).get().build()
                                http.newCall(dlReq).execute().use { dlResp ->
                                    if (dlResp.isSuccessful) dlResp.body?.string() ?: "{}" else "{}"
                                }
                            } else "{}"
                        }
                        val idxObj = JSONObject(jsonText)
                        version = idxObj.optInt("version", 1)
                        existingNotes = idxObj.optJSONArray("notes") ?: JSONArray()
                    } else if (resp.code != 404) {
                        return false
                    }
                }

                val mergedNotes = JSONArray()
                mergedNotes.put(newEntry)
                for (i in 0 until existingNotes.length()) {
                    val item = existingNotes.optJSONObject(i) ?: continue
                    if (item.optString("id") != noteId) {
                        mergedNotes.put(item)
                    }
                }

                val updatedIndex = JSONObject()
                    .put("version", version)
                    .put("generated_at", createdAt)
                    .put("total", mergedNotes.length())
                    .put("notes", mergedNotes)

                val putBody = JSONObject()
                    .put("message", "chore(edge): update search-index.json for $noteId")
                    .put("content", Base64.encodeToString((updatedIndex.toString(2) + "\n").toByteArray(Charsets.UTF_8), Base64.NO_WRAP))
                    .put("branch", settings.githubBranch)
                if (existingSha != null) {
                    putBody.put("sha", existingSha)
                }

                val putReq = Request.Builder()
                    .url(idxUrl)
                    .addHeader("Authorization", "Bearer ${settings.githubPat}")
                    .addHeader("Accept", "application/vnd.github+json")
                    .tag(processId)
                    .put(putBody.toString().toRequestBody("application/json".toMediaType()))
                    .build()

                http.newCall(putReq).execute().use { putResp ->
                    if (putResp.isSuccessful) return true
                    if (putResp.code != 409) return false
                }
            } catch (_: Exception) {
                return false
            }
        }
        return false
    }

    private fun triggerRebuildIndex(settings: NativeSettings, processId: String) {
        val url = "https://api.github.com/repos/${settings.githubOwner}/${settings.githubRepo}/actions/workflows/ingest.yml/dispatches"
        val body = JSONObject().put("ref", settings.githubBranch)
        val req = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer ${settings.githubPat}")
            .addHeader("Accept", "application/vnd.github+json")
            .tag(processId)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        try {
            http.newCall(req).execute().close()
        } catch (_: Exception) {
        }
    }

    private fun generateNoteId(seed: String, now: Date, tz: TimeZone): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).apply { timeZone = tz }.format(now)
        val md = MessageDigest.getInstance("SHA-1").digest("$seed:$stamp".toByteArray())
        val hex = md.take(3).joinToString("") { "%02x".format(it) }
        return "$stamp-$hex"
    }

    private fun mergeTags(userTags: JSONArray, aiTags: JSONArray?): List<String> {
        val out = mutableListOf<String>()
        for (i in 0 until userTags.length()) {
            val t = userTags.optString(i).trim()
            if (t.isNotEmpty() && t !in out) out.add(t)
        }
        if (aiTags != null) {
            for (i in 0 until aiTags.length()) {
                val t = aiTags.optString(i).trim()
                if (t.isNotEmpty() && t !in out) out.add(t)
            }
        }
        if (out.isEmpty()) out.add("影音筆記")
        return out
    }

    private fun buildStructuredMarkdown(
        noteId: String,
        title: String,
        sourceType: String,
        category: String,
        tags: List<String>,
        sourceUrl: String,
        rawAssets: JSONArray,
        userSummary: String,
        createdAt: String,
        structured: JSONObject,
        keyFrames: JSONArray,
        executionStats: JSONObject,
        coverImage: String = ""
    ): String {
        val tagsYaml = tags.joinToString("\n") { "- $it" }
        val assetsYaml = if (rawAssets.length() == 0) "[]" else {
            "\n" + (0 until rawAssets.length()).joinToString("\n") { "- ${rawAssets.getString(it)}" }
        }
        val sb = StringBuilder()
        sb.append("---\n")
        sb.append("id: $noteId\n")
        sb.append("title: \"${title.replace("\"", "\\\"")}\"\n")
        sb.append("source_type: $sourceType\n")
        sb.append("status: completed\n")
        sb.append("category: $category\n")
        sb.append("tags:\n$tagsYaml\n")
        sb.append("source_url: $sourceUrl\n")
        if (coverImage.isNotBlank()) {
            sb.append("cover_image: \"${coverImage.replace("\"", "\\\"")}\"\n")
        }
        sb.append("raw_assets: $assetsYaml\n")
        sb.append("user_summary: \"${userSummary.replace("\"", "\\\"")}\"\n")
        sb.append("created_at: '$createdAt'\n")
        sb.append("---\n\n")

        if (userSummary.isNotBlank()) {
            sb.append("## 使用者初步重點\n\n$userSummary\n\n")
        }

        val oneLine = structured.optString("one_line_summary", "")
        sb.append("## AI 結構化摘要\n\n")
        if (oneLine.isNotBlank()) sb.append("> **一句話結論**：$oneLine\n\n")
        val kps = structured.optJSONArray("key_points") ?: JSONArray()
        for (i in 0 until kps.length()) {
            val kp = kps.getJSONObject(i)
            val ts = kp.optString("timestamp", "")
            val pt = kp.optString("point", "")
            val dt = kp.optString("detail", "")
            sb.append("- ${if (ts.isNotBlank()) "**[$ts]** " else ""}$pt\n")
            if (dt.isNotBlank()) sb.append("  - $dt\n")
        }

        val refLinks = structured.optJSONArray("reference_links") ?: JSONArray()
        if (refLinks.length() > 0) {
            sb.append("\n## 相關連結\n\n")
            for (i in 0 until refLinks.length()) {
                val rl = refLinks.optJSONObject(i) ?: continue
                val rlUrl = rl.optString("url", "").trim()
                val rlTitle = rl.optString("title", rlUrl).trim().ifBlank { rlUrl }
                if (rlUrl.startsWith("http://") || rlUrl.startsWith("https://")) {
                    sb.append("- [$rlTitle]($rlUrl)\n")
                }
            }
        }

        val payload = JSONObject()
            .put("schema_version", 2)
            .put("one_line_summary", oneLine)
            .put("limited_note", structured.optString("limited_note", ""))
            .put("key_points", kps)
            .put("key_info", structured.optJSONArray("key_info") ?: JSONArray())
            .put("reference_links", refLinks)
            .put("key_frames", keyFrames)
            .put("transcript", structured.optJSONArray("transcript") ?: JSONArray())
            .put("fact_check", JSONObject())
            .put("execution_stats", executionStats)

        sb.append("\n<!-- DALI_STRUCTURED_JSON\n${payload.toString(2)}\n-->\n")
        return sb.toString()
    }
}
