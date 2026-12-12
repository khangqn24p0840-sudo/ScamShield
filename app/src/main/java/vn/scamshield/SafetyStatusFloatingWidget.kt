package vn.scamshield

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/** Bật/tắt mascot nổi; cửa sổ được vẽ bởi AccessibilityService để không cần quyền SYSTEM_ALERT_WINDOW riêng. */
object FloatingSafetyWidget {
    private const val ENABLED_KEY = "floating_safety_widget_enabled"

    fun isEnabled(c: Context): Boolean = Store.flag(c, ENABLED_KEY)

    fun setEnabled(c: Context, enabled: Boolean) {
        Store.putFlag(c, ENABLED_KEY, enabled)
        ChatAccessibilityService.refreshFloatingStatusWidget(c)
    }

    /** Chỉ tắt robot khi giao diện overlay lỗi; không tắt chức năng đọc tin nhắn. */
    internal fun disableAfterFailure(c: Context) {
        Store.putFlag(c, ENABLED_KEY, false)
    }
}

data class FloatingSafetySnapshot(
    val kind: Int,
    val score: Int,
    val title: String,
    val detail: String,
    val source: String,
    val updatedAt: Long
)

data class FloatingChatVisit(
    val packageName: String,
    val appName: String,
    val contactLabel: String?,
    val enteredAt: Long,
    val dismissed: Boolean
)

/** Chỉ phản ánh nội dung mới nhất mà ScamShield đã phân tích, không đại diện cho mọi nội dung trên điện thoại. */
object FloatingSafetyStatus {
    private const val PREFS = "scamshield_floating_safety_status"
    private const val KEY_KIND = "kind"
    private const val KEY_SCORE = "score"
    private const val KEY_TITLE = "title"
    private const val KEY_DETAIL = "detail"
    private const val KEY_SOURCE = "source"
    private const val KEY_UPDATED = "updated"
    private const val KEY_CHAT_PACKAGE = "chat_package"
    private const val KEY_CHAT_APP = "chat_app"
    private const val KEY_CHAT_TITLE = "chat_title"
    private const val KEY_CHAT_ENTERED = "chat_entered"
    private const val KEY_CHAT_DISMISSED = "chat_dismissed"

    fun showChatTrustPrompt(
        c: Context,
        packageName: String,
        appName: String,
        contactLabel: String? = null
    ) {
        val p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val safeTitle = contactLabel?.trim()?.take(70)?.takeIf { it.isNotBlank() }
        val oldPackage = p.getString(KEY_CHAT_PACKAGE, null)
        val oldTitle = p.getString(KEY_CHAT_TITLE, null)
        if (oldPackage == packageName && oldTitle == safeTitle) return
        p.edit()
            .putString(KEY_CHAT_PACKAGE, packageName.take(120))
            .putString(KEY_CHAT_APP, appName.take(48))
            .putString(KEY_CHAT_TITLE, safeTitle)
            .putLong(KEY_CHAT_ENTERED, System.currentTimeMillis())
            .putBoolean(KEY_CHAT_DISMISSED, false)
            .apply()
    }

    fun clearChatTrustPrompt(c: Context) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(KEY_CHAT_PACKAGE)
            .remove(KEY_CHAT_APP)
            .remove(KEY_CHAT_TITLE)
            .remove(KEY_CHAT_ENTERED)
            .remove(KEY_CHAT_DISMISSED)
            .apply()
    }

    fun dismissChatTrustPrompt(c: Context) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_CHAT_DISMISSED, true)
            .apply()
    }

    fun readChatVisit(c: Context): FloatingChatVisit? {
        val p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val pkg = p.getString(KEY_CHAT_PACKAGE, null)?.takeIf { it.isNotBlank() } ?: return null
        return FloatingChatVisit(
            packageName = pkg,
            appName = p.getString(KEY_CHAT_APP, null) ?: "ứng dụng nhắn tin",
            contactLabel = p.getString(KEY_CHAT_TITLE, null)?.takeIf { it.isNotBlank() },
            enteredAt = p.getLong(KEY_CHAT_ENTERED, 0L),
            dismissed = p.getBoolean(KEY_CHAT_DISMISSED, false)
        )
    }

    fun updateAi(c: Context, score: Int, detail: String, source: String) {
        val bounded = score.coerceIn(0, 100)
        val kind = when {
            bounded >= 70 -> 3
            bounded >= 35 -> 2
            else -> 1
        }
        val title = when (kind) {
            3 -> "NGUY CƠ CAO"
            2 -> "CÓ DẤU HIỆU ĐÁNG NGỜ"
            else -> "CHƯA THẤY DẤU HIỆU RỦI RO"
        }
        save(c, kind, bounded, title, detail, source)
    }

    fun updateLocal(c: Context, score: Int, detail: String, source: String) {
        val bounded = score.coerceIn(0, 100)
        val kind = when {
            bounded >= 60 -> 3
            bounded >= 30 -> 2
            else -> 1
        }
        val title = when (kind) {
            3 -> "NGUY CƠ CAO"
            2 -> "CẦN CẨN TRỌNG"
            else -> "CHƯA THẤY DẤU HIỆU RỦI RO"
        }
        save(c, kind, bounded, title, detail, source)
    }

    fun updateCall(c: Context, score: Int, liveLevel: Int, detail: String, source: String) {
        val bounded = score.coerceIn(0, 100)
        val kind = when {
            liveLevel >= 2 -> 3
            liveLevel >= 1 -> 2
            else -> 1
        }
        val title = when (kind) {
            3 -> "CUỘC GỌI NGUY CƠ CAO"
            2 -> "CUỘC GỌI CẦN CHÚ Ý"
            else -> "CHƯA THẤY DẤU HIỆU RỦI RO"
        }
        save(c, kind, bounded, title, detail, source)
    }

    fun updateAlert(c: Context, level: Int, detail: String, source: String) {
        val kind = if (level >= 2) 3 else 2
        val title = if (kind == 3) "CẢNH BÁO NGUY CƠ CAO" else "CẦN CHÚ Ý"
        save(c, kind, -1, title, detail, source)
    }

    /** Trạng thái đang chờ/không đủ dữ liệu; chỉ hiển thị thông tin, không phải cảnh báo. */
    fun updatePending(c: Context, detail: String, source: String) {
        save(c, 0, -1, "ĐANG KIỂM TRA", detail, source)
    }

    /** Kết quả chưa phát hiện dấu hiệu; không đồng nghĩa URL chắc chắn an toàn. */
    fun updateNotice(c: Context, title: String, detail: String, source: String) {
        save(c, 1, -1, title, detail, source)
    }

    fun read(c: Context): FloatingSafetySnapshot {
        val prefs = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val kind = prefs.getInt(KEY_KIND, 0).coerceIn(0, 3)
        return FloatingSafetySnapshot(
            kind = kind,
            score = prefs.getInt(KEY_SCORE, -1),
            title = prefs.getString(KEY_TITLE, null) ?: "CHƯA CÓ KẾT QUẢ",
            detail = prefs.getString(KEY_DETAIL, null)
                ?: "Robot sẽ cập nhật sau khi ScamShield phân tích nội dung.",
            source = prefs.getString(KEY_SOURCE, null) ?: "",
            updatedAt = prefs.getLong(KEY_UPDATED, 0L)
        )
    }

    private fun save(c: Context, kind: Int, score: Int, title: String, detail: String, source: String) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt(KEY_KIND, kind)
            .putInt(KEY_SCORE, score)
            .putString(KEY_TITLE, title.take(64))
            .putString(KEY_DETAIL, detail.take(260))
            .putString(KEY_SOURCE, source.take(48))
            .putLong(KEY_UPDATED, System.currentTimeMillis())
            .apply()
    }
}

private class FloatingWidgetLifecycleOwner : LifecycleOwner {
    private val registry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle get() = registry

    fun start() {
        registry.currentState = Lifecycle.State.RESUMED
    }

    fun dispose() {
        registry.currentState = Lifecycle.State.DESTROYED
    }
}

/** Bong bóng mascot có thể kéo thả; mở rộng ra một menu trạng thái an toàn thu gọn được. */
class SafetyStatusFloatingWidget(private val service: AccessibilityService) {
    private val lifecycleOwner = FloatingWidgetLifecycleOwner()
    private val robotMoodState = mutableStateOf(RobotMood.IDLE)
    private val windowManager = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val handler = Handler(Looper.getMainLooper())
    private var root: FrameLayout? = null
    private var expanded = false
    private var robotView: View? = null
    private var titleView: TextView? = null
    private var detailView: TextView? = null
    private var scoreView: TextView? = null
    private var metaView: TextView? = null
    private var progressView: ProgressBar? = null
    private var chatPromptStatusView: TextView? = null
    private var callActionView: TextView? = null
    private var renderedVisitKey = ""
    private var currentMood = ""

    private val positionPrefs = service.getSharedPreferences(
        "scamshield_floating_widget_position",
        Context.MODE_PRIVATE
    )
    private val positionXKey = "floating_widget_x"
    private val positionYKey = "floating_widget_y"
    private val logTag = "ScamShieldFloatingWidget"

    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.END
        // x is measured inward from the right edge because gravity is END.
        x = positionPrefs.getInt(positionXKey, dp(10)).coerceAtLeast(0)
        y = positionPrefs.getInt(positionYKey, dp(150)).coerceAtLeast(dp(24))
    }

    private val refreshTask = object : Runnable {
        override fun run() {
            if (root == null) return
            try {
                refreshStatus()
                if (root != null) handler.postDelayed(this, 2200L)
            } catch (error: Exception) {
                failOverlay("cập nhật trạng thái định kỳ", error)
            }
        }
    }

    fun show(): Boolean {
        if (root != null) {
            return try {
                refreshStatus()
                true
            } catch (error: Exception) {
                failOverlay("refresh khi hiển thị", error)
                false
            }
        }
        return try {
            lifecycleOwner.start()
            val container = FrameLayout(service)
            container.setViewTreeLifecycleOwner(lifecycleOwner)
            root = container
            // Bao cả bước dựng Compose/UI, không chỉ addView, để lỗi robot không làm chết
            // AccessibilityService đang đảm nhiệm việc đọc tin nhắn.
            render()
            clampPositionToScreen()
            Log.i(logTag, "Đang hiển thị robot nổi bằng Accessibility overlay")
            windowManager.addView(container, params)
            handler.removeCallbacks(refreshTask)
            handler.post(refreshTask)
            Log.i(logTag, "Đã thêm robot nổi vào cửa sổ hệ thống")
            true
        } catch (error: Exception) {
            failOverlay("khởi tạo overlay", error)
            false
        }
    }

    private fun failOverlay(operation: String, error: Exception) {
        Log.e(
            logTag,
            "Robot nổi gặp lỗi ở bước $operation: ${error.javaClass.simpleName}: ${error.message}",
            error
        )
        hide()
        FloatingSafetyWidget.disableAfterFailure(service)
        // Đồng bộ lại tham chiếu trong AccessibilityService, tránh giữ LifecycleOwner
        // đã DESTROYED rồi cố dùng lại khi người dùng bật robot lần nữa.
        ChatAccessibilityService.refreshFloatingStatusWidget(service)
    }

    fun hide() {
        handler.removeCallbacks(refreshTask)
        root?.let { view ->
            try { windowManager.removeView(view) } catch (_: Exception) { }
        }
        root = null
        lifecycleOwner.dispose()
        robotView = null
        titleView = null
        detailView = null
        scoreView = null
        metaView = null
        progressView = null
        chatPromptStatusView = null
        callActionView = null
        renderedVisitKey = ""
    }

    fun showTrustPrompt(): Boolean {
        return try {
            if (root == null && !show()) return false
            expanded = true
            render()
            updateWindowSize()
            true
        } catch (error: Exception) {
            failOverlay("hiển thị lời nhắc cuộc trò chuyện", error)
            false
        }
    }

    private fun render() {
        val host = root ?: return
        host.removeAllViews()
        robotView = null
        titleView = null
        detailView = null
        scoreView = null
        metaView = null
        progressView = null
        chatPromptStatusView = null
        callActionView = null

        if (!expanded) {
            val bubble = FrameLayout(service).apply {
                background = roundedGradient(
                    intArrayOf(0xFF438EF2.toInt(), 0xFF175BC5.toInt()),
                    100f, 0xFFFFFFFF.toInt(), dp(2)
                )
                elevation = dp(9).toFloat()
            }
            val mascot = createRobotView()
            robotView = mascot
            bubble.addView(mascot, FrameLayout.LayoutParams(dp(76), dp(76), Gravity.CENTER))
            // Hold and drag the robot itself to move it; a short tap opens the status panel.
            attachDrag(mascot)
            host.addView(bubble, FrameLayout.LayoutParams(dp(82), dp(82)))
        } else {
            val panel = LinearLayout(service).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(13), dp(11), dp(13), dp(12))
                background = roundedGradient(
                    intArrayOf(0xFFF9FCFF.toInt(), 0xFFEAF3FF.toInt()),
                    22f, 0xFFD0E0F7.toInt(), dp(1)
                )
                elevation = dp(12).toFloat()
            }

            val header = LinearLayout(service).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val mascot = createRobotView()
            robotView = mascot
            header.addView(mascot, LinearLayout.LayoutParams(dp(64), dp(66)))
            attachDrag(mascot)

            val brand = LinearLayout(service).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(5), 0, dp(4), 0)
            }
            brand.addView(label("ScamShield VN", 15f, 0xFF18365F.toInt(), true))
            brand.addView(label("TRỢ LÝ AN TOÀN", 10f, 0xFF6881A6.toInt(), true))
            brand.addView(label("Giữ robot để kéo đến vị trí khác", 9f, 0xFF7186A7.toInt(), false))
            header.addView(brand, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            val collapse = label("×", 25f, 0xFF647A9B.toInt(), true).apply {
                gravity = Gravity.CENTER
                setOnClickListener { expanded = false; render(); updateWindowSize() }
            }
            header.addView(collapse, LinearLayout.LayoutParams(dp(30), dp(40)))
            panel.addView(header)

            val divider = View(service).apply { setBackgroundColor(0xFFD8E5F7.toInt()) }
            panel.addView(divider, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(1)
            ).apply { topMargin = dp(6); bottomMargin = dp(9) })

            titleView = label("", 12f, 0xFF2367BD.toInt(), true)
            panel.addView(titleView)
            scoreView = label("", 11f, 0xFF536B8E.toInt(), true).apply {
                setPadding(0, dp(5), 0, dp(3))
            }
            panel.addView(scoreView)
            progressView = ProgressBar(service, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                progress = 0
                progressTintList = android.content.res.ColorStateList.valueOf(0xFF3985E8.toInt())
                progressBackgroundTintList = android.content.res.ColorStateList.valueOf(0xFFD9E5F5.toInt())
            }
            panel.addView(progressView, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(6)
            ))
            detailView = label("", 12f, 0xFF344E73.toInt(), false).apply {
                setPadding(0, dp(9), 0, dp(5))
                maxLines = 4
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            panel.addView(detailView)
            metaView = label("", 10f, 0xFF7186A7.toInt(), false)
            panel.addView(metaView)

            val chatVisit = FloatingSafetyStatus.readChatVisit(service)
                ?.takeUnless { it.dismissed }
            renderedVisitKey = chatVisit?.let { "${it.packageName}|${it.enteredAt}" } ?: ""
            if (chatVisit != null) {
                val promptCard = LinearLayout(service).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(10), dp(9), dp(10), dp(9))
                    background = roundedGradient(
                        intArrayOf(0xFFE7F1FF.toInt(), 0xFFDDEBFF.toInt()),
                        15f, 0xFFBDD2F2.toInt(), dp(1)
                    )
                }
                promptCard.addView(label(
                    "Bạn có tin tưởng người này không?",
                    13f, 0xFF18365F.toInt(), true
                ))
                val visitTarget = chatVisit.contactLabel?.let { "Cuộc trò chuyện: $it" }
                    ?: "Bạn đang ở ${chatVisit.appName}"
                promptCard.addView(label(
                    "$visitTarget. Nếu chưa chắc, có thể bật theo dõi cho một cuộc gọi ngay tại đây.",
                    11f, 0xFF4F6687.toInt(), false
                ).apply {
                    setPadding(0, dp(4), 0, dp(7))
                    maxLines = 3
                })
                chatPromptStatusView = label(
                    "Micro chỉ hoạt động khi cuộc gọi kết nối; ScamShield sẽ tự dừng sau cuộc gọi.",
                    10f, 0xFF5B7190.toInt(), false
                ).apply {
                    setPadding(0, 0, 0, dp(7))
                    maxLines = 2
                }
                promptCard.addView(chatPromptStatusView)
                val promptActions = LinearLayout(service).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                callActionView = actionLabel(
                    if (ListenService.isOverlayCallArmed(service) || ListenService.isAutoCallModeEnabled(service))
                        "Dừng nghe" else "Nghe cuộc gọi",
                    0xFF236BD1.toInt(), 0xFFFFFFFF.toInt()
                ).apply {
                    setOnClickListener {
                        if (ListenService.isOverlayCallArmed(service) || ListenService.isAutoCallModeEnabled(service)) {
                            ListenService.stopAll(service)
                        } else {
                            CallListenQuickStartActivity.launch(service)
                        }
                        refreshStatus()
                    }
                }
                promptActions.addView(callActionView, LinearLayout.LayoutParams(0, dp(38), 1f))
                val trust = actionLabel(
                    "Tôi tin tưởng", 0xFFFFFFFF.toInt(), 0xFF315C91.toInt()
                ).apply {
                    background = roundedGradient(intArrayOf(0xFFFFFFFF.toInt(), 0xFFFFFFFF.toInt()), 12f, 0xFFB9CBE5.toInt(), dp(1))
                    setOnClickListener {
                        FloatingSafetyStatus.dismissChatTrustPrompt(service)
                        render()
                        updateWindowSize()
                    }
                }
                promptActions.addView(trust, LinearLayout.LayoutParams(dp(104), dp(38)).apply {
                    leftMargin = dp(7)
                })
                promptCard.addView(promptActions)
                panel.addView(promptCard, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(9) })
            }

            val actions = LinearLayout(service).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(10), 0, 0)
            }
            val open = actionLabel("Mở ScamShield", 0xFF236BD1.toInt(), 0xFFFFFFFF.toInt()).apply {
                setOnClickListener {
                    val intent = Intent(service, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    }
                    service.startActivity(intent)
                }
            }
            actions.addView(open, LinearLayout.LayoutParams(0, dp(38), 1f))
            val minimize = actionLabel("Thu gọn", 0xFFE5EEFC.toInt(), 0xFF315C91.toInt()).apply {
                setOnClickListener { expanded = false; render(); updateWindowSize() }
            }
            actions.addView(minimize, LinearLayout.LayoutParams(dp(88), dp(38)).apply {
                leftMargin = dp(7)
            })
            panel.addView(actions)
            host.addView(panel, FrameLayout.LayoutParams(dp(286), FrameLayout.LayoutParams.WRAP_CONTENT))
        }
        host.requestLayout()
        refreshStatus()
    }

    private fun createRobotView(): View {
        return ComposeView(service).apply {
            id = View.generateViewId()
            setViewTreeLifecycleOwner(lifecycleOwner)
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
            setContent {
                RobotMascot(
                    modifier = Modifier,
                    size = 36.dp,
                    mood = robotMoodState.value
                )
            }
            contentDescription = "Robot ScamShield – mở menu mức độ an toàn"
        }
    }

    private fun refreshStatus() {
        val visit = FloatingSafetyStatus.readChatVisit(service)?.takeUnless { it.dismissed }
        val visitKey = visit?.let { "${it.packageName}|${it.enteredAt}" } ?: ""
        if (expanded && visitKey != renderedVisitKey) {
            render()
            updateWindowSize()
        }

        val callArmed = ListenService.isOverlayCallArmed(service) ||
            ListenService.isAutoCallModeEnabled(service)
        callActionView?.text = if (callArmed) "Dừng nghe" else "Nghe cuộc gọi"
        chatPromptStatusView?.text = when {
            callArmed && ListenService.running ->
                "Đang nghe lời thoại qua micro và chuyển sang luồng phân tích cuộc gọi."
            callArmed ->
                "Đang chờ một cuộc gọi. Micro chưa bật; sau cuộc gọi này ScamShield sẽ tự dừng."
            else ->
                "Micro chỉ hoạt động khi cuộc gọi kết nối; ScamShield sẽ tự dừng sau cuộc gọi."
        }

        val snapshot = FloatingSafetyStatus.read(service)
        val (color, mood) = when (snapshot.kind) {
            3 -> 0xFFD93645.toInt() to "Warning"
            2 -> 0xFFE39A28.toInt() to "Warning"
            1 -> 0xFF21865B.toInt() to "Idle"
            else -> 0xFF317BD5.toInt() to "Idle"
        }
        if (mood != currentMood) {
            robotMoodState.value = if (mood == "Warning") RobotMood.WARNING else RobotMood.IDLE
            currentMood = mood
        }

        titleView?.apply {
            text = snapshot.title
            setTextColor(color)
        }
        scoreView?.apply {
            text = if (snapshot.score in 0..100) "Điểm rủi ro: ${snapshot.score}/100"
                else "Đánh giá theo cảnh báo gần nhất"
        }
        progressView?.apply {
            visibility = if (snapshot.score in 0..100) View.VISIBLE else View.GONE
            if (snapshot.score in 0..100) {
                progress = snapshot.score
                progressTintList = android.content.res.ColorStateList.valueOf(color)
            }
        }
        detailView?.text = snapshot.detail
        metaView?.text = if (snapshot.updatedAt > 0L) {
            val time = SimpleDateFormat("HH:mm:ss dd/MM/yyyy", Locale.getDefault())
                .format(Date(snapshot.updatedAt))
            "Nguồn: ${snapshot.source.ifBlank { "ScamShield" }}  •  Cập nhật: $time"
        } else {
            "Chưa có lượt phân tích nào được ghi nhận."
        }
    }

    private fun clampPositionToScreen() {
        val metrics = service.resources.displayMetrics
        val fallbackWidth = dp(if (expanded) 286 else 82)
        val fallbackHeight = dp(if (expanded) 430 else 82)
        val widgetWidth = root?.measuredWidth?.takeIf { it > 0 } ?: fallbackWidth
        val widgetHeight = root?.measuredHeight?.takeIf { it > 0 } ?: fallbackHeight

        // With TOP|END gravity, x is the inset from the right edge.
        val maxX = (metrics.widthPixels - widgetWidth).coerceAtLeast(0)
        val minY = dp(24)
        val maxY = (metrics.heightPixels - widgetHeight - dp(24)).coerceAtLeast(minY)
        params.x = params.x.coerceIn(0, maxX)
        params.y = params.y.coerceIn(minY, maxY)
    }

    private fun savePosition() {
        positionPrefs.edit()
            .putInt(positionXKey, params.x)
            .putInt(positionYKey, params.y)
            .apply()
    }

    private fun updateWindowSize() {
        root?.let { view ->
            try {
                clampPositionToScreen()
                windowManager.updateViewLayout(view, params)
            } catch (error: Exception) {
                Log.w(logTag, "Không cập nhật được kích thước/vị trí robot nổi", error)
            }
        }
    }

    private fun attachDrag(view: View) {
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        val touchSlop = dp(7)
        view.isClickable = true
        view.setOnTouchListener { touched, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = params.x
                    startY = params.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (abs(dx) > touchSlop || abs(dy) > touchSlop) moved = true
                    if (moved) {
                        // Positive finger movement to the right decreases END inset.
                        params.x = (startX - dx).toInt()
                        params.y = (startY + dy).toInt()
                        clampPositionToScreen()
                        root?.let { host ->
                            try {
                                windowManager.updateViewLayout(host, params)
                            } catch (error: Exception) {
                                Log.w(logTag, "Kéo robot nổi không cập nhật được cửa sổ", error)
                            }
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) {
                        clampPositionToScreen()
                        savePosition()
                        root?.let { host ->
                            runCatching { windowManager.updateViewLayout(host, params) }
                        }
                    } else {
                        touched.performClick()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    if (moved) savePosition()
                    true
                }
                else -> true
            }
        }
        view.setOnClickListener {
            expanded = !expanded
            render()
            updateWindowSize()
        }
    }

    private fun label(text: String, size: Float, color: Int, bold: Boolean): TextView =
        TextView(service).apply {
            this.text = text
            textSize = size
            setTextColor(color)
            if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
        }

    private fun actionLabel(text: String, backgroundColor: Int, textColor: Int): TextView =
        label(text, 11f, textColor, true).apply {
            gravity = Gravity.CENTER
            background = roundedGradient(intArrayOf(backgroundColor, backgroundColor), 12f)
            isClickable = true
            isFocusable = false
        }

    private fun roundedGradient(
        colors: IntArray,
        radius: Float,
        stroke: Int? = null,
        strokeWidth: Int = 0
    ) = GradientDrawable(
        if (colors.size > 1) GradientDrawable.Orientation.TL_BR else GradientDrawable.Orientation.LEFT_RIGHT,
        colors
    ).apply {
        cornerRadius = dp(radius.toInt()).toFloat()
        if (stroke != null && strokeWidth > 0) setStroke(strokeWidth, stroke)
    }

    private fun dp(value: Int): Int = (value * service.resources.displayMetrics.density).toInt()
    private fun dp(value: Float): Int = (value * service.resources.displayMetrics.density).toInt()
}
