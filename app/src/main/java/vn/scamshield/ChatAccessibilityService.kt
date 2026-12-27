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
 * Uses Accessibility events only as triggers. On Android 11+, the main chat-analysis path
 * captures a screen image and runs on-device ML Kit OCR; it does not read message text from
 * AccessibilityNodeInfo. Android 9-10 retain a tree-reading fallback because screenshot capture
 * is not exposed by the Accessibility API on those releases. Cloud AI remains a separate opt-in.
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
    @Volatile private var allowedPackages: Set<String> = emptySet()
    @Volatile private var activeVisitPackage: String? = null
    @Volatile private var activeVisitConversationKey: String? = null
    private var pendingScan: Runnable? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeService = this
        updatePackageFilter()
    }

    fun updatePackageFilter() {
        val packages = AppChatMonitor.enabledPackages(this).toList()
        allowedPackages = packages.toSet()
        val info = serviceInfo
        info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
            AccessibilityEvent.TYPE_VIEW_SCROLLED
        info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
        info.notificationTimeout = 400
        info.flags = AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
            AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        // Empty packageNames can mean "all packages" on some implementations; use a non-app sentinel.
        info.packageNames = if (packages.isEmpty()) arrayOf(EMPTY_PACKAGE_SENTINEL) else packages.toTypedArray()
        serviceInfo = info
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val currentEvent = event ?: return
        val pkg = currentEvent.packageName?.toString() ?: return
        if (!AppChatMonitor.isEnabled(this, pkg)) {
            if (currentEvent.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                activeVisitPackage = null
                activeVisitConversationKey = null
            }
            return
        }
        if (pkg !in allowedPackages) {
            // Leaving a monitored chat app ends the current visit. The short reminder
            // cooldown below prevents system-window transitions from speaking repeatedly.
            if (currentEvent.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                activeVisitPackage = null
                activeVisitConversationKey = null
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
            scanSelectedConversation(pkg)
        }
        pendingScan = task
        mainHandler.postDelayed(task, 350L)
    }

    private fun scanSelectedConversation(packageName: String) {
        if (!AppChatMonitor.isEnabled(this, packageName)) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            captureConversationScreenshot(packageName)
        } else {
            // API 24-29 do not expose AccessibilityService.takeScreenshot().
            scanSelectedConversationTree(packageName)
        }
    }

    /**
     * Android 11+: Accessibility events only trigger one rate-limited screenshot.
     * OCR and scam analysis run on the worker thread; screenshots are never uploaded.
     */
    private fun captureConversationScreenshot(packageName: String) {
        if (!AppChatMonitor.isEnabled(this, packageName) ||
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
                            scanner.execute {
                                try {
                                    if (AppChatMonitor.isEnabled(this@ChatAccessibilityService, packageName)) {
                                        analyzeConversationScreenshot(packageName, captured)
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
            if (nextPackage != null) captureConversationScreenshot(nextPackage)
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
     * Analyze a static screenshot only when OCR finds a conversation header and composer.
     * Incoming message bubbles are identified by their left-side alignment; the sender name
     * is optional for detection and is used as context for the alert announcement.
     */
    private fun analyzeConversationScreenshot(packageName: String, bitmap: Bitmap) {
        val recognized = try {
            Tasks.await(
                textRecognizer.process(InputImage.fromBitmap(bitmap, 0)),
                8,
                TimeUnit.SECONDS
            )
        } catch (error: Exception) {
            Log.w(TAG, "ML Kit could not recognize chat screenshot", error)
            return
        }

        val lines = recognized.textBlocks
            .flatMap { it.lines }
            .mapNotNull { line ->
                val bounds = line.boundingBox ?: return@mapNotNull null
                val value = line.text.trim()
                if (value.isBlank()) null else OcrLine(value, Rect(bounds))
            }
            .sortedBy { it.bounds.top }

        if (lines.isEmpty()) return
        val width = bitmap.width.coerceAtLeast(1)
        val height = bitmap.height.coerceAtLeast(1)
        val conversationTitle = findScreenshotConversationTitle(lines, width, height, packageName)
        if (conversationTitle.isNullOrBlank()) {
            Log.d(TAG, "OCR skip: no conversation name in header package=$packageName")
            return
        }

        val composerTop = lines
            .filter { it.bounds.top >= (height * 0.80f).toInt() && isComposerCue(it.value) }
            .minOfOrNull { it.bounds.top }
        if (composerTop == null) {
            Log.d(TAG, "OCR skip: no message composer package=$packageName title=$conversationTitle")
            return
        }

        val incomingLines = lines.filter { line ->
            val value = line.value.trim()
            val leftRatio = line.bounds.left.toFloat() / width
            val centerRatio = line.bounds.centerX().toFloat() / width
            line.bounds.top >= (height * 0.13f).toInt() &&
                line.bounds.bottom <= composerTop &&
                value.length in 2..1_200 &&
                !isCommonUiText(value) &&
                !MonitorStore.isScreenUiArtifact(value) &&
                normalize(value) != normalize(conversationTitle) &&
                // Incoming bubbles start on the left. Long bubbles may extend past center.
                leftRatio <= 0.30f && centerRatio <= 0.70f
        }.sortedBy { it.bounds.top }

        if (incomingLines.isEmpty()) {
            Log.d(TAG, "OCR skip: no left-aligned incoming message bubbles package=$packageName")
            return
        }

        // Merge OCR lines belonging to the same bubble while preserving separate messages.
        val messageBlocks = mutableListOf<MutableList<OcrLine>>()
        incomingLines.forEach { line ->
            val current = messageBlocks.lastOrNull()
            val previous = current?.lastOrNull()
            val sameBubble = previous != null &&
                line.bounds.top - previous.bounds.bottom <= (height * 0.035f).toInt().coerceAtLeast(28) &&
                kotlin.math.abs(line.bounds.left - previous.bounds.left) <= (width * 0.08f).toInt().coerceAtLeast(24)
            if (sameBubble) current!!.add(line) else messageBlocks.add(mutableListOf(line))
        }
        val visibleIncoming = messageBlocks
            .map { block -> block.joinToString(" ") { it.value }.trim() }
            .filter { it.length in 2..2_400 }
            .takeLast(8)
        val transcript = visibleIncoming.joinToString("\n")
        if (transcript.isBlank()) return

        val fingerprint = normalize(
            packageName + "|" + conversationTitle + "|" + visibleIncoming.joinToString("|").takeLast(2_400)
        )
        if (!markIfNew(
                recentlyCaptured,
                packageName + "|" + fingerprint,
                SystemClock.elapsedRealtime(),
                90_000L
            )
        ) return

        val conversationKey = "accessibility-screenshot|$packageName|" + normalize(conversationTitle)
        scanVisibleLinks(packageName, visibleIncoming, conversationKey)

        if (ConversationAiMonitor.isEnabled(this) && Store.str(this, "token").isNotBlank()) {
            val aiMessages = visibleIncoming.map {
                AccessibilityConversationMessage(
                    text = it,
                    senderRole = "OTHER",
                    senderConfidence = 0.58
                )
            }
            MonitorStore.captureAccessibilitySnapshot(
                this,
                packageName,
                conversationTitle,
                aiMessages
            )
        }

        val risk = ScamDetector.analyzeConversation(transcript)
        if (risk.level < 1) return

        val warning = ScamWarningCopy.fromReasons(risk.reasons)
        val title = warning.title
        val appName = SocialListener.apps[packageName] ?: "ứng dụng nhắn tin"
        val detail = ("Trên " + appName + ", cuộc trò chuyện với " + conversationTitle + ": " + warning.message).take(700)
        val eventId = AppChatMonitor.newEventId()
        val newestMessage = visibleIncoming.last()
        val dedupeKey = Notifier.chatMessageDedupeKey(packageName, conversationTitle, newestMessage)
        val shown = Notifier.show(
            this,
            title,
            detail,
            feedbackEventId = eventId,
            feedbackCategory = risk.reasons.take(3).joinToString("|"),
            feedbackConfidence = if (risk.level >= 2) "HIGH" else "MEDIUM",
            chatAlert = true,
            chatSenderName = conversationTitle,
            chatRiskLevel = risk.level,
            chatAnnouncement = warning.message,
            learningText = transcript,
            dedupeKey = dedupeKey,
            alertLevel = risk.level
        )
        if (shown) {
            Store.log(this, if (risk.level >= 2) 2 else 1, title, detail)
            Store.putStr(this, "last_chat_review_event", eventId)
            Alerter.fire(this, risk.level)
        }
    }

    private fun findScreenshotConversationTitle(
        lines: List<OcrLine>,
        screenWidth: Int,
        screenHeight: Int,
        packageName: String
    ): String? {
        val appLabel = normalize(SocialListener.apps[packageName].orEmpty())
        val knownAppLabels = setOf(
            "zalo", "messenger", "messenger lite", "facebook",
            "telegram", "viber", "instagram", "whatsapp", "tiktok"
        )
        return lines.asSequence()
            .filter { line ->
                val value = line.value.trim()
                val normalized = normalize(value)
                value.length in 2..70 &&
                    value.split(Regex("\\s+")).size <= 7 &&
                    line.bounds.top >= (screenHeight * 0.025f).toInt() &&
                    line.bounds.top <= (screenHeight * 0.17f).toInt() &&
                    line.bounds.left >= (screenWidth * 0.06f).toInt() &&
                    line.bounds.left <= (screenWidth * 0.45f).toInt() &&
                    !isCommonUiText(value) &&
                    !MonitorStore.isScreenUiArtifact(value) &&
                    normalized !in knownAppLabels &&
                    normalized != appLabel &&
                    !value.contains("http", ignoreCase = true) &&
                    !value.matches(Regex("^[+0-9() .:-]{5,}$"))
            }
            .minByOrNull { it.bounds.top }
            ?.value
            ?.trim()
            ?.take(70)
    }

    private fun isComposerCue(value: String): Boolean {
        val normalized = normalize(value)
        return normalized in setOf(
            "nhan tin", "nhap tin nhan", "soan tin nhan",
            "message", "type a message", "send a message", "write a message",
            "nhan tin nhan"
        ) || normalized.startsWith("nhap tin nhan ")
    }

    /** Fallback for Android 9-10, where Accessibility screenshot APIs are unavailable. */
    private fun scanSelectedConversationTree(packageName: String) {
        if (!AppChatMonitor.isEnabled(this, packageName)) return
        val root = findAppWindowRoot(packageName)
        if (root == null) {
            Log.w(TAG, "No accessibility root for package=$packageName")
            return
        }
        if (root.packageName?.toString() != packageName) {
            Log.w(TAG, "Accessibility root package mismatch for package=$packageName")
            runCatching { root.recycle() }
            return
        }

        val snapshot = collectVisibleText(root)
        Log.d(TAG, "Fallback tree snapshot package=$packageName nodes=${snapshot.nodes.size} composer=${snapshot.hasComposer}")
        analyzeAppVisibleSnapshot(packageName, snapshot)
    }

    /**
     * App-level mode analyzes only currently visible, non-editable text nodes in supported packages.
     * When cloud AI is separately enabled, newly visible text is stored in a per-thread local queue.
     */
    private fun analyzeAppVisibleSnapshot(packageName: String, snapshot: ScreenSnapshot) {
        if (!AppChatMonitor.isEnabled(this, packageName)) return

        // Fail closed unless this looks like an actual conversation, not a feed, shop,
        // product page, search screen, comments page, or advertisement.
        if (!snapshot.hasComposer || snapshot.composerTop == null) {
            Log.d(TAG, "Skip non-chat screen: no message composer package=$packageName")
            return
        }
        val conversationTitle = findConversationTitle(snapshot, packageName)
        if (conversationTitle.isNullOrBlank()) {
            Log.d(TAG, "Skip non-chat screen: no stable conversation title package=$packageName")
            return
        }

        val contentBottom = snapshot.composerTop
        val visibleNodes = snapshot.nodes.asSequence()
            .filter { node ->
                node.value.length in 3..1200 &&
                    node.bounds.top >= (snapshot.screenHeight * 0.08f).toInt() &&
                    node.bounds.bottom <= contentBottom &&
                    !isCommonUiText(node.value) &&
                    !MonitorStore.isScreenUiArtifact(node.value) &&
                    normalize(node.value) != normalize(conversationTitle)
            }
            .sortedBy { it.bounds.top }
            .distinctBy { normalize(it.value) }
            .toList()

        // Only confidently incoming bubbles feed local chat detection. This prevents
        // product descriptions, prices, buttons, and the user's own messages from being
        // interpreted as requests sent to the user.
        val incomingNodes = visibleNodes.filter {
            it.senderRole == "OTHER" && it.senderConfidence >= 0.55
        }
        if (incomingNodes.isEmpty()) {
            Log.d(TAG, "Skip non-chat screen: no confidently incoming message bubble package=$packageName")
            return
        }

        val transcriptMessages = incomingNodes.takeLast(8)
        val visibleIncoming = transcriptMessages.map { it.value.trim() }
        val transcript = visibleIncoming.joinToString("\n")
        if (transcript.isBlank()) return

        val fingerprint = normalize(
            packageName + "|" + conversationTitle + "|" + visibleIncoming.joinToString("|").takeLast(2400)
        )
        if (!markIfNew(
                recentlyCaptured,
                packageName + "|" + fingerprint,
                SystemClock.elapsedRealtime(),
                90_000L
            )
        ) return

        runCatching {
            scanner.execute {
                if (!AppChatMonitor.isEnabled(this, packageName)) return@execute

                // URL monitoring is deliberately limited to recognized conversation bubbles.
                // URL alerts remain scoped to the conversation. Message alerts use the
                // shared per-message key so NotificationListener + Accessibility do not
                // suppress later messages in the same thread.
                val screenAlertKey = "accessibility-chat|$packageName|${normalize(conversationTitle)}"
                val messageAlertKey = Notifier.chatMessageDedupeKey(
                    packageName,
                    conversationTitle,
                    visibleIncoming.last()
                )
                scanVisibleLinks(packageName, visibleIncoming, screenAlertKey)

                // Cloud AI remains a separate opt-in; only the same incoming conversation
                // messages that passed the chat-surface check are placed in its local queue.
                if (ConversationAiMonitor.isEnabled(this) && Store.str(this, "token").isNotBlank()) {
                    val aiMessages = transcriptMessages.map { node ->
                        AccessibilityConversationMessage(
                            text = node.value.trim(),
                            senderRole = node.senderRole,
                            senderConfidence = node.senderConfidence
                        )
                    }
                    MonitorStore.captureAccessibilitySnapshot(
                        this,
                        packageName,
                        conversationTitle,
                        aiMessages
                    )
                }

                val risk = ScamDetector.analyzeConversation(transcript)
                if (risk.level < 1) return@execute

                val eventId = AppChatMonitor.newEventId()
                val appName = SocialListener.apps[packageName] ?: "ứng dụng nhắn tin"
                val warning = ScamWarningCopy.fromReasons(risk.reasons)
                val titleText = warning.title
                // Sender name is optional and is used only for the spoken announcement;
                // message-side classification above does not depend on a visible sender label.
                val senderName = findLikelySenderName(snapshot)
                val detail = ("Trên " + appName + ": " + warning.message).take(700)
                val shown = Notifier.show(
                    this,
                    titleText,
                    detail,
                    feedbackEventId = eventId,
                    feedbackCategory = risk.reasons.take(3).joinToString("|"),
                    feedbackConfidence = if (risk.level >= 2) "HIGH" else "MEDIUM",
                    chatAlert = true,
                    chatSenderName = senderName,
                    chatRiskLevel = risk.level,
                    chatAnnouncement = warning.message,
                    learningText = transcript,
                    dedupeKey = messageAlertKey,
                    alertLevel = risk.level
                )
                if (shown) {
                    Store.log(this, if (risk.level >= 2) 2 else 1, titleText, detail)
                    Store.putStr(this, "last_chat_review_event", eventId)
                    Alerter.fire(this, risk.level)
                }
            }
        }.onFailure { error ->
            Log.e(TAG, "Could not queue visible chat analysis for package=$packageName", error)
        }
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
