package vn.scamshield

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** Keeps a Windows-host bridge session alive while ScamShield is minimized in BlueStacks. */
class WindowsDesktopBridgeService : Service() {
    companion object {
        private const val TAG = "ScamShieldWinBridge"
        private const val PREFS = "windows_desktop_bridge"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_HOST = "host"
        private const val KEY_PAIRING = "pairing_key"
        private const val KEY_STATUS = "status"
        private const val PORT = 47655
        private const val ACTION_STOP = "vn.scamshield.windowsbridge.STOP"
        private const val CHANNEL_ID = "scamshield_windows_bridge"
        private const val NOTIFICATION_ID = 47655

        @Volatile var running: Boolean = false
            private set

        fun isEnabled(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)

        fun host(context: Context): String =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_HOST, "10.0.2.2") ?: "10.0.2.2"

        fun pairingKey(context: Context): String =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_PAIRING, "") ?: ""

        fun status(context: Context): String =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_STATUS, "Chưa bật") ?: "Chưa bật"

        private fun setStatus(context: Context, value: String) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_STATUS, value).apply()
        }

        fun enable(context: Context, host: String, pairingKey: String) {
            val cleanHost = host.trim().removePrefix("http://").removePrefix("https://").trimEnd('/')
            require(cleanHost.matches(Regex("[A-Za-z0-9.:-]{1,120}"))) { "Địa chỉ host không hợp lệ." }
            require(pairingKey.trim().length >= 32) { "Pairing key chưa hợp lệ. Hãy sao chép key trong Windows Bridge." }

            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_HOST, cleanHost)
                .putString(KEY_PAIRING, pairingKey.trim())
                .putBoolean(KEY_ENABLED, true)
                .putString(KEY_STATUS, "Đang kết nối helper Windows…")
                .apply()

            val intent = Intent(context, WindowsDesktopBridgeService::class.java)
                .setAction("vn.scamshield.windowsbridge.START")
            ContextCompat.startForegroundService(context, intent)
        }

        fun disable(context: Context) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_ENABLED, false)
                .putString(KEY_STATUS, "Đã tắt giám sát Windows")
                .apply()
            context.stopService(Intent(context, WindowsDesktopBridgeService::class.java))
        }

        fun ensureStarted(context: Context) {
            if (isEnabled(context) && !running && pairingKey(context).length >= 32) {
                runCatching {
                    ContextCompat.startForegroundService(
                        context,
                        Intent(context, WindowsDesktopBridgeService::class.java)
                            .setAction("vn.scamshield.windowsbridge.START")
                    )
                }.onFailure {
                    Log.e(TAG, "Could not restore Windows bridge service", it)
                    setStatus(context, "Không thể khởi động dịch vụ giám sát Windows")
                }
            }
        }
    }

    @Volatile private var stopRequested = false
    private var worker: Thread? = null
    private var hostAddress = "10.0.2.2"
    private var secret = ""

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification("Đang kết nối host Windows…"))
        running = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP || !isEnabled(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (worker?.isAlive == true) return START_NOT_STICKY

        hostAddress = host(this)
        secret = pairingKey(this)
        if (secret.length < 32) {
            setStatus(this, "Thiếu pairing key của Windows Bridge")
            stopSelf()
            return START_NOT_STICKY
        }

        stopRequested = false
        worker = Thread({ runBridgeLoop() }, "ScamShield-WindowsBridge").apply {
            isDaemon = true
            start()
        }
        return START_NOT_STICKY
    }

    private fun runBridgeLoop() {
        var lastSequence = -1L
        var nextStartAttemptAt = 0L
        try {
            while (!stopRequested && isEnabled(this)) {
                val now = System.currentTimeMillis()
                try {
                    if (now >= nextStartAttemptAt) {
                        val started = request("POST", "/session/start")
                        if (started?.optBoolean("running") == true) {
                            nextStartAttemptAt = Long.MAX_VALUE
                            setStatus(this, "Đang đọc cửa sổ Windows ở phía trước")
                            updateNotification("Đang giám sát cửa sổ Windows · thu nhỏ vẫn tiếp tục")
                        } else {
                            setStatus(this, "Chưa kết nối được helper Windows. Hãy kiểm tra helper và pairing key.")
                            nextStartAttemptAt = now + 5_000L
                        }
                    }

                    val latest = request("GET", "/latest")
                    if (latest == null) {
                        setStatus(this, "Mất kết nối helper Windows · đang thử kết nối lại")
                        nextStartAttemptAt = System.currentTimeMillis() + 3_000L
                    } else {
                        if (!latest.optBoolean("running", false)) {
                            nextStartAttemptAt = 0L
                        } else {
                            val sequence = latest.optLong("sequence", 0L)
                            val text = latest.optString("text").trim()
                            if (sequence != lastSequence) {
                                lastSequence = sequence
                                val processName = latest.optString("processName", "Windows")
                                val windowTitle = latest.optString("windowTitle", "Cửa sổ Windows")
                                if (text.length >= 12) {
                                    analyzeWindowText(processName, windowTitle, text)
                                } else {
                                    publishWindowAlert(false, 0, 0, processName, windowTitle)
                                }
                            }
                        }
                    }
                } catch (error: Exception) {
                    Log.w(TAG, "Bridge poll failed", error)
                    setStatus(this, "Lỗi kết nối helper Windows · đang thử lại")
                    nextStartAttemptAt = System.currentTimeMillis() + 3_000L
                }
                try { Thread.sleep(1_200L) } catch (_: InterruptedException) { break }
            }
        } finally {
            request("POST", "/session/stop")
            setStatus(this, "Đã dừng giám sát Windows")
            stopSelf()
        }
    }

    private fun analyzeWindowText(processName: String, windowTitle: String, text: String) {
        val result = ScamDetector.analyzeConversation(text)
        if (result.level <= 0) {
            publishWindowAlert(false, 0, 0, processName, windowTitle)
            return
        }
        publishWindowAlert(true, result.level, result.score, processName, windowTitle)

        val title = if (result.level >= 2)
            "ScamShield: cửa sổ Windows có nguy cơ lừa đảo cao"
        else
            "ScamShield: cửa sổ Windows có nội dung đáng ngờ"

        val details = buildString {
            append("Ứng dụng: ").append(processName.take(80))
            append("\nCửa sổ: ").append(windowTitle.take(100))
            append("\nĐiểm rủi ro: ").append(result.score).append("/100")
            result.reasons.take(5).forEach { append("\n• ").append(it) }
            append("\nĐã phân tích văn bản hiển thị bằng UI Automation trên Windows.")
        }.take(1_200)

        // Do not persist captured text or upload it; only show the on-device result/reasons.
        val signature = sha256("$processName|$windowTitle").take(24)
        val shown = Notifier.show(
            this, title, details,
            dedupeKey = "windows-host:$signature",
            alertLevel = result.level
        )
        if (shown) {
            Store.log(this, result.level, "Cảnh báo cửa sổ Windows", "$processName · điểm ${result.score}/100")
        }
    }

    /** Send only the verdict metadata; captured desktop text is never sent back to Windows. */
    private fun publishWindowAlert(
        active: Boolean,
        level: Int,
        score: Int,
        processName: String,
        windowTitle: String
    ) {
        val encode: (String) -> String = {
            java.net.URLEncoder.encode(it.take(180), Charsets.UTF_8.name())
        }
        val route = buildString {
            append("/alert?active=").append(if (active) "1" else "0")
            append("&level=").append(level.coerceIn(0, 2))
            append("&score=").append(score.coerceIn(0, 100))
            append("&process=").append(encode(processName))
            append("&title=").append(encode(windowTitle))
        }
        request("POST", route)
    }

    private fun request(method: String, path: String): JSONObject? {
        var connection: HttpURLConnection? = null
        return try {
            val url = URL("http://$hostAddress:$PORT$path")
            val con = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 1_800
                readTimeout = 2_200
                useCaches = false
                setRequestProperty("Accept", "application/json")
                setRequestProperty("X-ScamShield-Key", secret)
                setRequestProperty("Connection", "close")
                if (method == "POST") doOutput = true
            }
            connection = con
            if (method == "POST") con.outputStream.use { }
            val code = con.responseCode
            val stream = if (code in 200..299) con.inputStream else con.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: return null
            if (code !in 200..299) {
                Log.w(TAG, "Bridge returned HTTP $code")
                null
            } else JSONObject(body)
        } catch (error: Exception) {
            Log.w(TAG, "Cannot reach $hostAddress:$PORT$path", error)
            null
        } finally {
            connection?.disconnect()
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiping the ScamShield task away is an explicit exit. Going Home/minimizing is not.
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .putBoolean(KEY_ENABLED, false)
            .putString(KEY_STATUS, "Đã dừng khi đóng ScamShield")
            .apply()
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        stopRequested = true
        worker?.interrupt()
        worker = null
        running = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Giám sát cửa sổ Windows", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun buildNotification(message: String): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this, 47655, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL_ID)
            else Notification.Builder(this).setPriority(Notification.PRIORITY_LOW)
        return builder.setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("ScamShield – đọc cửa sổ Windows")
            .setContentText(message)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(message: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(message))
    }

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

}
