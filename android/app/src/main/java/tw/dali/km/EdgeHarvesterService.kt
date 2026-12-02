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
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

class EdgeHarvesterService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var harvesterJob: Job? = null
    private var currentProcessId: String? = null
    private var harvesterCancelled = AtomicBoolean(false)
    private var wakeLock: PowerManager.WakeLock? = null

    companion object {
        const val ACTION_START = "tw.dali.km.action.START_HARVEST"
        const val ACTION_CANCEL = "tw.dali.km.action.CANCEL_HARVEST"
        const val EXTRA_PAYLOAD_JSON = "extra_payload_json"
        const val EXTRA_SETTINGS_JSON = "extra_settings_json"

        private const val CHANNEL_ID = "dali_edge_harvester_channel"
        private const val NOTIF_ID = 2014

        @Volatile
        private var progressListener: ((String, String) -> Unit)? = null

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

        private fun dispatchProgress(stage: String, message: String) {
            val listener = progressListener
            if (listener != null) {
                listener(stage, message)
            } else if (stage == "done" || stage == "error" || stage == "cancelled") {
                lastTerminalEvent = stage to message
            }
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
                stopForegroundCompat()
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_START -> {
                val payloadJson = intent.getStringExtra(EXTRA_PAYLOAD_JSON) ?: run {
                    stopSelf()
                    return START_NOT_STICKY
                }
                val settings = parseSettings(intent.getStringExtra(EXTRA_SETTINGS_JSON) ?: "{}")
                startForegroundCompat("正在背景進行知識擷取...")
                startHarvestJob(settings, payloadJson)
                return START_NOT_STICKY
            }

            else -> {
                stopSelf()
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
                releaseWakeLock()
                stopForegroundCompat()
                stopSelf()
            }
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
        releaseWakeLock()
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
                    "大里智慧王背景分析",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "在背景進行影片下載與 AI 結構化解析時保持執行不斷線"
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
            .setContentTitle("大里智慧王 · 背景分析中")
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
