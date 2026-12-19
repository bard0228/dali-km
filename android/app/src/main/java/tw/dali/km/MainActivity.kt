package tw.dali.km

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Message
import android.provider.MediaStore
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var pendingSharedJson: String? = null
    private var filePathCallback: ValueCallback<Array<Uri>>? = null

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = filePathCallback
        filePathCallback = null
        if (callback == null) return@registerForActivityResult

        val uris = mutableListOf<Uri>()
        if (result.resultCode == Activity.RESULT_OK) {
            val data = result.data
            val clipData = data?.clipData
            if (clipData != null && clipData.itemCount > 0) {
                for (i in 0 until clipData.itemCount) {
                    clipData.getItemAt(i).uri?.let { uris.add(it) }
                }
            } else {
                data?.data?.let { uris.add(it) }
            }
        }
        callback.onReceiveValue(if (uris.isNotEmpty()) uris.toTypedArray() else null)
    }

    companion object {
        private const val PWA_URL = "https://bard0228.github.io/dali-km/"
        private const val PREFS = "dali_km_native_prefs"
        private const val REQ_POST_NOTIF = 2014
    }

    private fun isInternalAppUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val parsed = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        val host = parsed.host?.lowercase() ?: return false
        val path = parsed.path ?: ""
        return host == "bard0228.github.io" && path.startsWith("/dali-km")
    }

    private fun openExternalInSystemBrowser(url: String?) {
        if (url.isNullOrBlank()) return
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "無法開啟外部連結：${e.message ?: "找不到瀏覽器"}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun resolveAcceptMimeTypes(acceptTypes: Array<String>?): Array<String> {
        if (acceptTypes.isNullOrEmpty()) return arrayOf("*/*")
        val resolved = linkedSetOf<String>()
        val mimeMap = MimeTypeMap.getSingleton()
        for (raw in acceptTypes) {
            for (part in raw.split(",")) {
                val token = part.trim().lowercase()
                if (token.isEmpty()) continue
                when {
                    token == "*/*" -> return arrayOf("*/*")
                    token.contains("/") -> resolved.add(token)
                    token.startsWith(".") -> {
                        val ext = token.removePrefix(".")
                        val mapped = mimeMap.getMimeTypeFromExtension(ext)
                        when {
                            !mapped.isNullOrBlank() -> resolved.add(mapped)
                            ext == "epub" -> resolved.add("application/epub+zip")
                            ext == "md" -> resolved.add("text/markdown")
                            else -> return arrayOf("*/*")
                        }
                    }
                }
            }
        }
        return if (resolved.isEmpty()) arrayOf("*/*") else resolved.toTypedArray()
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        handleShareIntent(intent)

        val bgColor = Color.parseColor("#0B0D0F")
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = bgColor
        window.navigationBarColor = bgColor

        val container = FrameLayout(this).apply {
            setBackgroundColor(bgColor)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        WindowInsetsControllerCompat(window, container).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        ViewCompat.setOnApplyWindowInsetsListener(container) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        webView = WebView(this).apply {
            setBackgroundColor(bgColor)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.allowFileAccess = true
            settings.setSupportMultipleWindows(true)
            webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(
                    view: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?
                ): Boolean {
                    this@MainActivity.filePathCallback?.onReceiveValue(null)
                    this@MainActivity.filePathCallback = filePathCallback

                    return try {
                        val mimeTypes = resolveAcceptMimeTypes(fileChooserParams?.acceptTypes)
                        val allowMultiple =
                            fileChooserParams?.mode == FileChooserParams.MODE_OPEN_MULTIPLE

                        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            if (mimeTypes.size == 1) {
                                type = mimeTypes[0]
                            } else {
                                type = "*/*"
                                putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes)
                            }
                            if (allowMultiple) {
                                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                            }
                        }
                        fileChooserLauncher.launch(Intent.createChooser(intent, "選擇檔案"))
                        true
                    } catch (e: Exception) {
                        this@MainActivity.filePathCallback?.onReceiveValue(null)
                        this@MainActivity.filePathCallback = null
                        Toast.makeText(
                            this@MainActivity,
                            "無法開啟檔案選擇器：${e.message ?: "未知錯誤"}",
                            Toast.LENGTH_SHORT
                        ).show()
                        false
                    }
                }

                override fun onCreateWindow(
                    view: WebView?,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: Message?
                ): Boolean {
                    val href = view?.hitTestResult?.extra
                    if (!href.isNullOrBlank() && !isInternalAppUrl(href)) {
                        openExternalInSystemBrowser(href)
                        return false
                    }
                    val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                    val tempWebView = WebView(this@MainActivity).apply {
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(
                                v: WebView?,
                                request: WebResourceRequest?
                            ): Boolean {
                                val targetUrl = request?.url?.toString()
                                if (!isInternalAppUrl(targetUrl)) {
                                    openExternalInSystemBrowser(targetUrl)
                                }
                                destroy()
                                return true
                            }
                        }
                    }
                    transport.webView = tempWebView
                    resultMsg.sendToTarget()
                    return true
                }
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val targetUrl = request?.url?.toString() ?: return false
                    if (isInternalAppUrl(targetUrl)) return false
                    if (targetUrl.startsWith("http://") || targetUrl.startsWith("https://")) {
                        openExternalInSystemBrowser(targetUrl)
                        return true
                    }
                    return false
                }
            }
            addJavascriptInterface(DaliBridge(), "DaliNativeBridge")
        }

        container.addView(
            webView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        setContentView(container)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                webView.evaluateJavascript(
                    "(window.handleDaliNativeBack && window.handleDaliNativeBack()) || false;"
                ) { raw ->
                    val handled = raw?.trim()?.equals("true", ignoreCase = true) == true
                    if (handled) return@evaluateJavascript

                    if (webView.canGoBack()) {
                        webView.goBack()
                    } else if (EdgeHarvesterService.isRunning) {
                        Toast.makeText(
                            this@MainActivity,
                            "分析將在背景繼續執行",
                            Toast.LENGTH_SHORT
                        ).show()
                        moveTaskToBack(true)
                    } else {
                        finish()
                    }
                }
            }
        })

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                REQ_POST_NOTIF
            )
        }

        EdgeHarvesterService.setProgressListener { stage, message ->
            emitProgress(stage, message)
        }
        EdgeHarvesterService.setDeleteResultListener { noteId, ok, message ->
            emitDeleteResult(noteId, ok, message)
        }

        webView.loadUrl(PWA_URL)
    }

    override fun onResume() {
        super.onResume()
        EdgeHarvesterService.setProgressListener { stage, message ->
            emitProgress(stage, message)
        }
        EdgeHarvesterService.setDeleteResultListener { noteId, ok, message ->
            emitDeleteResult(noteId, ok, message)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShareIntent(intent)
        pendingSharedJson?.let { json ->
            runOnUiThread {
                webView.evaluateJavascript(
                    "window.onDaliNativeShared && window.onDaliNativeShared($json);",
                    null
                )
            }
        }
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim() ?: return
            val match = Regex("https?://\\S+").find(sharedText)
            val url = match?.value ?: sharedText
            pendingSharedJson = JSONObject().put("url", url).put("text", sharedText).toString()
        }
    }

    private fun loadNativeSettings(): NativeSettings {
        val sp = getSharedPreferences(PREFS, MODE_PRIVATE)
        return NativeSettings(
            openrouterApiKey = (sp.getString("openrouterApiKey", "") ?: "").trim(),
            geminiApiKey = (sp.getString("geminiApiKey", "") ?: "").trim(),
            aiProvider = (sp.getString("aiProvider", "gemini") ?: "gemini").trim(),
            geminiModel = (sp.getString("geminiModel", "gemini-3.8-flash") ?: "gemini-3.8-flash").trim(),
            geminiThinkingLevel = (sp.getString("geminiThinkingLevel", "medium") ?: "medium").trim().lowercase(),
            githubPat = (sp.getString("githubPat", "") ?: "").trim(),
            githubOwner = (sp.getString("githubOwner", "") ?: "").trim(),
            githubRepo = (sp.getString("githubRepo", "dali-km-vault") ?: "dali-km-vault").trim(),
            githubBranch = (sp.getString("githubBranch", "main") ?: "main").trim()
        )
    }

    private fun emitProgress(stage: String, message: String) {
        val evJson = JSONObject()
            .put("stage", stage)
            .put("message", message)
            .toString()
        runOnUiThread {
            webView.evaluateJavascript(
                "window.onDaliNativeProgress && window.onDaliNativeProgress($evJson);",
                null
            )
        }
    }

    private fun emitDeleteResult(noteId: String, ok: Boolean, message: String) {
        val resJson = JSONObject()
            .put("noteId", noteId)
            .put("ok", ok)
            .put("message", message)
            .toString()
        runOnUiThread {
            webView.evaluateJavascript(
                "window.onDaliNativeDeleteResult && window.onDaliNativeDeleteResult($resJson);",
                null
            )
        }
    }

    private fun buildSettingsJsonString(): String {
        val settings = loadNativeSettings()
        return JSONObject()
            .put("openrouterApiKey", settings.openrouterApiKey)
            .put("geminiApiKey", settings.geminiApiKey)
            .put("aiProvider", settings.aiProvider)
            .put("geminiModel", settings.geminiModel)
            .put("geminiThinkingLevel", settings.geminiThinkingLevel)
            .put("githubPat", settings.githubPat)
            .put("githubOwner", settings.githubOwner)
            .put("githubRepo", settings.githubRepo)
            .put("githubBranch", settings.githubBranch)
            .toString()
    }

    inner class DaliBridge {
        @JavascriptInterface
        fun isNativeApp(): Boolean = true

        @JavascriptInterface
        fun getAppVersion(): String = "2.0.19"

        @JavascriptInterface
        fun saveMarkdownFile(filename: String, content: String): Boolean {
            return try {
                val safeName = filename.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "note.md" }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                        put(MediaStore.Downloads.MIME_TYPE, "text/markdown")
                        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    }
                    val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        ?: return false
                    contentResolver.openOutputStream(uri)?.use { os ->
                        os.write(content.toByteArray(Charsets.UTF_8))
                    } ?: return false
                } else {
                    val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                    dir.mkdirs()
                    java.io.File(dir, safeName).writeText(content, Charsets.UTF_8)
                }
                runOnUiThread {
                    Toast.makeText(this@MainActivity, "已儲存至「下載」資料夾：$safeName", Toast.LENGTH_SHORT).show()
                }
                true
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this@MainActivity, "儲存失敗：${e.message ?: "未知錯誤"}", Toast.LENGTH_SHORT).show()
                }
                false
            }
        }

        @JavascriptInterface
        fun openExternalUrl(url: String) {
            runOnUiThread {
                openExternalInSystemBrowser(url)
            }
        }

        @JavascriptInterface
        fun readClipboardText(): String {
            return try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clip = cm.primaryClip
                if (clip != null && clip.itemCount > 0) {
                    clip.getItemAt(0).coerceToText(this@MainActivity)?.toString()?.trim() ?: ""
                } else {
                    ""
                }
            } catch (_: Exception) {
                ""
            }
        }

        @JavascriptInterface
        fun syncSettings(settingsJson: String) {
            try {
                val obj = JSONObject(settingsJson)
                getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .putString("openrouterApiKey", obj.optString("openrouterApiKey", "").trim())
                    .putString("geminiApiKey", obj.optString("geminiApiKey", "").trim())
                    .putString("aiProvider", obj.optString("aiProvider", "gemini").trim())
                    .putString("geminiModel", obj.optString("geminiModel", "gemini-3.8-flash").trim())
                    .putString("geminiThinkingLevel", obj.optString("geminiThinkingLevel", "medium").trim().lowercase())
                    .putString("githubPat", obj.optString("githubPat", "").trim())
                    .putString("githubOwner", obj.optString("githubOwner", "").trim())
                    .putString("githubRepo", obj.optString("githubRepo", "dali-km-vault").trim())
                    .putString("githubBranch", obj.optString("githubBranch", "main").trim())
                    .apply()
            } catch (_: Exception) {
            }
        }

        @JavascriptInterface
        fun consumeSharedPayload(): String {
            val payload = pendingSharedJson ?: ""
            pendingSharedJson = null
            return payload
        }

        @JavascriptInterface
        fun cancelEdgeHarvester() {
            val cancelIntent = Intent(this@MainActivity, EdgeHarvesterService::class.java).apply {
                action = EdgeHarvesterService.ACTION_CANCEL
            }
            startService(cancelIntent)
        }

        @JavascriptInterface
        fun processUrlInEdgeHarvester(payloadJson: String) {
            val svcIntent = Intent(this@MainActivity, EdgeHarvesterService::class.java).apply {
                action = EdgeHarvesterService.ACTION_START
                putExtra(EdgeHarvesterService.EXTRA_PAYLOAD_JSON, payloadJson)
                putExtra(EdgeHarvesterService.EXTRA_SETTINGS_JSON, buildSettingsJsonString())
            }
            ContextCompat.startForegroundService(this@MainActivity, svcIntent)
        }

        @JavascriptInterface
        fun deleteNoteInBackground(payloadJson: String) {
            val svcIntent = Intent(this@MainActivity, EdgeHarvesterService::class.java).apply {
                action = EdgeHarvesterService.ACTION_DELETE_NOTE
                putExtra(EdgeHarvesterService.EXTRA_DELETE_PAYLOAD_JSON, payloadJson)
                putExtra(EdgeHarvesterService.EXTRA_SETTINGS_JSON, buildSettingsJsonString())
            }
            ContextCompat.startForegroundService(this@MainActivity, svcIntent)
        }
    }

    override fun onDestroy() {
        filePathCallback?.onReceiveValue(null)
        filePathCallback = null
        EdgeHarvesterService.setProgressListener(null)
        EdgeHarvesterService.setDeleteResultListener(null)
        super.onDestroy()
    }
}
