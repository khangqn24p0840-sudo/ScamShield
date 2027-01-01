package vn.scamshield

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import org.json.JSONObject
import android.view.accessibility.AccessibilityEvent
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.text.Normalizer
import java.util.ArrayDeque
import java.util.LinkedHashMap
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Uses Accessibility events as triggers for rate-limited, on-device screen scanning.
 * Android 11+ captures the visible display and runs ML Kit OCR across the foreground app.
 * Android 7-10 use visible, non-editable Accessibility text nodes as a compatibility fallback.
 * Editable/password regions and selected system/financial apps are excluded. Screen images and
 * OCR text stay on-device; URL reputation checks remain a separate user opt-in.
 */
class ChatAccessibilityService : AccessibilityService() {
    companion object {
        private const val EMPTY_PACKAGE_SENTINEL = "vn.scamshield.no_selected_chat_app"
        private const val TAG = "ScamShieldChatScan"

        @Volatile private var activeService: ChatAccessibilityService? = null

        fun hasConsent(c: Context): Boolean = AppChatMonitor.isAllEnabled(c)
        fun isMonitoringEnabled(c: Context): Boolean = AppChatMonitor.isAllEnabled(c)

        fun setConsent(c: Context, accepted: Boolean) {
            AppChatMonitor.setAllEnabled(c, accepted)
        }

        fun setMonitoringEnabled(c: Context, enabled: Boolean) {
            AppChatMonitor.setAllEnabled(c, enabled)
        }

        fun isServiceEnabled(c: Context): Boolean {
            val enabledServices = Settings.Secure.getString(
                c.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty()
            val expected = ComponentName(c, ChatAccessibilityService::class.java).flattenToString()
            return enabledServices.split(':').any { it.equals(expected, ignoreCase = true) }
        }

        /** Android Settings can say "enabled" before the service is actually bound. */
        fun isServiceConnected(): Boolean = activeService != null

        fun isServiceReady(c: Context): Boolean =
            isServiceEnabled(c) && isServiceConnected()

        fun refreshPackageFilter(c: Context) {
            activeService?.updatePackageFilter()
        }
    }

    private data class VisibleText(
        val value: String,
        val bounds: Rect,
        val fromContentDescription: Boolean = false,
        val senderRole: String = "UNKNOWN",
        val senderConfidence: Double = 0.0
    )
    private data class VisibleMessage(val value: String, val sender: String)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scanner = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ScamShield-ScreenChat").apply { isDaemon = true }
    }
    private val recentlyCaptured = LinkedHashMap<String, Long>()
    private val recentlyScannedLinks = LinkedHashMap<String, Long>()
    private val recentlyAlerted = LinkedHashMap<String, Long>()
    private val recentlyReminded = LinkedHashMap<String, Long>()
    private val screenshotInFlight = AtomicBoolean(false)
    private var lastScreenshotAt = 0L
    private var pendingScreenshotPackage: String? = null
    private var pendingScreenshotTask: Runnable? = null
    private val textRecognizerDelegate = lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }
    private val textRecognizer by textRecognizerDelegate
    @Volatile private var activeVisitPackage: String? = null
    @Volatile private var activeVisitConversationKey: String? = null
    private var pendingScan: Runnable? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeService = this
        updatePackageFilter()
    }

    fun updatePackageFilter() {
        val info = serviceInfo
        info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
            AccessibilityEvent.TYPE_VIEW_SCROLLED
        info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
        info.notificationTimeout = 400
        info.flags = AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
            AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        // Khi người dùng bật, đăng ký toàn bộ package để theo dõi màn hình ứng dụng đang mở.
        // Khi tắt, chỉ đăng ký package sentinel, tránh nhận nội dung ứng dụng khác.
        info.packageNames = if (AppChatMonitor.isAllEnabled(this)) null
            else arrayOf(EMPTY_PACKAGE_SENTINEL)
        serviceInfo = info
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val currentEvent = event ?: return
        val pkg = currentEvent.packageName?.toString() ?: return
        if (!AppChatMonitor.isEnabled(this, pkg)) {
            if (currentEvent.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                activeVisitPackage = null
                activeVisitConversationKey = null
                pendingScan?.let(mainHandler::removeCallbacks)
                pendingScan = null
                pendingScreenshotTask?.let(mainHandler::removeCallbacks)
                pendingScreenshotTask = null
                pendingScreenshotPackage = null
            }
            return
        }
        if (activeVisitPackage != pkg) {
            activeVisitPackage = pkg
            activeVisitConversationKey = null
        }

        when (currentEvent.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> Unit
            else -> return
        }

        pendingScan?.let(mainHandler::removeCallbacks)
        val task = Runnable {
            pendingScan = null
            scanCurrentScreen(pkg)
        }
        pendingScan = task
        mainHandler.postDelayed(task, 350L)
    }

    private fun scanCurrentScreen(packageName: String) {
        if (!AppChatMonitor.isEnabled(this, packageName) || activeVisitPackage != packageName) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            captureScreenScreenshot(packageName)
        } else {
            // API 24-29 do not expose AccessibilityService.takeScreenshot().
            scanCurrentScreenTree(packageName)
        }
    }

    /**
     * Android 11+: Accessibility events only trigger one rate-limited screenshot.
     * OCR and scam analysis run on the worker thread; screenshots are never uploaded.
     */
    private fun captureScreenScreenshot(packageName: String) {
        if (!AppChatMonitor.isEnabled(this, packageName) ||
            activeVisitPackage != packageName ||
            Build.VERSION.SDK_INT < Build.VERSION_CODES.R
        ) return
        if (!screenshotInFlight.compareAndSet(false, true)) {
            // Keep the latest event; a new message may arrive while OCR is processing.
            pendingScreenshotPackage = packageName
            return
        }

        val now = SystemClock.elapsedRealtime()
        val waitMs = 1_000L - (now - lastScreenshotAt)
        if (waitMs > 0L) {
            screenshotInFlight.set(false)
            schedulePendingScreenshot(packageName, waitMs)
            return
        }
        lastScreenshotAt = now

        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                { command -> mainHandler.post(command) },
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                        var hardwareBitmap: Bitmap? = null
                        var bitmap: Bitmap? = null
                        try {
                            val buffer = screenshot.hardwareBuffer
                            try {
                                hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                                bitmap = hardwareBitmap?.copy(Bitmap.Config.ARGB_8888, false)
                            } finally {
                                buffer.close()
                            }
                        } catch (error: Exception) {
                            Log.w(TAG, "Could not materialize Accessibility screenshot", error)
                        } finally {
                            hardwareBitmap?.recycle()
                        }

                        val captured = bitmap
                        if (captured == null) {
                            finishScreenshotCapture()
                            return
                        }
                        try {
                            // Collect only editable/password field geometry on the service callback thread.
                            val editableBounds = runCatching { collectEditableBounds(packageName) }
                                .getOrDefault(emptyList())
                            scanner.execute {
                                try {
                                    if (AppChatMonitor.isEnabled(this@ChatAccessibilityService, packageName) &&
                                        activeVisitPackage == packageName
                                    ) {
                                        analyzeFullScreenScreenshot(packageName, captured, editableBounds)
                                    }
                                } catch (error: Exception) {
                                    Log.e(TAG, "Screenshot chat analysis failed for package=$packageName", error)
                                } finally {
                                    captured.recycle()
                                    mainHandler.post { finishScreenshotCapture() }
                                }
                            }
                        } catch (error: Exception) {
                            captured.recycle()
                            finishScreenshotCapture()
                            Log.w(TAG, "Could not queue screenshot OCR", error)
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        finishScreenshotCapture()
                        Log.w(TAG, "Accessibility screenshot failed: code=$errorCode")
                    }
                }
            )
        } catch (error: Exception) {
            finishScreenshotCapture()
            Log.w(TAG, "Could not request Accessibility screenshot", error)
        }
    }

    private fun schedulePendingScreenshot(packageName: String, delayMs: Long) {
        pendingScreenshotPackage = packageName
        pendingScreenshotTask?.let(mainHandler::removeCallbacks)
        val task = Runnable {
            pendingScreenshotTask = null
            val nextPackage = pendingScreenshotPackage
            pendingScreenshotPackage = null
            if (nextPackage != null) captureScreenScreenshot(nextPackage)
        }
        pendingScreenshotTask = task
        mainHandler.postDelayed(task, delayMs.coerceAtLeast(100L))
    }

    private fun finishScreenshotCapture() {
        screenshotInFlight.set(false)
        val pending = pendingScreenshotPackage ?: return
        pendingScreenshotPackage = null
        schedulePendingScreenshot(pending, 1_000L)
    }

    private data class OcrLine(val value: String, val bounds: Rect)

    /**
     * OCR the whole visible screen, not just chat bubbles. Images and recognized text stay
     * on-device; editable/password regions are excluded using Accessibility bounds only.
     */
    private fun analyzeFullScreenScreenshot(
        packageName: String,
        bitmap: Bitmap,
        editableBounds: List<Rect>
    ) {
        val recognized = try {
            Tasks.await(
                textRecognizer.process(InputImage.fromBitmap(bitmap, 0)),
                8,
                TimeUnit.SECONDS
            )
        } catch (error: Exception) {
            Log.w(TAG, "ML Kit could not recognize screen for package=" + packageName, error)
            return
        }

        val height = bitmap.height.coerceAtLeast(1)
        val visibleLines = recognized.textBlocks
            .flatMap { it.lines }
            .mapNotNull { line ->
                val bounds = line.boundingBox ?: return@mapNotNull null
                val value = line.text.trim()
                if (value.isBlank()) null else OcrLine(value, Rect(bounds))
            }
            .filter { line ->
                val overlapsInput = editableBounds.any { input ->
                    line.bounds.left < input.right && line.bounds.right > input.left &&
                        line.bounds.top < input.bottom && line.bounds.bottom > input.top
                }
                line.value.length in 2..1_200 &&
                    line.bounds.top >= 0 && line.bounds.bottom <= height &&
                    !overlapsInput &&
                    !isCommonUiText(line.value) &&
                    !MonitorStore.isScreenUiArtifact(line.value)
            }
            .sortedBy { it.bounds.top }
            .distinctBy { normalize(it.value) }
            .map { it.value }
            .takeLast(40)

        if (visibleLines.isEmpty()) {
            Log.d(TAG, "Full-screen OCR found no usable text package=" + packageName)
            return
        }

        val transcript = visibleLines.joinToString(" ").takeLast(5_000)
        if (transcript.length < 8) return
        val fingerprint = normalize(packageName + "|" + transcript)
        if (!markIfNew(
                recentlyCaptured,
                "full-screen|" + fingerprint,
                SystemClock.elapsedRealtime(),
                20_000L
            )
        ) return

        // URLs are checked locally; external VirusTotal checks remain a separate opt-in.
        scanVisibleLinks(packageName, visibleLines)

        val risk = ScamDetector.analyzeConversation(transcript)
        if (risk.level < 1) return

        val appName = SocialListener.apps[packageName] ?: runCatching {
            packageManager.getApplicationInfo(packageName, 0).let {
                packageManager.getApplicationLabel(it).toString()
            }
        }.getOrDefault(packageName)
        val warning = ScamWarningCopy.fromReasons(risk.reasons)
        val title = warning.title
        val detail = ("Nội dung đang hiển thị trên " + appName + ": " + warning.message).take(700)
        val eventId = AppChatMonitor.newEventId()
        val dedupeKey = "full-screen|" + packageName + "|" + fingerprint.hashCode()
        val shown = Notifier.show(
            this,
            title,
            detail,
            speechText = warning.message,
            feedbackEventId = eventId,
            feedbackCategory = risk.reasons.take(3).joinToString("|"),
            feedbackConfidence = if (risk.level >= 2) "HIGH" else "MEDIUM",
            learningText = transcript,
            dedupeKey = dedupeKey,
            alertLevel = risk.level
        )
        if (shown) {
            Store.log(this, if (risk.level >= 2) 2 else 1, title, detail)
            Store.putStr(this, "last_chat_review_event", eventId)
            Alerter.fire(this, risk.level)
        }
        Log.i(TAG, "Full-screen OCR package=" + packageName +
            " score=" + risk.score + " lines=" + visibleLines.size)
    }

    /** Read only input geometry, never the text or labels inside editable/password fields. */
    private fun collectEditableBounds(packageName: String): List<Rect> {
        val root = findAppWindowRoot(packageName) ?: return emptyList()
        val result = mutableListOf<Rect>()
        val pending = ArrayDeque<AccessibilityNodeInfo>()
        pending.addLast(root)
        var visited = 0
        while (pending.isNotEmpty() && visited < 1_200) {
            val node = pending.removeLast()
            visited++
            try {
                val className = node.className?.toString().orEmpty()
                val isInput = node.isEditable || node.isPassword ||
                    className.contains("EditText", ignoreCase = true) ||
                    className.contains("AutoCompleteTextView", ignoreCase = true)
                if (node.isVisibleToUser && isInput) {
                    val bounds = Rect()
                    node.getBoundsInScreen(bounds)
                    if (!bounds.isEmpty) result += bounds
                }
                for (index in 0 until node.childCount) {
                    val child = runCatching { node.getChild(index) }.getOrNull()
                    if (child != null) pending.addLast(child)
                }
            } catch (_: Exception) {
                // The app view tree may change while the screen is captured.
            } finally {
                runCatching { node.recycle() }
            }
        }
        while (pending.isNotEmpty()) runCatching { pending.removeLast().recycle() }
        return result
    }

    /** Fallback for Android 7-10, where Accessibility screenshot APIs are unavailable. */
    private fun scanCurrentScreenTree(packageName: String) {
        if (!AppChatMonitor.isEnabled(this, packageName) || activeVisitPackage != packageName) return
        val root = findAppWindowRoot(packageName)
        if (root == null) {
            Log.w(TAG, "No Accessibility root for screen package=" + packageName)
            return
        }
        if (root.packageName?.toString() != packageName) {
            Log.w(TAG, "Accessibility root package mismatch for package=" + packageName)
            runCatching { root.recycle() }
            return
        }

        val snapshot = collectVisibleText(root)
        analyzeAppVisibleSnapshot(packageName, snapshot)
    }

    /** Analyze all visible non-editable text nodes on older Android versions. */
    private fun analyzeAppVisibleSnapshot(packageName: String, snapshot: ScreenSnapshot) {
        if (!AppChatMonitor.isEnabled(this, packageName)) return

        val visibleLines = snapshot.nodes.asSequence()
            .filter { node ->
                node.value.length in 2..1_200 &&
                    node.bounds.top >= 0 &&
                    node.bounds.bottom <= snapshot.screenHeight &&
                    !isCommonUiText(node.value) &&
                    !MonitorStore.isScreenUiArtifact(node.value)
            }
            .sortedBy { it.bounds.top }
            .distinctBy { normalize(it.value) }
            .map { it.value.trim() }
            .toList()
            .takeLast(40)
        if (visibleLines.isEmpty()) return

        val transcript = visibleLines.joinToString(" ").takeLast(5_000)
        if (transcript.length < 8) return
        val fingerprint = normalize(packageName + "|" + transcript)
        if (!markIfNew(
                recentlyCaptured,
                "full-screen-tree|" + fingerprint,
                SystemClock.elapsedRealtime(),
                20_000L
            )
        ) return

        scanVisibleLinks(packageName, visibleLines)
        val risk = ScamDetector.analyzeConversation(transcript)
        if (risk.level < 1) return

        val appName = SocialListener.apps[packageName] ?: runCatching {
            packageManager.getApplicationInfo(packageName, 0).let {
                packageManager.getApplicationLabel(it).toString()
            }
        }.getOrDefault(packageName)
        val warning = ScamWarningCopy.fromReasons(risk.reasons)
        val title = warning.title
        val detail = ("Nội dung đang hiển thị trên " + appName + ": " + warning.message).take(700)
        val eventId = AppChatMonitor.newEventId()
        val dedupeKey = "full-screen|" + packageName + "|" + fingerprint.hashCode()
        val shown = Notifier.show(
            this,
            title,
            detail,
            speechText = warning.message,
            feedbackEventId = eventId,
            feedbackCategory = risk.reasons.take(3).joinToString("|"),
            feedbackConfidence = if (risk.level >= 2) "HIGH" else "MEDIUM",
            learningText = transcript,
            dedupeKey = dedupeKey,
            alertLevel = risk.level
        )
        if (shown) {
            Store.log(this, if (risk.level >= 2) 2 else 1, title, detail)
            Store.putStr(this, "last_chat_review_event", eventId)
            Alerter.fire(this, risk.level)
        }
        Log.i(TAG, "Full-screen tree package=" + packageName +
            " score=" + risk.score + " lines=" + visibleLines.size)
    }

    /**
     * Quét các URL đang hiển thị trong chat bằng bộ kiểm tra cục bộ.
     * Không mở URL, không gửi query/token của URL sang bên thứ ba.
     * Việc phân tích hội thoại lên AI server vẫn tuân theo lựa chọn đồng ý riêng.
     */
    private fun scanVisibleLinks(
        packageName: String,
        visibleLines: List<String>,
        alertContextKey: String? = null
    ) {
        val urlPattern = Regex("""(?i)\b(?:https?://|www\.)[^\s<>{}\[\]"']+""")
        val urls = visibleLines.flatMap { line -> urlPattern.findAll(line).map { it.value }.toList() }
            .map { it.trim().trimEnd('.', ',', ';', ':', '!', '?', ')', ']', '}') }
            .filter { it.length in 8..2048 }
            .distinctBy { it.lowercase(Locale.ROOT) }

        val appName = SocialListener.apps[packageName] ?: "ứng dụng đang mở"
        for (rawUrl in urls) {
            val url = if (rawUrl.startsWith("www.", ignoreCase = true)) "https://$rawUrl" else rawUrl
            val cacheKey = packageName + "|" + url.lowercase(Locale.ROOT)
            if (!markIfNew(
                    recentlyScannedLinks,
                    cacheKey,
                    SystemClock.elapsedRealtime(),
                    15 * 60 * 1000L
                )
            ) continue

            val host = url.substringAfter("://", url)
                .substringBefore('/').substringBefore('?').substringBefore('#').take(100)
            val alertKey = alertContextKey?.takeIf { it.isNotBlank() }
                ?: "visible-url|$packageName|${url.lowercase(Locale.ROOT)}"

            // On-device heuristics always run locally and do not upload the URL.
            val linkRisk = runCatching { linkCheck(url) }.getOrNull()
            if (linkRisk != null && linkRisk.score >= 45) {
                val level = if (linkRisk.score >= 70) 2 else 1
                val title = if (level == 2) "Cảnh báo: liên kết đáng ngờ" else "Liên kết cần thận trọng"
                val reasons = linkRisk.reasons.take(4).joinToString(" · ")
                    .ifBlank { "Có một số dấu hiệu bất thường về đường dẫn." }
                val detail = (
                    "$appName đang hiển thị liên kết $host. " +
                        "Điểm cảnh báo cục bộ: ${linkRisk.score}/100. " +
                        "Dấu hiệu: $reasons. Không mở liên kết hoặc nhập OTP, mật khẩu hay thông tin ngân hàng."
                    ).take(700)

                val shown = Notifier.show(
                    this, title, detail,
                    dedupeKey = alertKey,
                    alertLevel = level
                )
                if (shown) {
                    Store.log(this, level, title, detail)
                    Alerter.fire(this, level)
                }
                Log.i(TAG, "Visible URL flagged locally: package=$packageName host=$host score=${linkRisk.score}")
            }

            // VirusTotal upload is a separate user opt-in, independent from Accessibility
            // and conversation-AI consent. The API key stays on the server, never in the APK.
            if (UrlThreatMonitor.isEnabled(this) && Store.str(this, "token").isNotBlank()) {
                val (code, response) = Api.callBlocking(
                    this,
                    "POST",
                    "/api/scan/url",
                    JSONObject().put("url", url)
                )
                if (code in 200..299 && response != null) {
                    val verdict = response.optString("verdict")
                    val malicious = response.optInt("malicious", 0).coerceAtLeast(0)
                    val suspicious = response.optInt("suspicious", 0).coerceAtLeast(0)
                    if (verdict == "malicious" || malicious > 0) {
                        val title = "Cảnh báo: VirusTotal phát hiện liên kết độc hại"
                        val detail = "$appName đang hiển thị liên kết $host. VirusTotal ghi nhận $malicious nguồn phát hiện độc hại và $suspicious nguồn nghi ngờ. Không mở liên kết.".take(700)
                        val shown = Notifier.show(
                            this, title, detail,
                            dedupeKey = alertKey,
                            alertLevel = 2
                        )
                        if (shown) {
                            Store.log(this, 2, title, detail)
                            Alerter.fire(this, 2)
                        }
                    } else if (verdict == "suspicious" || suspicious > 0) {
                        val title = "VirusTotal đánh dấu liên kết cần kiểm tra"
                        val detail = "$appName đang hiển thị liên kết $host. VirusTotal ghi nhận $suspicious nguồn nghi ngờ. Hãy xác minh qua kênh chính thức.".take(700)
                        val shown = Notifier.show(
                            this, title, detail,
                            dedupeKey = alertKey,
                            alertLevel = 1
                        )
                        if (shown) {
                            Store.log(this, 1, title, detail)
                            Alerter.fire(this, 1)
                        }
                    } else if (verdict == "pending") {
                        Log.i(TAG, "VirusTotal scan submitted: package=$packageName host=$host")
                    } else {
                        Log.i(TAG, "VirusTotal report returned no detections: package=$packageName host=$host")
                    }
                } else {
                    Log.w(TAG, "VirusTotal URL scan unavailable: http=$code host=$host")
                }
            }
        }
    }


    /**
     * Lấy tiêu đề cuộc trò chuyện từ vùng thanh tiêu đề, không đoán từ toàn bộ nội dung.
     * Nếu không nhận diện được tiêu đề ổn định, luồng AI sẽ bỏ qua để tránh trộn hai chat.
     */
    private fun findConversationTitle(snapshot: ScreenSnapshot, packageName: String): String? {
        if (!snapshot.hasComposer) return null
        val appLabel = normalize(SocialListener.apps[packageName].orEmpty())
        val knownAppLabels = setOf(
            "zalo", "messenger", "messenger lite", "facebook", "telegram",
            "viber", "instagram", "whatsapp", "tiktok", "tin nhan google"
        )
        return snapshot.nodes.asSequence()
            .filter { node ->
                val value = node.value.trim()
                val normalized = normalize(value)
                value.length in 2..70 &&
                    value.split(Regex("\\s+")).size <= 7 &&
                    node.bounds.top >= (snapshot.screenHeight * 0.035f).toInt() &&
                    node.bounds.top <= (snapshot.screenHeight * 0.18f).toInt() &&
                    !isCommonUiText(value) &&
                    !MonitorStore.isScreenUiArtifact(value) &&
                    normalized !in knownAppLabels &&
                    normalized != appLabel &&
                    !value.contains("http", ignoreCase = true) &&
                    !value.matches(Regex("^[+0-9() .:-]{5,}$"))
            }
            .sortedWith(
                compareBy<VisibleText> { it.bounds.top }
                    .thenByDescending { it.bounds.width() }
            )
            .firstOrNull()
            ?.value
            ?.trim()
            ?.takeIf { it.isNotBlank() }
    }

    /**
     * Tên người gửi chỉ được suy ra từ nhãn ngắn hiển thị gần một đoạn tin nhắn.
     * Nếu cây Accessibility không cung cấp nhãn đủ rõ, trả null thay vì đoán.
     */
    private fun findLikelySenderName(snapshot: ScreenSnapshot): String? {
        val candidates = snapshot.nodes.filter { node ->
            val value = node.value.trim()
            value.length in 2..40 &&
                value.split(Regex("\\s+")).size <= 5 &&
                node.bounds.top >= (snapshot.screenHeight * 0.08f).toInt() &&
                node.bounds.bottom <= (snapshot.composerTop ?: snapshot.screenHeight) &&
                !isCommonUiText(value) &&
                !MonitorStore.isScreenUiArtifact(value) &&
                !value.contains("@") &&
                !value.contains("http", ignoreCase = true) &&
                !value.matches(Regex("^[+0-9() .-]{5,}$")) &&
                normalize(value) !in setOf("zalo", "messenger", "facebook")
        }
        val messageBodies = snapshot.nodes.filter { node ->
            node.value.trim().length >= 24 &&
                node.bounds.bottom <= (snapshot.composerTop ?: snapshot.screenHeight)
        }

        val paired = candidates.mapNotNull { candidate ->
            val followingBody = messageBodies
                .filter { body ->
                    body.bounds.top >= candidate.bounds.bottom - 12 &&
                        body.bounds.top - candidate.bounds.bottom <= 110 &&
                        kotlin.math.abs(body.bounds.centerX() - candidate.bounds.centerX()) <=
                            (snapshot.screenWidth * 0.65f).toInt()
                }
                .minByOrNull { it.bounds.top - candidate.bounds.bottom }
            followingBody?.let { candidate to it }
        }
        return paired.maxByOrNull { it.second.bounds.top }?.first?.value?.trim()
    }

    private data class ScreenSnapshot(
        val nodes: List<VisibleText>,
        val screenWidth: Int,
        val screenHeight: Int,
        val hasComposer: Boolean,
        val composerTop: Int?
    )

    private fun findAppWindowRoot(packageName: String): AccessibilityNodeInfo? {
        val active = rootInActiveWindow
        if (active?.packageName?.toString() == packageName) return active
        runCatching { active?.recycle() }

        for (window in windows) {
            val candidate = runCatching { window.root }.getOrNull() ?: continue
            if (candidate.packageName?.toString() == packageName) return candidate
            runCatching { candidate.recycle() }
        }
        return null
    }

    /**
     * Ước lượng phía gửi từ vị trí bong bóng trong cây Accessibility.
     * Chỉ gán SELF/OTHER khi bố cục nghiêng rõ về một bên; không xem đây là danh tính đã xác minh.
     */
    private fun inferSenderRole(
        node: AccessibilityNodeInfo,
        textBounds: Rect,
        screenWidth: Int
    ): Pair<String, Double> {
        val safeWidth = screenWidth.coerceAtLeast(1)
        var ancestor = runCatching { node.parent }.getOrNull()
        var depth = 0
        while (ancestor != null && depth < 3) {
            val parentNode = ancestor
            val parentBounds = Rect()
            try {
                parentNode.getBoundsInScreen(parentBounds)
                val parentWidth = parentBounds.width()
                val leftRatio = parentBounds.left.toFloat() / safeWidth
                val rightRatio = parentBounds.right.toFloat() / safeWidth
                val centerRatio = parentBounds.centerX().toFloat() / safeWidth
                if (!parentBounds.isEmpty && parentWidth in 48..(safeWidth * 0.92f).toInt()) {
                    if (leftRatio >= 0.32f && centerRatio >= 0.60f) return "SELF" to 0.82
                    if (rightRatio <= 0.68f && centerRatio <= 0.40f) return "OTHER" to 0.82
                }
                ancestor = runCatching { parentNode.parent }.getOrNull()
            } catch (_: Exception) {
                ancestor = null
            } finally {
                runCatching { parentNode.recycle() }
            }
            depth++
        }

        val leftRatio = textBounds.left.toFloat() / safeWidth
        val rightRatio = textBounds.right.toFloat() / safeWidth
        val centerRatio = textBounds.centerX().toFloat() / safeWidth
        return when {
            // Long incoming Messenger bubbles can reach the screen center even though
            // their left edge is clearly aligned with the incoming-message column.
            leftRatio <= 0.22f && centerRatio <= 0.60f -> "OTHER" to 0.58
            rightRatio >= 0.78f && centerRatio >= 0.40f -> "SELF" to 0.58
            centerRatio >= 0.70f -> "SELF" to 0.62
            centerRatio <= 0.30f -> "OTHER" to 0.62
            else -> "UNKNOWN" to 0.0
        }
    }

    private fun collectVisibleText(root: AccessibilityNodeInfo): ScreenSnapshot {
        val metrics = resources.displayMetrics
        val width = metrics.widthPixels.coerceAtLeast(1)
        val height = metrics.heightPixels.coerceAtLeast(1)
        val result = mutableListOf<VisibleText>()
        val pending = ArrayDeque<AccessibilityNodeInfo>()
        pending.addLast(root)
        var visited = 0
        var hasComposer = false
        var composerTop: Int? = null

        while (pending.isNotEmpty() && visited < 1600) {
            val node = pending.removeLast()
            visited++
            try {
                val bounds = Rect()
                node.getBoundsInScreen(bounds)
                val className = node.className?.toString().orEmpty()
                val isInput = node.isEditable ||
                    className.contains("EditText", ignoreCase = true) ||
                    className.contains("AutoCompleteTextView", ignoreCase = true)
                if (isInput && bounds.bottom >= (height * 0.45f).toInt()) {
                    hasComposer = true
                    composerTop = composerTop?.let { minOf(it, bounds.top) } ?: bounds.top
                }

                if (node.isVisibleToUser && !node.isPassword && !isInput && !bounds.isEmpty) {
                    // Ưu tiên text thật của node. contentDescription của nút Zalo thường là
                    // "Mở nơi gửi ảnh", "Gọi video"... nên chỉ dùng làm fallback cho node
                    // không tương tác, không focus để tránh biến nút giao diện thành tin nhắn.
                    val textValue = node.text?.toString()?.trim().orEmpty()
                    if (textValue.length in 2..1200) {
                        val sender = inferSenderRole(node, bounds, width)
                        result += VisibleText(
                            textValue, Rect(bounds),
                            senderRole = sender.first,
                            senderConfidence = sender.second
                        )
                    } else {
                        val description = node.contentDescription?.toString()?.trim().orEmpty()
                        if (
                            !node.isClickable &&
                            !node.isFocusable &&
                            description.length in 2..800 &&
                            !isCommonUiText(description) &&
                            !MonitorStore.isScreenUiArtifact(description)
                        ) {
                            val sender = inferSenderRole(node, bounds, width)
                            result += VisibleText(
                                description, Rect(bounds),
                                fromContentDescription = true,
                                senderRole = sender.first,
                                senderConfidence = sender.second
                            )
                        }
                    }
                }

                for (index in 0 until node.childCount) {
                    val child = runCatching { node.getChild(index) }.getOrNull()
                    if (child != null) pending.addLast(child)
                }
            } catch (_: Exception) {
                // A live app can replace its view tree while it is being inspected.
            } finally {
                runCatching { node.recycle() }
            }
        }

        while (pending.isNotEmpty()) runCatching { pending.removeLast().recycle() }

        // Collapse duplicate parent/child labels while retaining the narrower text-node bounds.
        val deduplicated = result
            .groupBy { normalize(it.value) + "|" + (it.bounds.centerY() / 10) }
            .values
            .mapNotNull { group ->
                group.minWithOrNull(
                    compareBy<VisibleText> { if (it.fromContentDescription) 1 else 0 }
                        .thenBy { it.bounds.width() }
                )
            }

        return ScreenSnapshot(deduplicated, width, height, hasComposer, composerTop)
    }

    private fun isCommonUiText(value: String): Boolean {
        val text = normalize(value)
        if (text.matches(Regex("^\\d{1,2}[:.]\\d{2}([ ]?(am|pm))?$"))) return true
        val labels = setOf(
            "nhap tin nhan", "soan tin nhan", "gui", "tim kiem",
            "dang hoat dong", "hoat dong", "online", "da xem",
            "da gui", "delivered", "seen", "search", "message",
            "tro ve", "goi dien thoai", "goi video", "xem them thong tin khac",
            "mo ban phim bieu tuong cam xuc", "mo noi gui cac dinh kem khac",
            "mo noi soan tin nhan thoai", "mo noi gui hinh anh",
            "gui tin nhan di", "send message", "back", "video call",
            "open attachments", "open voice message composer", "open image picker"
        )
        return text in labels
    }

    private fun markIfNew(
        cache: LinkedHashMap<String, Long>,
        key: String,
        now: Long,
        ttl: Long
    ): Boolean = synchronized(cache) {
        val iterator = cache.entries.iterator()
        while (iterator.hasNext()) {
            if (now - iterator.next().value > ttl) iterator.remove()
        }
        if (cache.containsKey(key)) return@synchronized false
        cache[key] = now
        while (cache.size > 512) {
            val first = cache.entries.iterator()
            if (first.hasNext()) {
                first.next()
                first.remove()
            } else break
        }
        true
    }

    private fun normalize(value: String): String {
        val decomposed = Normalizer.normalize(value.lowercase(Locale.ROOT), Normalizer.Form.NFD)
        return decomposed.replace(Regex("\\p{Mn}+"), "")
            .replace('đ', 'd')
            .replace(Regex("[^a-z0-9 ]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        if (activeService === this) activeService = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        pendingScan?.let(mainHandler::removeCallbacks)
        pendingScreenshotTask?.let(mainHandler::removeCallbacks)
        pendingScreenshotTask = null
        pendingScreenshotPackage = null
        if (activeService === this) activeService = null
        scanner.shutdownNow()
        if (textRecognizerDelegate.isInitialized()) {
            runCatching { textRecognizer.close() }
        }
        super.onDestroy()
    }
}
