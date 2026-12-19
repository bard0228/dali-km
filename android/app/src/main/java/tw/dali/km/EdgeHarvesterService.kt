package tw.dali.km

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Base64
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class EdgeHarvesterService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var harvesterJob: Job? = null
    private var currentProcessId: String? = null
    private var harvesterCancelled = AtomicBoolean(false)
    private var wakeLock: PowerManager.WakeLock? = null
    private val activeDeleteCount = AtomicInteger(0)

    private val ghHttp = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(45, TimeUnit.SECONDS)
        .build()

    companion object {
        const val ACTION_START = "tw.dali.km.action.START_HARVEST"
        const val ACTION_CANCEL = "tw.dali.km.action.CANCEL_HARVEST"
        const val ACTION_DELETE_NOTE = "tw.dali.km.action.DELETE_NOTE"
        const val EXTRA_PAYLOAD_JSON = "extra_payload_json"
        const val EXTRA_DELETE_PAYLOAD_JSON = "extra_delete_payload_json"
        const val EXTRA_SETTINGS_JSON = "extra_settings_json"

        private const val GH_API_BASE = "https://api.github.com"
        private const val CHANNEL_ID = "dali_edge_harvester_channel"
        private const val NOTIF_ID = 2014

        @Volatile
        private var progressListener: ((String, String) -> Unit)? = null

        @Volatile
        private var deleteResultListener: ((String, Boolean, String) -> Unit)? = null

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        private var lastTerminalEvent: Pair<String, String>? = null

        fun setProgressListener(listener: ((String, String) -> Unit)?) {
            progressListener = listener
            val pending = lastTerminalEvent
            if (listener != null && pending != null) {
                lastTerminalEvent = null
                listener(pending.first, pending.second)
            }
        }

        fun setDeleteResultListener(listener: ((String, Boolean, String) -> Unit)?) {
            deleteResultListener = listener
        }

        private fun dispatchProgress(stage: String, message: String) {
            val listener = progressListener
            if (listener != null) {
                listener(stage, message)
            } else if (stage == "done" || stage == "error" || stage == "cancelled") {
                lastTerminalEvent = stage to message
            }
        }

        private fun dispatchDeleteResult(noteId: String, ok: Boolean, message: String) {
            deleteResultListener?.invoke(noteId, ok, message)
        }
    }

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                cancelCurrentJob()
                dispatchProgress("cancelled", "使用者已手動停止分析。")
                maybeStopSelf()
                return START_NOT_STICKY
            }

            ACTION_START -> {
                val payloadJson = intent.getStringExtra(EXTRA_PAYLOAD_JSON) ?: run {
                    maybeStopSelf()
                    return START_NOT_STICKY
                }
                val settings = parseSettings(intent.getStringExtra(EXTRA_SETTINGS_JSON) ?: "{}")
                startForegroundCompat("正在背景進行知識擷取...")
                startHarvestJob(settings, payloadJson)
                return START_NOT_STICKY
            }

            ACTION_DELETE_NOTE -> {
                val payloadJson = intent.getStringExtra(EXTRA_DELETE_PAYLOAD_JSON) ?: run {
                    maybeStopSelf()
                    return START_NOT_STICKY
                }
                val settings = parseSettings(intent.getStringExtra(EXTRA_SETTINGS_JSON) ?: "{}")
                val title = try {
                    JSONObject(payloadJson).optString("title", "").trim()
                } catch (_: Exception) {
                    ""
                }
                startForegroundCompat(
                    if (title.isNotBlank()) "正在背景刪除「$title」..." else "正在背景刪除分析紀錄..."
                )
                startDeleteJob(settings, payloadJson)
                return START_NOT_STICKY
            }

            else -> {
                maybeStopSelf()
                return START_NOT_STICKY
            }
        }
    }

    private fun startHarvestJob(settings: NativeSettings, payloadJson: String) {
        cancelCurrentJob()
        lastTerminalEvent = null

        val cancelFlag = AtomicBoolean(false)
        val processId = "dali_${System.currentTimeMillis()}"
        harvesterCancelled = cancelFlag
        currentProcessId = processId
        isRunning = true

        acquireWakeLock()

        harvesterJob = scope.launch {
            try {
                EdgeHarvester.processUrl(
                    context = applicationContext,
                    settings = settings,
                    payloadJson = payloadJson,
                    processId = processId,
                    cancelled = cancelFlag
                ) { stage, message ->
                    if (stage != "done" && stage != "error" && stage != "cancelled") {
                        updateNotification(message)
                    }
                    dispatchProgress(stage, message)
                }
            } finally {
                isRunning = false
                maybeStopSelf()
            }
        }
    }

    private fun startDeleteJob(settings: NativeSettings, payloadJson: String) {
        activeDeleteCount.incrementAndGet()
        acquireWakeLock()
        scope.launch {
            var noteId = ""
            try {
                val payload = JSONObject(payloadJson)
                noteId = payload.optString("note_id", "").trim()
                performBackgroundDelete(settings, payload)
                dispatchDeleteResult(noteId, true, "已刪除分析紀錄與關聯圖片")
            } catch (e: Exception) {
                dispatchDeleteResult(noteId, false, e.message ?: "背景刪除失敗")
            } finally {
                activeDeleteCount.decrementAndGet()
                maybeStopSelf()
            }
        }
    }

    private fun maybeStopSelf() {
        if (!isRunning && activeDeleteCount.get() <= 0) {
            releaseWakeLock()
            stopForegroundCompat()
            stopSelf()
        }
    }

    private fun cancelCurrentJob() {
        harvesterCancelled.set(true)
        val pid = currentProcessId
        currentProcessId = null
        harvesterJob?.cancel()
        harvesterJob = null
        EdgeHarvester.cancel(pid)
        isRunning = false
    }

    private fun performBackgroundDelete(settings: NativeSettings, payload: JSONObject) {
        val notePath = payload.optString("note_path", "").trim()
        val noteId = payload.optString("note_id", "").trim()
        val sourceUrl = payload.optString("source_url", "").trim()
        val rawAssetsArr = payload.optJSONArray("raw_assets") ?: JSONArray()

        if (notePath.isNotBlank()) {
            deleteVaultFile(settings, notePath, "chore(kb): delete note $noteId")
        }

        for (i in 0 until rawAssetsArr.length()) {
            val raw = rawAssetsArr.optString(i, "").trim()
            val clean = raw.replace(Regex("^(\\.\\./)+"), "").replace(Regex("^/+"), "")
            if (clean.isBlank() || !clean.startsWith("assets/")) continue
            try {
                deleteVaultFile(settings, clean, "chore(kb): delete asset for $noteId")
            } catch (_: Exception) {
                // ignore missing or already removed assets
            }
        }

        try {
            val freshRaw = getVaultFileText(settings, "index/search-index.json")
            val indexObj = JSONObject(freshRaw)
            val notes = indexObj.optJSONArray("notes") ?: JSONArray()
            val nextNotes = JSONArray()
            for (i in 0 until notes.length()) {
                val item = notes.optJSONObject(i) ?: continue
                if (item.optString("id") != noteId) {
                    nextNotes.put(item)
                }
            }
            indexObj.put("notes", nextNotes)
            indexObj.put("total", nextNotes.length())
            putVaultFileText(
                settings,
                "index/search-index.json",
                indexObj.toString(2) + "\n",
                "chore(index): remove $noteId from search-index.json"
            )
        } catch (_: Exception) {
            // best effort if index missing
        }

        val ytId = extractYoutubeVideoId(sourceUrl)
        if (!ytId.isNullOrBlank()) {
            try {
                val rawCh = getVaultFileText(settings, "state/followed_channels.json")
                val chObj = JSONObject(rawCh)
                val channels = chObj.optJSONArray("channels") ?: JSONArray()
                var changed = false
                for (i in 0 until channels.length()) {
                    val ch = channels.optJSONObject(i) ?: continue
                    val seen = ch.optJSONArray("seen_video_ids") ?: continue
                    val nextSeen = JSONArray()
                    var chChanged = false
                    for (j in 0 until seen.length()) {
                        val id = seen.optString(j)
                        if (id == ytId) {
                            chChanged = true
                            changed = true
                        } else {
                            nextSeen.put(id)
                        }
                    }
                    if (chChanged) {
                        ch.put("seen_video_ids", nextSeen)
                    }
                }
                if (changed) {
                    putVaultFileText(
                        settings,
                        "state/followed_channels.json",
                        chObj.toString(2) + "\n",
                        "chore(follow): unmark deleted video $ytId from seen_video_ids"
                    )
                }
            } catch (_: Exception) {
                // ignore if missing
            }

            try {
                val rawEdge = getVaultFileText(settings, "state/pending_edge_videos.json")
                val edgeObj = JSONObject(rawEdge)
                val videos = edgeObj.optJSONArray("videos") ?: JSONArray()
                val nextVideos = JSONArray()
                var changed = false
                for (i in 0 until videos.length()) {
                    val v = videos.optJSONObject(i) ?: continue
                    if (v.optString("video_id") == ytId) {
                        changed = true
                    } else {
                        nextVideos.put(v)
                    }
                }
                if (changed) {
                    edgeObj.put("videos", nextVideos)
                    putVaultFileText(
                        settings,
                        "state/pending_edge_videos.json",
                        edgeObj.toString(2) + "\n",
                        "chore(follow): remove deleted video $ytId from pending_edge_videos"
                    )
                }
            } catch (_: Exception) {
                // ignore if missing
            }
        }
    }

    private fun extractYoutubeVideoId(url: String): String? {
        if (url.isBlank()) return null
        val regex = Regex(
            "(?:youtube\\.com/watch\\?.*?v=|youtu\\.be/|youtube\\.com/shorts/|youtube\\.com/live/|youtube\\.com/embed/)([A-Za-z0-9_-]{11})"
        )
        return regex.find(url)?.groupValues?.getOrNull(1)
    }

    private fun getVaultFileText(settings: NativeSettings, repoPath: String): String {
        val clean = repoPath.replace(Regex("^/+"), "")
        val branch = URLEncoder.encode(settings.githubBranch.ifBlank { "main" }, "UTF-8")
        val url = "$GH_API_BASE/repos/${settings.githubOwner}/${settings.githubRepo}/contents/$clean?ref=$branch&_t=${System.currentTimeMillis()}"
        val req = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer ${settings.githubPat}")
            .addHeader("Accept", "application/vnd.github+json")
            .addHeader("X-GitHub-Api-Version", "2022-11-28")
            .get()
            .build()
        ghHttp.newCall(req).execute().use { resp ->
            val raw = resp.body?.string() ?: ""
            if (!resp.isSuccessful) {
                throw IllegalStateException("讀取 $clean 失敗 (HTTP ${resp.code})")
            }
            val obj = JSONObject(raw)
            val content = obj.optString("content", "").replace("\n", "").replace("\r", "")
            val bytes = Base64.decode(content, Base64.DEFAULT)
            return String(bytes, Charsets.UTF_8)
        }
    }

    private fun putVaultFileText(
        settings: NativeSettings,
        repoPath: String,
        content: String,
        commitMessage: String
    ) {
        val clean = repoPath.replace(Regex("^/+"), "")
        val branch = settings.githubBranch.ifBlank { "main" }
        val encodedBranch = URLEncoder.encode(branch, "UTF-8")
        val baseUrl = "$GH_API_BASE/repos/${settings.githubOwner}/${settings.githubRepo}/contents/$clean"

        var sha: String? = null
        val checkReq = Request.Builder()
            .url("$baseUrl?ref=$encodedBranch&_t=${System.currentTimeMillis()}")
            .addHeader("Authorization", "Bearer ${settings.githubPat}")
            .addHeader("Accept", "application/vnd.github+json")
            .addHeader("X-GitHub-Api-Version", "2022-11-28")
            .get()
            .build()
        ghHttp.newCall(checkReq).execute().use { resp ->
            if (resp.isSuccessful) {
                sha = JSONObject(resp.body?.string() ?: "{}").optString("sha", "").ifBlank { null }
            }
        }

        val b64 = Base64.encodeToString(content.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val bodyObj = JSONObject()
            .put("message", commitMessage)
            .put("content", b64)
            .put("branch", branch)
        if (sha != null) {
            bodyObj.put("sha", sha)
        }

        val putReq = Request.Builder()
            .url(baseUrl)
            .addHeader("Authorization", "Bearer ${settings.githubPat}")
            .addHeader("Accept", "application/vnd.github+json")
            .addHeader("X-GitHub-Api-Version", "2022-11-28")
            .put(bodyObj.toString().toRequestBody("application/json".toMediaType()))
            .build()
        ghHttp.newCall(putReq).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("寫入 $clean 失敗 (HTTP ${resp.code})")
            }
        }
    }

    private fun deleteVaultFile(
        settings: NativeSettings,
        repoPath: String,
        commitMessage: String
    ) {
        val clean = repoPath.replace(Regex("^/+"), "")
        val branch = settings.githubBranch.ifBlank { "main" }
        val encodedBranch = URLEncoder.encode(branch, "UTF-8")
        val baseUrl = "$GH_API_BASE/repos/${settings.githubOwner}/${settings.githubRepo}/contents/$clean"

        val checkReq = Request.Builder()
            .url("$baseUrl?ref=$encodedBranch&_t=${System.currentTimeMillis()}")
            .addHeader("Authorization", "Bearer ${settings.githubPat}")
            .addHeader("Accept", "application/vnd.github+json")
            .addHeader("X-GitHub-Api-Version", "2022-11-28")
            .get()
            .build()
        val sha = ghHttp.newCall(checkReq).execute().use { resp ->
            if (resp.code == 404) return
            if (!resp.isSuccessful) {
                throw IllegalStateException("查詢 $clean SHA 失敗 (HTTP ${resp.code})")
            }
            JSONObject(resp.body?.string() ?: "{}").optString("sha", "")
        }
        if (sha.isBlank()) return

        val bodyObj = JSONObject()
            .put("message", commitMessage)
            .put("sha", sha)
            .put("branch", branch)
        val delReq = Request.Builder()
            .url(baseUrl)
            .addHeader("Authorization", "Bearer ${settings.githubPat}")
            .addHeader("Accept", "application/vnd.github+json")
            .addHeader("X-GitHub-Api-Version", "2022-11-28")
            .delete(bodyObj.toString().toRequestBody("application/json".toMediaType()))
            .build()
        ghHttp.newCall(delReq).execute().use { resp ->
            if (!resp.isSuccessful && resp.code != 404) {
                throw IllegalStateException("刪除 $clean 失敗 (HTTP ${resp.code})")
            }
        }
    }

    private fun parseSettings(rawJson: String): NativeSettings {
        val obj = try {
            JSONObject(rawJson)
        } catch (_: Exception) {
            JSONObject()
        }
        return NativeSettings(
            openrouterApiKey = obj.optString("openrouterApiKey", "").trim(),
            geminiApiKey = obj.optString("geminiApiKey", "").trim(),
            aiProvider = obj.optString("aiProvider", "gemini").trim(),
            geminiModel = obj.optString("geminiModel", "gemini-3.8-flash").trim(),
            geminiThinkingLevel = obj.optString("geminiThinkingLevel", "medium").trim().lowercase().ifBlank { "medium" },
            githubPat = obj.optString("githubPat", "").trim(),
            githubOwner = obj.optString("githubOwner", "").trim(),
            githubRepo = obj.optString("githubRepo", "dali-km-vault").trim(),
            githubBranch = obj.optString("githubBranch", "main").trim()
        )
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "大里智慧王背景任務",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "在背景進行影片解析或筆記刪除時保持執行不斷線"
                    setShowBadge(false)
                }
                nm.createNotificationChannel(channel)
            }
        }
    }

    private fun buildNotification(contentText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val cancelIntent = Intent(this, EdgeHarvesterService::class.java).apply {
            action = ACTION_CANCEL
        }
        val cancelPending = PendingIntent.getService(
            this,
            1,
            cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("大里智慧王 · 背景處理中")
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPending)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止", cancelPending)
            .build()
    }

    private fun updateNotification(contentText: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(contentText))
    }

    private fun startForegroundCompat(initialText: String) {
        val notif = buildNotification(initialText)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "dali-km:EdgeHarvester")
            }
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire(15 * 60 * 1000L)
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        cancelCurrentJob()
        scope.cancel()
        super.onDestroy()
    }
}
