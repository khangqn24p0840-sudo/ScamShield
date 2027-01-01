package vn.scamshield
import android.Manifest
import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.core.view.WindowCompat
import org.json.JSONObject
import vn.scamshield.face.FaceBus

class MainActivity : ComponentActivity() {
    private var tick by mutableIntStateOf(0)
    private var continueSetupAfterRole = false
    private var continueSetupAfterLegacyCallPerms = false
    private var pendingAutoListenStart = false
    private var pendingRobotStartAfterOverlay = false
    private var pendingManualListenAfterAccessibility = false
    private var accessibilityListenWaitAttempts = 0
    private val accessibilityListenHandler = Handler(Looper.getMainLooper())
    private val accessibilityListenCheck = object : Runnable {
        override fun run() {
            if (!pendingManualListenAfterAccessibility) return

            if (!ChatAccessibilityService.isServiceEnabled(this@MainActivity)) {
                pendingManualListenAfterAccessibility = false
                Toast.makeText(
                    this@MainActivity,
                    "Bạn chưa bật ScamShield – Theo dõi chat trong Trợ năng.",
                    Toast.LENGTH_LONG
                ).show()
                tick++
                return
            }

            if (ChatAccessibilityService.isServiceConnected()) {
                pendingManualListenAfterAccessibility = false
                accessibilityListenWaitAttempts = 0
                tick++
                requestManualListenStart()
                return
            }

            accessibilityListenWaitAttempts++
            if (accessibilityListenWaitAttempts < 15) {
                accessibilityListenHandler.postDelayed(this, 400L)
            } else {
                pendingManualListenAfterAccessibility = false
                Toast.makeText(
                    this@MainActivity,
                    "Android ghi nhận quyền Trợ năng đã bật nhưng dịch vụ chưa kết nối. Hãy vào Trợ năng, tắt rồi bật lại ScamShield – Theo dõi chat, sau đó quay lại ứng dụng.",
                    Toast.LENGTH_LONG
                ).show()
                tick++
            }
        }
    }
    private val roleL = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        tick++
        if (continueSetupAfterRole) {
            continueSetupAfterRole = false
            if (roleOn()) requestSmsPermissions()
        }
    }
    private val permL = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { tick++ }

    var aiMsg by mutableStateOf("")
    private val picker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) try {
            val bytes = contentResolver.openInputStream(uri)!!.use { it.readBytes() }
            if (bytes.size > 5_000_000) aiMsg = "Ảnh quá lớn (tối đa 5MB)" else {
                aiMsg = "Đang kiểm tra ảnh…"
                Api.call(this, "POST", "/api/analyze/media", JSONObject().put("mime", contentResolver.getType(uri) ?: "image/jpeg")
                    .put("data", android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP))) { code, j -> aiMsg = fmtMedia(code, j) }
            }
        } catch (e: Exception) { aiMsg = "Không đọc được ảnh" }
    }
    private val videoPicker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) analyzeVideo(uri)
    }

    private val robotCaptureL = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK && result.data != null) {
            if (FaceBus.running) {
                android.widget.Toast.makeText(this, "Hãy dừng phân tích video call trước khi bật robot nổi.", android.widget.Toast.LENGTH_LONG).show()
            } else {
                val start = Intent(this, FloatingRobotService::class.java).apply {
                    action = FloatingRobotService.ACTION_START
                    putExtra(FloatingRobotService.EXTRA_RESULT_CODE, result.resultCode)
                    putExtra(FloatingRobotService.EXTRA_RESULT_DATA, result.data)
                }
                try {
                    androidx.core.content.ContextCompat.startForegroundService(this, start)
                    android.widget.Toast.makeText(this, "ScamShield đang khởi động robot nổi…", android.widget.Toast.LENGTH_SHORT).show()
                } catch (error: Exception) {
                    android.util.Log.e("ScamShieldRobot", "Could not start floating robot service.", error)
                    android.widget.Toast.makeText(
                        this,
                        "Không khởi động được robot: " + (error.localizedMessage ?: error.javaClass.simpleName),
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                }
            }
        } else {
            android.widget.Toast.makeText(this, "Bạn chưa cấp quyền chụp màn hình cho robot nổi.", android.widget.Toast.LENGTH_LONG).show()
        }
        tick++
    }


    /** Lấy tối đa 8 khung hình đại diện; chỉ gửi các khung đã nén, không gửi toàn bộ video hay âm thanh. */
    private fun analyzeVideo(uri: android.net.Uri) {
        aiMsg = "Đang đọc video…"
        Thread {
            var retriever: android.media.MediaMetadataRetriever? = null
            try {
                retriever = android.media.MediaMetadataRetriever()
                retriever.setDataSource(this, uri)
                val durationMs = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                    ?: throw IllegalArgumentException("Không xác định được thời lượng video")
                if (durationMs !in 1_000L..30_000L) {
                    throw IllegalArgumentException("Chỉ hỗ trợ video dài từ 1 đến 30 giây")
                }
                val frameCount = minOf(8, maxOf(3, (durationMs / 500L).toInt()))
                val frames = org.json.JSONArray()
                var totalBytes = 0
                for (index in 0 until frameCount) {
                    val timestampMs = ((index + 0.5) * durationMs / frameCount).toLong()
                        .coerceIn(0L, durationMs - 1L)
                    val original = retriever.getFrameAtTime(
                        timestampMs * 1_000L,
                        android.media.MediaMetadataRetriever.OPTION_CLOSEST
                    ) ?: continue
                    try {
                        val maxSide = 640
                        val scale = minOf(1.0, maxSide.toDouble() / maxOf(original.width, original.height))
                        val width = maxOf(1, (original.width * scale).toInt())
                        val height = maxOf(1, (original.height * scale).toInt())
                        val frame = if (width != original.width || height != original.height)
                            android.graphics.Bitmap.createScaledBitmap(original, width, height, true) else original
                        try {
                            val output = java.io.ByteArrayOutputStream()
                            var quality = 82
                            var bytes: ByteArray
                            do {
                                output.reset()
                                frame.compress(android.graphics.Bitmap.CompressFormat.JPEG, quality, output)
                                bytes = output.toByteArray()
                                quality -= 8
                            } while (bytes.size > 600 * 1024 && quality >= 58)
                            if (bytes.isEmpty() || bytes.size > 800 * 1024) {
                                throw IllegalArgumentException("Một khung hình vượt giới hạn dung lượng")
                            }
                            totalBytes += bytes.size
                            if (totalBytes > 5 * 1024 * 1024) {
                                throw IllegalArgumentException("Video tạo ra quá nhiều dữ liệu để phân tích")
                            }
                            frames.put(JSONObject()
                                .put("timestamp_ms", timestampMs)
                                .put("mime", "image/jpeg")
                                .put("data", android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)))
                        } finally {
                            if (frame !== original) frame.recycle()
                        }
                    } finally {
                        original.recycle()
                    }
                }
                if (frames.length() < 3) throw IllegalArgumentException("Không trích xuất đủ khung hình từ video")
                val payload = JSONObject().put("duration_ms", durationMs).put("frames", frames)
                runOnUiThread {
                    aiMsg = "Đã lấy ${frames.length()} khung hình. Đang gửi AI phân tích…"
                    Api.call(this, "POST", "/api/analyze/video", payload) { code, result ->
                        aiMsg = fmtVideo(code, result)
                    }
                }
            } catch (e: Exception) {
                val message = e.localizedMessage?.takeIf { it.isNotBlank() } ?: "Không đọc được video"
                runOnUiThread { aiMsg = "Không thể phân tích video: $message" }
            } finally {
                try { retriever?.release() } catch (_: Exception) { }
            }
        }.start()
    }

    private val captureL = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == RESULT_OK && r.data != null)
            androidx.core.content.ContextCompat.startForegroundService(this, Intent(this, ScreenFaceService::class.java).putExtra("code", r.resultCode).putExtra("data", r.data))
    }

    private val hooks by lazy {
        Hooks(
            tick = { tick },
            callOn = { callOn() }, smsOn = { smsOn() },
            enableCalls = { requestCallPermission() },
            enableSms = { requestSmsPermissions() },
            enableProtection = { beginProtectionSetup() },
            toggleListen = {
                if (ListenService.running) {
                    ListenService.stopAll(this)
                    tick++
                } else {
                    requestManualListenStart()
                }
            },
            autoListenOn = { ListenService.isAutoCallModeEnabled(this) },
            toggleAutoListen = {
                if (ListenService.isAutoCallModeEnabled(this)) {
                    ListenService.stopAll(this)
                    tick++
                } else {
                    val missing = mutableListOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.READ_PHONE_STATE)
                        .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
                    if (missing.isEmpty()) {
                        startAutoCallListen()
                    } else {
                        pendingAutoListenStart = true
                        recL.launch(missing.toTypedArray())
                    }
                }
            },
            pickImage = { picker.launch("image/*") },
            pickVideo = { videoPicker.launch("video/*") },
            startFace = {
                if (FloatingRobotService.running) {
                    android.widget.Toast.makeText(this, "Hãy tắt robot nổi trước khi bật phân tích video call.", android.widget.Toast.LENGTH_LONG).show()
                } else {
                    captureL.launch(getSystemService(android.media.projection.MediaProjectionManager::class.java).createScreenCaptureIntent())
                }
            },
            floatingRobotOn = { FloatingRobotService.running },
            toggleFloatingRobot = { toggleFloatingRobot() },
            stopFace = { stopService(Intent(this, ScreenFaceService::class.java)); FaceBus.running = false },
            openOverlay = { startActivity(Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, android.net.Uri.parse("package:$packageName"))) },
            openSocial = { startActivity(Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) },
            aiMsg = { aiMsg }, setAiMsg = { aiMsg = it }
        )
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        // Cho Compose nhận vùng hiển thị còn lại khi bàn phím bật, tránh che nội dung chat.
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        // Giao diện sáng: icon hệ thống màu tối trên nền xanh-trắng.
        WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = true
        WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightNavigationBars = true
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        setContent {
            MaterialTheme(colorScheme = lightColorScheme(
                primary = C.Gold, onPrimary = C.Ink,
                secondary = C.Mint, onSecondary = Color.White,
                tertiary = C.Cyan,
                background = C.Bg, onBackground = C.Text,
                surface = C.Card, onSurface = C.Text,
                surfaceVariant = C.CardHi, onSurfaceVariant = C.Sub,
                outline = C.Stroke, outlineVariant = C.Stroke,
                error = C.Bad, onError = Color.White
            )) { ShieldApp(this@MainActivity, hooks) }
        }
    }
    override fun onResume() {
        super.onResume()
        tick++
        // Restore the explicitly enabled Windows host session when ScamShield is reopened.
        WindowsDesktopBridgeService.ensureStarted(this)
        if (pendingManualListenAfterAccessibility) {
            accessibilityListenHandler.removeCallbacks(accessibilityListenCheck)
            accessibilityListenWaitAttempts = 0
            accessibilityListenHandler.postDelayed(accessibilityListenCheck, 250L)
        }
        // Nếu Android đã thu hồi tiến trình nhưng vẫn còn lựa chọn tự động,
        // khôi phục dịch vụ từ Activity đang hiển thị (không tự khởi động micro từ nền).
        if (ListenService.isAutoCallModeEnabled(this) &&
            !ListenService.serviceAlive &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED
        ) {
            startAutoCallListen()
        }
        if (pendingRobotStartAfterOverlay) {
            pendingRobotStartAfterOverlay = false
            if (Settings.canDrawOverlays(this)) {
                requestRobotProjectionConsent()
            } else {
                android.widget.Toast.makeText(this, "Chưa cấp quyền hiển thị cửa sổ nổi.", android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    private val recL = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        tick++
        val audioGranted = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (pendingAutoListenStart) {
            pendingAutoListenStart = false
            if (audioGranted &&
                checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED
            ) {
                startAutoCallListen()
            } else {
                android.widget.Toast.makeText(this, "Cần cấp quyền micro và trạng thái cuộc gọi để bật tự động nghe.", android.widget.Toast.LENGTH_LONG).show()
            }
        } else if (audioGranted) {
            requestManualListenStart()
        } else {
            android.widget.Toast.makeText(this, "Cần cấp quyền micro để nghe cuộc gọi thủ công.", android.widget.Toast.LENGTH_LONG).show()
        }
    }

    private fun toggleFloatingRobot() {
        if (FloatingRobotService.running) {
            FloatingRobotService.requestStop(this)
            tick++
            return
        }
        if (FaceBus.running) {
            android.widget.Toast.makeText(this, "Hãy dừng phân tích video call trước khi bật robot nổi.", android.widget.Toast.LENGTH_LONG).show()
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            pendingRobotStartAfterOverlay = true
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, android.net.Uri.parse("package:$packageName")))
            return
        }
        requestRobotProjectionConsent()
    }

    private fun requestRobotProjectionConsent() {
        if (FaceBus.running) {
            android.widget.Toast.makeText(this, "Một phiên chụp màn hình khác đang hoạt động.", android.widget.Toast.LENGTH_LONG).show()
            return
        }
        val manager = getSystemService(android.media.projection.MediaProjectionManager::class.java)
        robotCaptureL.launch(manager.createScreenCaptureIntent())
    }

    private fun requestManualListenStart() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            !ChatAccessibilityService.isServiceReady(this)
        ) {
            pendingManualListenAfterAccessibility = true
            accessibilityListenWaitAttempts = 0
            val detail = if (ChatAccessibilityService.isServiceEnabled(this)) {
                "Quyền đã bật trong Cài đặt nhưng dịch vụ Trợ năng chưa kết nối. Hãy kiểm tra ScamShield – Theo dõi chat."
            } else {
                "Để nghe cuộc gọi Messenger/Zalo, hãy bật ScamShield – Theo dõi chat trong Trợ năng."
            }
            android.widget.Toast.makeText(this, detail, android.widget.Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }

        val missing = listOf(Manifest.permission.RECORD_AUDIO)
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            pendingAutoListenStart = false
            recL.launch(missing.toTypedArray())
            return
        }
        startListen()
    }

    private fun startListen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            !ChatAccessibilityService.isServiceReady(this)
        ) {
            android.widget.Toast.makeText(
                this,
                "Dịch vụ Trợ năng chưa kết nối; chưa thể bắt đầu nghe cuộc gọi mạng xã hội.",
                android.widget.Toast.LENGTH_LONG
            ).show()
            return
        }
        try {
            ListenService.startManual(this)
            tick++
        } catch (error: Exception) {
            android.widget.Toast.makeText(this, "Không thể bật nghe cuộc gọi: " + (error.message ?: "lỗi Android"), android.widget.Toast.LENGTH_LONG).show()
        }
    }

    private fun startAutoCallListen() {
        try {
            ListenService.armAutoCallMonitor(this)
            tick++
        } catch (error: Exception) {
            android.widget.Toast.makeText(this, "Android chưa cho phép bật dịch vụ micro tự động. Hãy mở ScamShield rồi thử lại.", android.widget.Toast.LENGTH_LONG).show()
        }
    }
    private val callPermL = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        tick++
        if (continueSetupAfterLegacyCallPerms) {
            continueSetupAfterLegacyCallPerms = false
            requestSmsPermissions()
        }
    }

    /** Yêu cầu vai trò lọc cuộc gọi hiện đại; Android tự hiện màn hình đồng ý hệ thống. */
    private fun requestCallPermission() {
        if (roleAvailable()) {
            if (!roleOn()) roleL.launch(getSystemService(RoleManager::class.java)
                .createRequestRoleIntent(RoleManager.ROLE_CALL_SCREENING))
            else tick++
        } else if (!permsOn()) callPermL.launch(PhoneStateReceiver.perms()) else tick++
    }

    /** Xin quyền cuộc gọi trước, sau đó mới xin quyền nhận SMS để không chồng hai hộp thoại. */
    private fun beginProtectionSetup() {
        if (roleAvailable()) {
            if (!roleOn()) {
                continueSetupAfterRole = true
                roleL.launch(getSystemService(RoleManager::class.java)
                    .createRequestRoleIntent(RoleManager.ROLE_CALL_SCREENING))
            } else requestSmsPermissions()
        } else if (!permsOn()) {
            continueSetupAfterLegacyCallPerms = true
            callPermL.launch(PhoneStateReceiver.perms())
        } else requestSmsPermissions()
    }

    /** Chỉ xin các quyền còn thiếu; Android 13+ xin thêm quyền hiển thị thông báo. */
    override fun onDestroy() {
        pendingManualListenAfterAccessibility = false
        accessibilityListenHandler.removeCallbacks(accessibilityListenCheck)
        // Back/finish at the root Activity is an explicit app exit; Home/minimize is not.
        if (isFinishing && isTaskRoot && WindowsDesktopBridgeService.isEnabled(this)) {
            WindowsDesktopBridgeService.disable(this)
        }
        super.onDestroy()
    }

    private fun requestSmsPermissions() {
        val missing = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.RECEIVE_SMS) != PackageManager.PERMISSION_GRANTED) {
            missing += Manifest.permission.RECEIVE_SMS
        }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            missing += Manifest.permission.POST_NOTIFICATIONS
        }
        if (missing.isEmpty()) tick++ else permL.launch(missing.toTypedArray())
    }

    private fun roleAvailable() = Build.VERSION.SDK_INT >= 29 &&
        getSystemService(RoleManager::class.java).isRoleAvailable(RoleManager.ROLE_CALL_SCREENING)
    private fun roleOn() = roleAvailable() &&
        getSystemService(RoleManager::class.java).isRoleHeld(RoleManager.ROLE_CALL_SCREENING)
    private fun permsOn() = PhoneStateReceiver.perms().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    private fun callOn() = if (roleAvailable()) roleOn() else permsOn()
    private fun smsOn() = checkSelfPermission(Manifest.permission.RECEIVE_SMS) == PackageManager.PERMISSION_GRANTED
}
