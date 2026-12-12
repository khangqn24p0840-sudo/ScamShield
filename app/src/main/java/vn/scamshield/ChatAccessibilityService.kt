package vn.scamshield

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import org.json.JSONObject
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.text.Normalizer
import java.util.ArrayDeque
import java.util.LinkedHashMap
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Reads visible message text only after explicit in-app consent and Android Accessibility approval.
 * It never takes screenshots, reads editable/password nodes, or accesses hidden app databases.
 * Cloud AI upload is a separate opt-in and is queued only for a chat with a recognizable title.
 */
class ChatAccessibilityService : AccessibilityService() {
    companion object {
        private const val TAG = "ScamShieldChatScan"
        private const val MIN_INCOMING_SENDER_CONFIDENCE = 0.80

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

        fun refreshFloatingStatusWidget(c: Context) {
            activeService?.refreshFloatingStatusWidget()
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
    private val urlScanner = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "ScamShield-UrlCheck").apply { isDaemon = true }
    }
    private val recentlyCaptured = LinkedHashMap<String, Long>()
    private val recentlyScannedLinks = LinkedHashMap<String, Long>()
    private val recentlyAlerted = LinkedHashMap<String, Long>()
    private val recentlyReminded = LinkedHashMap<String, Long>()
    @Volatile private var allowedPackages: Set<String> = emptySet()
    @Volatile private var activeVisitPackage: String? = null
    @Volatile private var activeVisitConversationKey: String? = null
    private var pendingScan: Runnable? = null
    private var floatingStatusWidget: SafetyStatusFloatingWidget? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeService = this
        activeVisitPackage = null
        activeVisitConversationKey = null
        FloatingSafetyStatus.clearChatTrustPrompt(this)
        updatePackageFilter()
        refreshFloatingStatusWidget()
    }

    private fun refreshFloatingStatusWidget() {
        if (FloatingSafetyWidget.isEnabled(this)) {
            val widget = floatingStatusWidget ?: SafetyStatusFloatingWidget(this).also {
                floatingStatusWidget = it
            }
            if (!widget.show()) {
                if (floatingStatusWidget === widget) floatingStatusWidget = null
                FloatingSafetyWidget.disableAfterFailure(this)
            }
        } else {
            floatingStatusWidget?.hide()
            floatingStatusWidget = null
        }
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
        // Listen to window transitions globally so the floating prompt can disappear
        // when the user leaves a supported chat app. Content is still inspected only
        // after the package whitelist and in-app monitoring consent checks below.
        info.packageNames = null
        serviceInfo = info
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val currentEvent = event ?: return
        val pkg = currentEvent.packageName?.toString() ?: return
        // Accessibility overlay and Android system dialogs are not app departures.
        // For every other non-target package we read only package metadata, never its text.
        val defaultImePackage = Settings.Secure.getString(
            contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD
        )?.substringBefore('/')
        if (pkg == packageName ||
            pkg == "com.android.systemui" ||
            pkg.contains("permissioncontroller", ignoreCase = true) ||
            pkg == defaultImePackage ||
            pkg in setOf(
                "com.google.android.inputmethod.latin",
                "com.samsung.android.honeyboard",
                "com.touchtype.swiftkey"
            )
        ) return

        if (!AppChatMonitor.isEnabled(this, pkg)) {
            if (currentEvent.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                activeVisitPackage = null
                activeVisitConversationKey = null
                FloatingSafetyStatus.clearChatTrustPrompt(this)
            }
            return
        }
        if (pkg !in allowedPackages) {
            if (currentEvent.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                activeVisitPackage = null
                activeVisitConversationKey = null
                FloatingSafetyStatus.clearChatTrustPrompt(this)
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

    private fun updateChatTrustPrompt(packageName: String, contactLabel: String?) {
        val normalizedTitle = contactLabel?.let(::normalize).orEmpty()
        val visitKey = packageName + "|" + normalizedTitle
        if (activeVisitConversationKey == visitKey) return
        activeVisitConversationKey = visitKey
        val appName = SocialListener.apps[packageName] ?: "ứng dụng nhắn tin"
        FloatingSafetyStatus.showChatTrustPrompt(this, packageName, appName, contactLabel)
        floatingStatusWidget?.let { widget ->
            if (!widget.showTrustPrompt()) {
                if (floatingStatusWidget === widget) floatingStatusWidget = null
                FloatingSafetyWidget.disableAfterFailure(this)
            }
        }
    }

    private fun scanSelectedConversation(packageName: String) {
        if (!AppChatMonitor.isEnabled(this, packageName)) return
        val root = findAppWindowRoot(packageName)
        if (root == null) {
            updateChatTrustPrompt(packageName, null)
            Log.w(TAG, "No accessibility root for package=$packageName")
            return
        }
        if (root.packageName?.toString() != packageName) {
            Log.w(TAG, "Accessibility root package mismatch for package=$packageName")
            runCatching { root.recycle() }
            return
        }

        val snapshot = collectVisibleText(root)
        updateChatTrustPrompt(packageName, findConversationTitle(snapshot, packageName))
        Log.d(TAG, "Snapshot package=$packageName nodes=${snapshot.nodes.size} composer=${snapshot.hasComposer}")
        analyzeAppVisibleSnapshot(packageName, snapshot)
    }

    /**
     * App-level mode analyzes only currently visible, non-editable text nodes in supported packages.
     * When cloud AI is separately enabled, newly visible text is stored in a per-thread local queue.
     */
    private fun analyzeAppVisibleSnapshot(packageName: String, snapshot: ScreenSnapshot) {
        if (!AppChatMonitor.isEnabled(this, packageName)) return
        val contentBottom = snapshot.composerTop ?: (snapshot.screenHeight * 0.97f).toInt()
        val visibleNodes = snapshot.nodes.asSequence()
            .filter { node ->
                node.value.length in 3..1200 &&
                    node.bounds.top >= (snapshot.screenHeight * 0.08f).toInt() &&
                    node.bounds.bottom <= contentBottom &&
                    !isCommonUiText(node.value) &&
                    !MonitorStore.isScreenUiArtifact(node.value)
            }
            .sortedBy { it.bounds.top }
            .distinctBy { normalize(it.value) }
            .toList()
        if (visibleNodes.isEmpty()) return

        // Sender direction is only a layout estimate. Accept OTHER only when the
        // bubble alignment is strong; SELF and UNKNOWN are never uploaded or scored.
        val incomingNodes = visibleNodes.filter {
            it.senderRole == "OTHER" &&
                it.senderConfidence >= MIN_INCOMING_SENDER_CONFIDENCE
        }
        if (incomingNodes.isEmpty()) {
            Log.d(TAG, "Skip chat analysis: no confidently incoming bubbles; visible=" + visibleNodes.size)
            return
        }
        val visibleIncoming = incomingNodes.map { it.value.trim() }
        val fingerprint = normalize(visibleIncoming.joinToString("|").takeLast(2400))
        if (!markIfNew(recentlyCaptured, packageName + "|incoming|" + fingerprint,
                SystemClock.elapsedRealtime(), 90_000L)) return
        val transcriptMessages = incomingNodes.takeLast(8)
        val transcript = transcriptMessages.joinToString("\n") { it.value.trim() }
        runCatching {
            scanner.execute {
                if (!AppChatMonitor.isEnabled(this, packageName)) return@execute

                // Chỉ quét URL trong bong bóng được xác định chắc là tin đến.
                // Mọi cảnh báo URL đều phải chờ kết quả cuối từ VirusTotal.
                scanVisibleLinks(packageName, visibleIncoming)

                // AI cloud is separately opt-in from Android Accessibility permission.
                // Only send when the user enabled automatic AI analysis and is signed in.
                if (ConversationAiMonitor.isEnabled(this) && Store.str(this, "token").isNotBlank()) {
                    val conversationTitle = findConversationTitle(snapshot, packageName)
                    if (!conversationTitle.isNullOrBlank()) {
                        val aiMessages = transcriptMessages
                            .filterNot { normalize(it.value) == normalize(conversationTitle) }
                            .map { node ->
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
                    } else {
                        Log.d(TAG, "Skip Accessibility AI: no stable chat title detected for package=$packageName")
                    }
                }

                if (!AiOnlyExperiment.isEnabled(this)) {
                    // Normal mode: on-device rules + TFLite give immediate warnings.
                    // Danh tiếng URL do VirusTotal xử lý riêng; bỏ URL khỏi chấm điểm chat
                    // để một đường link đơn thuần không tự tạo cảnh báo cục bộ.
                    val chatRiskText = Regex("""(?i)\b(?:https?://|www\.)\S+""")
                        .replace(transcript, " ")
                        .trim()
                    if (chatRiskText.isBlank()) {
                        Log.d(TAG, "Skip local chat score: incoming content contains only URL(s)")
                        return@execute
                    }
                    val risk = ScamDetector.analyzeConversation(chatRiskText)
                    FloatingSafetyStatus.updateLocal(
                        this,
                        risk.score,
                        risk.reasons.joinToString(" · ").ifBlank {
                            "Chưa thấy dấu hiệu rủi ro nổi bật trong đoạn chat vừa quét."
                        },
                        "Phân tích chat tại máy"
                    )
                    if (risk.level < 1) return@execute
                    val eventId = AppChatMonitor.newEventId()
                    val appName = SocialListener.apps[packageName] ?: "ứng dụng nhắn tin"
                    val warning = ScamWarningCopy.fromReasons(risk.reasons)
                    val titleText = warning.title
                    val senderName = findLikelySenderName(snapshot)
                    val detail = ("Trên " + appName + ": " + warning.message).take(700)
                    Store.log(this, if (risk.level >= 2) 2 else 1, titleText, detail)
                    Store.putStr(this, "last_chat_review_event", eventId)
                    Notifier.show(
                        this,
                        titleText,
                        detail,
                        feedbackEventId = eventId,
                        feedbackCategory = risk.reasons.take(3).joinToString("|"),
                        feedbackConfidence = if (risk.level >= 2) "HIGH" else "MEDIUM",
                        chatAlert = true,
                        chatSenderName = senderName,
                        chatRiskLevel = risk.level,
                        chatAnnouncement = warning.message
                    )
                    Alerter.fire(this, risk.level)
                    FloatingSafetyStatus.updateLocal(
                        this,
                        risk.score,
                        risk.reasons.joinToString(" · "),
                        "Phân tích chat tại máy"
                    )
                } else {
                    Log.i(TAG, "AI-only experiment: local rule/TFLite chat warning path skipped")
                }
            }
        }
    }


    /**
     * Phát hiện URL trong chat và đưa việc kiểm tra VirusTotal sang hàng đợi riêng.
     * Không chạy heuristic/Logistic cục bộ để phát cảnh báo URL tự động.
     */
    private fun scanVisibleLinks(packageName: String, visibleLines: List<String>) {
        val urlPattern = Regex("""(?i)\b(?:https?://|www\.)[^\s<>{}\[\]"']+""")
        val urls = visibleLines.flatMap { line -> urlPattern.findAll(line).map { it.value }.toList() }
            .map { it.trim().trimEnd('.', ',', ';', ':', '!', '?', ')', ']', '}') }
            .filter { it.length in 8..2048 }
            .distinctBy { it.lowercase(Locale.ROOT) }

        for (rawUrl in urls) {
            val url = if (rawUrl.startsWith("www.", ignoreCase = true)) "https://$rawUrl" else rawUrl
            val host = url.substringAfter("://", url)
                .substringBefore('/').substringBefore('?').substringBefore('#').take(100)

            if (SensitiveDataRedactor.hasSensitiveUrlParameters(url)) {
                FloatingSafetyStatus.updatePending(
                    this,
                    "Không gửi liên kết $host tới VirusTotal vì URL chứa tham số có thể là mã đăng nhập hoặc dữ liệu cá nhân.",
                    "VirusTotal · bỏ qua để bảo vệ riêng tư"
                )
                Log.i(TAG, "Visible URL skipped because query may contain personal data: host=$host")
                continue
            }

            if (!UrlThreatMonitor.isEnabled(this) || Store.str(this, "token").isBlank()) {
                FloatingSafetyStatus.updatePending(
                    this,
                    "Phát hiện liên kết $host nhưng chưa có kết quả VirusTotal. Hãy bật quyền kiểm tra liên kết và đăng nhập nếu muốn đối chiếu.",
                    "VirusTotal"
                )
                Log.d(TAG, "Visible URL not submitted: VirusTotal opt-in disabled or user signed out; host=$host")
                continue
            }

            val cacheKey = packageName + "|" + url.lowercase(Locale.ROOT)
            if (!markIfNew(
                    recentlyScannedLinks,
                    cacheKey,
                    SystemClock.elapsedRealtime(),
                    15 * 60 * 1000L
                )
            ) continue

            FloatingSafetyStatus.updatePending(
                this,
                "Đang gửi liên kết $host tới VirusTotal để kiểm tra. Chưa có kết luận về độ an toàn.",
                "VirusTotal"
            )

            // This queue is separate from Accessibility transcript collection and AI upload.
            urlScanner.execute {
                checkVisibleUrlWithVirusTotal(packageName, url, host, retriesRemaining = 3)
            }
        }
    }

    /**
     * Calls the server-side VirusTotal endpoint. Pending results are polled up to three
     * more times at 10-second intervals; non-final/error results never create an alert.
     */
    private fun checkVisibleUrlWithVirusTotal(
        packageName: String,
        url: String,
        host: String,
        retriesRemaining: Int
    ) {
        if (SensitiveDataRedactor.hasSensitiveUrlParameters(url)) {
            FloatingSafetyStatus.updatePending(
                this,
                "Không gửi liên kết $host tới VirusTotal vì URL chứa tham số có thể là mã đăng nhập hoặc dữ liệu cá nhân.",
                "VirusTotal · bỏ qua để bảo vệ riêng tư"
            )
            return
        }
        if (!UrlThreatMonitor.isEnabled(this) || Store.str(this, "token").isBlank()) {
            FloatingSafetyStatus.updatePending(
                this,
                "Chưa hoàn tất kiểm tra liên kết $host vì VirusTotal chưa được bật hoặc phiên đăng nhập đã hết.",
                "VirusTotal"
            )
            return
        }

        val appName = SocialListener.apps[packageName] ?: "ứng dụng đang mở"
        val scanResult = try {
            Api.callBlocking(
                this,
                "POST",
                "/api/scan/url",
                JSONObject().put("url", url)
            )
        } catch (error: Exception) {
            FloatingSafetyStatus.updatePending(
                this,
                "Chưa kiểm tra được liên kết $host do lỗi kết nối. Không thể kết luận an toàn hay độc hại.",
                "VirusTotal"
            )
            Log.w(TAG, "VirusTotal URL scan request failed: host=$host", error)
            return
        }

        val (code, response) = scanResult
        if (code !in 200..299 || response == null) {
            FloatingSafetyStatus.updatePending(
                this,
                "VirusTotal chưa trả kết quả cho liên kết $host (HTTP $code). Chưa thể kết luận an toàn hay độc hại.",
                "VirusTotal"
            )
            Log.w(TAG, "VirusTotal URL scan unavailable: http=$code host=$host")
            return
        }

        // Deployed server versions may expose the scan state as "status" or "verdict".
        val verdict = response.optString(
            "verdict",
            response.optString("status", "unknown")
        ).lowercase(Locale.ROOT)
        val status = response.optString("status", "").lowercase(Locale.ROOT)
        val malicious = response.optInt("malicious", 0).coerceAtLeast(0)
        val suspicious = response.optInt("suspicious", 0).coerceAtLeast(0)
        val stillPending = verdict in setOf("pending", "queued", "in_progress", "analysing", "analyzing") ||
            status in setOf("pending", "queued", "in_progress", "analysing", "analyzing")

        when {
            stillPending && retriesRemaining > 0 -> {
                FloatingSafetyStatus.updatePending(
                    this,
                    "VirusTotal đang phân tích liên kết $host. ScamShield sẽ kiểm tra lại sau 10 giây; hiện chưa phát cảnh báo.",
                    "VirusTotal"
                )
                urlScanner.schedule(
                    {
                        checkVisibleUrlWithVirusTotal(
                            packageName, url, host, retriesRemaining = retriesRemaining - 1
                        )
                    },
                    10,
                    TimeUnit.SECONDS
                )
                Log.i(TAG, "VirusTotal scan pending; scheduled recheck: host=$host remaining=$retriesRemaining")
            }
            stillPending -> {
                FloatingSafetyStatus.updatePending(
                    this,
                    "VirusTotal vẫn chưa hoàn tất kiểm tra liên kết $host. ScamShield không phát cảnh báo khi chưa có kết quả cuối.",
                    "VirusTotal"
                )
                Log.i(TAG, "VirusTotal scan remains pending after rechecks: host=$host")
            }
            verdict == "malicious" || malicious > 0 -> {
                val title = "Cảnh báo: VirusTotal phát hiện liên kết độc hại"
                val detail = "$appName đang hiển thị liên kết $host. VirusTotal ghi nhận $malicious nguồn phát hiện độc hại và $suspicious nguồn nghi ngờ. Không mở liên kết.".take(700)
                Store.log(this, 2, title, detail)
                FloatingSafetyStatus.updateAlert(this, 2, detail, "VirusTotal")
                Notifier.show(this, title, detail)
                Alerter.fire(this, 2)
                Log.i(TAG, "VirusTotal marked URL malicious: host=$host malicious=$malicious suspicious=$suspicious")
            }
            verdict == "suspicious" || suspicious > 0 -> {
                val title = "VirusTotal đánh dấu liên kết cần kiểm tra"
                val detail = "$appName đang hiển thị liên kết $host. VirusTotal ghi nhận $suspicious nguồn nghi ngờ. Hãy xác minh qua kênh chính thức.".take(700)
                Store.log(this, 1, title, detail)
                FloatingSafetyStatus.updateAlert(this, 1, detail, "VirusTotal")
                Notifier.show(this, title, detail)
                Alerter.fire(this, 1)
                Log.i(TAG, "VirusTotal marked URL suspicious: host=$host suspicious=$suspicious")
            }
            verdict in setOf("no_detection", "clean", "undetected", "harmless") -> {
                FloatingSafetyStatus.updateNotice(
                    this,
                    "CHƯA PHÁT HIỆN MÃ ĐỘC",
                    "VirusTotal hiện chưa ghi nhận phát hiện trên liên kết $host. Điều này không chứng minh liên kết chắc chắn an toàn.",
                    "VirusTotal"
                )
                Log.i(TAG, "VirusTotal reported no detections: host=$host")
            }
            else -> {
                val message = response.optString("message")
                    .ifBlank { "VirusTotal chưa cung cấp kết quả cuối cùng cho liên kết $host." }
                FloatingSafetyStatus.updatePending(
                    this,
                    "$message Chưa thể kết luận an toàn hay độc hại.",
                    "VirusTotal"
                )
                Log.i(TAG, "VirusTotal returned non-final verdict=$verdict host=$host")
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

        // Text-only bounds are weaker evidence than a bubble container. Keep only
        // clearly left/right aligned text; the caller rejects low-confidence roles.
        val centerRatio = textBounds.centerX().toFloat() / safeWidth
        return when {
            centerRatio >= 0.72f -> "SELF" to 0.80
            centerRatio <= 0.28f -> "OTHER" to 0.80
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
        floatingStatusWidget?.hide()
        floatingStatusWidget = null
        if (activeService === this) activeService = null
        scanner.shutdownNow()
        urlScanner.shutdownNow()
        super.onDestroy()
    }
}
