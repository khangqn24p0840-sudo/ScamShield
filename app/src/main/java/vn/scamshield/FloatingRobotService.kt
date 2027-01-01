package vn.scamshield

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image as MediaImage
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.MotionEvent
import android.view.WindowManager
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.platform.LocalViewConfiguration
import android.widget.Toast
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Sms
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import vn.scamshield.face.FaceBus
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Cửa sổ robot nổi độc lập với ChatAccessibilityService.
 *
 * MediaProjection chỉ được cấp sau hộp thoại hệ thống. Khi menu đang rảnh,
 * ImageReader không đăng ký listener nên không có OCR/phân tích/đẩy dữ liệu.
 * Mỗi lần bấm một trong ba nút, cửa sổ ẩn tạm thời, lấy đúng một frame rồi hiện lại.
 */
class FloatingRobotService : Service(), LifecycleOwner, SavedStateRegistryOwner, ViewModelStoreOwner {
    // ComposeView đặt trong WindowManager (không nằm trong Activity) BẮT BUỘC có lifecycle owner,
    // nếu không Compose ném "ViewTreeLifecycleOwner not found" ngay khi view gắn vào cửa sổ
    // và robot không bao giờ hiện lên.
    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateController = SavedStateRegistryController.create(this)
    private val owningViewModelStore = ViewModelStore()
    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry get() = savedStateController.savedStateRegistry
    override val viewModelStore: ViewModelStore get() = owningViewModelStore

    override fun onCreate() {
        super.onCreate()
        savedStateController.performAttach()
        savedStateController.performRestore(null)
        lifecycleRegistry.currentState = Lifecycle.State.CREATED
    }

    private fun attachOwners(view: View) {
        view.setViewTreeLifecycleOwner(this)
        view.setViewTreeSavedStateRegistryOwner(this)
        view.setViewTreeViewModelStoreOwner(this)
    }

    companion object {
        const val ACTION_START = "vn.scamshield.floatingrobot.START"
        const val ACTION_STOP = "vn.scamshield.floatingrobot.STOP"
        const val EXTRA_RESULT_CODE = "projection_result_code"
        const val EXTRA_RESULT_DATA = "projection_result_data"

        private const val CHANNEL_ID = "scamshield_floating_robot"
        private const val NOTIFICATION_ID = 4210
        const val ROBOT_DP = 64
        const val EXPANDED_WIDTH_DP = 284
        const val EXPANDED_HEIGHT_DP = 286

        @Volatile
        var running: Boolean = false
            private set

        fun requestStop(context: Context) {
            running = false
            val intent = Intent(context, FloatingRobotService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }
    }

    internal enum class VerticalAnchor { TOP, CENTER, BOTTOM }

    private val mainHandler = Handler(android.os.Looper.getMainLooper())
    private val expandedState = mutableStateOf(false)
    private val voiceAlertEnabledState = mutableStateOf(false)
    private var voiceAlertListenerRegistered = false
    private val voiceAlertPreferenceListener: (Boolean) -> Unit = { enabled ->
        mainHandler.post {
            if (!destroyed) voiceAlertEnabledState.value = enabled
        }
    }
    private val busyState = mutableStateOf(false)
    private val moodState = mutableStateOf(RobotMood.IDLE)
    private val openLeftState = mutableStateOf(false)
    private val verticalAnchorState = mutableStateOf(VerticalAnchor.CENTER)

    private var windowManager: WindowManager? = null
    private var composeView: ComposeView? = null
    private var windowParams: WindowManager.LayoutParams? = null
    private var dragTargetView: ComposeView? = null
    private var dragTargetParams: WindowManager.LayoutParams? = null
    private val dragTargetVisibleState = mutableStateOf(false)
    private val dragTargetActiveState = mutableStateOf(false)

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null

    @Volatile private var pendingAction: FloatingRobotAction? = null
    @Volatile private var captureRequestId = 0
    private var screenWidthPx = 1
    private var screenHeightPx = 1
    private var lastStatus = "Sẵn sàng"
    private var destroyed = false

    override fun onBind(intent: Intent?): IBinder? = null

    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (projection != null) return START_NOT_STICKY

        if (FaceBus.running) {
            Toast.makeText(this, "Hãy dừng phân tích video call trước khi bật robot chụp màn hình.", Toast.LENGTH_LONG).show()
            stopSelf()
            return START_NOT_STICKY
        }
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Cần cấp quyền hiển thị cửa sổ nổi cho ScamShield.", Toast.LENGTH_LONG).show()
            stopSelf()
            return START_NOT_STICKY
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        val resultData = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        if (resultCode == Int.MIN_VALUE || resultData == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        try {
            // MediaProjection foreground type must be active before getMediaProjection() on Android 14+.
            startRobotForeground()
            android.util.Log.i("ScamShieldRobot", "Foreground projection service started.")
            val manager = getSystemService(MediaProjectionManager::class.java)
            val createdProjection = manager.getMediaProjection(resultCode, resultData)
                ?: throw IllegalStateException("Android không cấp phiên chia sẻ màn hình.")
            projection = createdProjection
            createdProjection.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    mainHandler.post { stopSelf() }
                }
            }, mainHandler)

            val metrics = resources.displayMetrics
            screenWidthPx = max(1, metrics.widthPixels)
            screenHeightPx = max(1, metrics.heightPixels)
            captureThread = HandlerThread("scamshield-robot-capture").also { it.start() }
            captureHandler = Handler(captureThread!!.looper)

            val reader = ImageReader.newInstance(
                screenWidthPx,
                screenHeightPx,
                PixelFormat.RGBA_8888,
                2
            )
            imageReader = reader
            virtualDisplay = createdProjection.createVirtualDisplay(
                "ScamShield-floating-robot",
                screenWidthPx,
                screenHeightPx,
                metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                captureHandler
            ) ?: throw IllegalStateException("Android không tạo được VirtualDisplay cho robot.")

            // Initialize VirtualDisplay with a valid ImageReader surface, then detach it while idle.
            // A surface is attached again only for one user-requested screenshot.
            virtualDisplay?.setSurface(null)
            showOverlay()
            running = true
            android.util.Log.i("ScamShieldRobot", "Overlay added. Robot is now visible.")
            updateNotification("Robot đang bật. Chỉ chụp màn hình khi bạn bấm một chức năng.")
            return START_NOT_STICKY
        } catch (error: Exception) {
            running = false
            android.util.Log.e("ScamShieldRobot", "Robot initialization failed.", error)
            val message = "Không bật được robot nổi: " +
                (error.localizedMessage?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName)
            runCatching { updateNotification(message) }
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            stopSelf()
            return START_NOT_STICKY
        }
    }

    private fun startRobotForeground() {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Robot nổi ScamShield",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Trạng thái cửa sổ robot nổi và chụp màn hình theo thao tác."
                    setShowBadge(false)
                }
            )
        }
        val notification = buildNotification("Đang khởi tạo phiên chụp màn hình.")
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(status: String): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            4211,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this,
            4212,
            Intent(this, FloatingRobotService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this).setPriority(Notification.PRIORITY_LOW)
        }
        return builder
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("ScamShield · Robot nổi")
            .setContentText(status.take(120))
            .setStyle(Notification.BigTextStyle().bigText(status.take(300)))
            .setContentIntent(openApp)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Tắt robot", stop)
            .build()
    }

    private fun updateNotification(status: String) {
        lastStatus = status
        runCatching {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, buildNotification(status))
        }
    }

    private fun showOverlay() {
        voiceAlertEnabledState.value = VoiceAlerter.isEnabled(this)
        if (!voiceAlertListenerRegistered) {
            VoiceAlerter.addEnabledListener(voiceAlertPreferenceListener)
            voiceAlertListenerRegistered = true
        }
        val wm = getSystemService(WindowManager::class.java)
        windowManager = wm
        val robotPx = dp(ROBOT_DP)
        val params = WindowManager.LayoutParams(
            robotPx,
            robotPx,
            if (Build.VERSION.SDK_INT >= 26) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            },
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            x = (screenWidthPx - robotPx - dp(12)).coerceAtLeast(0)
            y = (screenHeightPx / 2 - robotPx / 2).coerceIn(0, (screenHeightPx - robotPx).coerceAtLeast(0))
            title = "ScamShield floating robot"
        }
        val view = ComposeView(this).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
            setContent {
                MaterialTheme {
                    FloatingRobotWindow(
                        expanded = expandedState.value,
                        busy = busyState.value,
                        mood = moodState.value,
                        openLeft = openLeftState.value,
                        verticalAnchor = verticalAnchorState.value,
                        onRobotTap = { toggleExpanded() },
                        onRobotDragStart = { showDragTarget() },
                        onRobotDrag = { dx, dy -> moveRobot(dx, dy) },
                        onRobotDragEnd = { finishRobotDrag() },
                        dragTargetVisible = dragTargetVisibleState.value,
                        dragTargetActive = dragTargetActiveState.value,
                        onAction = { action -> requestScreenshot(action) },
                        voiceAlertEnabled = voiceAlertEnabledState.value,
                        onVoiceAlertChange = { enabled ->
                            VoiceAlerter.setEnabled(this@FloatingRobotService, enabled)
                            voiceAlertEnabledState.value = enabled
                        }
                    )
                }
            }
        }
        attachOwners(view)
        try {
            wm.addView(view, params)
            lifecycleRegistry.currentState = Lifecycle.State.RESUMED
            composeView = view
            windowParams = params
            android.util.Log.i("ScamShieldRobot", "WindowManager.addView succeeded.")
        } catch (error: Exception) {
            android.util.Log.e("ScamShieldRobot", "WindowManager.addView failed.", error)
            throw IllegalStateException("Không thêm được cửa sổ nổi: " + (error.message ?: "lỗi WindowManager"), error)
        }
    }

    private fun toggleExpanded() {
        if (busyState.value) return
        val params = windowParams ?: return
        val robotLeft = params.x + robotOffsetXPx()
        val robotTop = params.y + robotOffsetYPx()
        val expand = !expandedState.value

        if (expand) {
            openLeftState.value = robotLeft + dp(ROBOT_DP / 2) > screenWidthPx / 2
            verticalAnchorState.value = chooseVerticalAnchor(robotTop)
            params.width = dp(EXPANDED_WIDTH_DP)
            params.height = dp(EXPANDED_HEIGHT_DP)
            params.x = robotLeft - robotOffsetXPx(expanded = true)
            params.y = robotTop - robotOffsetYPx(expanded = true)
        } else {
            params.width = dp(ROBOT_DP)
            params.height = dp(ROBOT_DP)
            params.x = robotLeft
            params.y = robotTop
        }
        expandedState.value = expand
        clampAndApply(params)
    }

    private fun chooseVerticalAnchor(robotTop: Int): VerticalAnchor {
        val extra = dp(EXPANDED_HEIGHT_DP - ROBOT_DP)
        val safe = dp(16)
        return when {
            robotTop < extra / 2 + safe -> VerticalAnchor.TOP
            robotTop + dp(ROBOT_DP) + extra / 2 > screenHeightPx - safe -> VerticalAnchor.BOTTOM
            else -> VerticalAnchor.CENTER
        }
    }

    private fun robotOffsetXPx(expanded: Boolean = expandedState.value): Int {
        return if (expanded && openLeftState.value) dp(EXPANDED_WIDTH_DP - ROBOT_DP) else 0
    }

    private fun robotOffsetYPx(expanded: Boolean = expandedState.value): Int {
        if (!expanded) return 0
        val extra = dp(EXPANDED_HEIGHT_DP - ROBOT_DP)
        return when (verticalAnchorState.value) {
            VerticalAnchor.TOP -> 0
            VerticalAnchor.CENTER -> extra / 2
            VerticalAnchor.BOTTOM -> extra
        }
    }

    private fun moveRobot(dx: Float, dy: Float) {
        val params = windowParams ?: return
        val robotSize = dp(ROBOT_DP)
        val robotLeft = (params.x + robotOffsetXPx() + dx.roundToInt())
            .coerceIn(0, (screenWidthPx - robotSize).coerceAtLeast(0))
        val robotTop = (params.y + robotOffsetYPx() + dy.roundToInt())
            .coerceIn(0, (screenHeightPx - robotSize).coerceAtLeast(0))

        if (expandedState.value) {
            openLeftState.value = robotLeft + robotSize / 2 > screenWidthPx / 2
            verticalAnchorState.value = chooseVerticalAnchor(robotTop)
            params.width = dp(EXPANDED_WIDTH_DP)
            params.height = dp(EXPANDED_HEIGHT_DP)
            params.x = robotLeft - robotOffsetXPx(expanded = true)
            params.y = robotTop - robotOffsetYPx(expanded = true)
        } else {
            params.width = robotSize
            params.height = robotSize
            params.x = robotLeft
            params.y = robotTop
        }
        clampAndApply(params)
        updateDragTargetHover(robotLeft + robotSize / 2, robotTop + robotSize / 2)
    }

    private fun showDragTarget() {
        if (dragTargetView != null) {
            dragTargetVisibleState.value = true
            return
        }
        val wm = windowManager ?: return
        val targetWidth = dp(108)
        val targetHeight = dp(104)
        val params = WindowManager.LayoutParams(
            targetWidth,
            targetHeight,
            if (Build.VERSION.SDK_INT >= 26) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            },
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            x = ((screenWidthPx - targetWidth) / 2).coerceAtLeast(0)
            y = (screenHeightPx - dp(116)).coerceAtLeast(0)
            title = "ScamShield drag-to-close target"
        }
        val target = ComposeView(this).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
            setContent {
                MaterialTheme {
                    FloatingRobotCloseTarget(
                        visible = dragTargetVisibleState.value,
                        active = dragTargetActiveState.value
                    )
                }
            }
        }
        attachOwners(target)
        try {
            wm.addView(target, params)
            dragTargetView = target
            dragTargetParams = params
            dragTargetVisibleState.value = true
            android.util.Log.i("ScamShieldRobot", "Drag-to-close target shown.")
        } catch (error: Exception) {
            android.util.Log.e("ScamShieldRobot", "Cannot show drag-to-close target.", error)
            target.disposeComposition()
            dragTargetView = null
            dragTargetParams = null
        }
    }

    private fun updateDragTargetHover(robotCenterX: Int, robotCenterY: Int) {
        if (!dragTargetVisibleState.value) return
        val targetCenterX = screenWidthPx / 2
        val targetCenterY = screenHeightPx - dp(64)
        val distance = kotlin.math.hypot(
            (robotCenterX - targetCenterX).toDouble(),
            (robotCenterY - targetCenterY).toDouble()
        )
        dragTargetActiveState.value = distance <= dp(88)
    }

    private fun hideDragTarget() {
        dragTargetVisibleState.value = false
        dragTargetActiveState.value = false
        val target = dragTargetView ?: return
        runCatching { windowManager?.removeView(target) }
            .onFailure { android.util.Log.w("ScamShieldRobot", "Cannot remove drag-to-close target.", it) }
        dragTargetView = null
        dragTargetParams = null
    }

    private fun finishRobotDrag() {
        val shouldClose = dragTargetActiveState.value
        hideDragTarget()
        if (shouldClose) {
            android.util.Log.i("ScamShieldRobot", "Robot dropped on close target.")
            running = false
            stopSelf()
        }
    }

    private fun clampAndApply(params: WindowManager.LayoutParams) {
        val maxX = (screenWidthPx - params.width).coerceAtLeast(0)
        val maxY = (screenHeightPx - params.height).coerceAtLeast(0)
        params.x = params.x.coerceIn(0, maxX)
        params.y = params.y.coerceIn(0, maxY)
        val view = composeView ?: return
        runCatching { windowManager?.updateViewLayout(view, params) }
            .onFailure { android.util.Log.w("ScamShieldRobot", "Cannot update overlay layout", it) }
    }

    private fun requestScreenshot(action: FloatingRobotAction) {
        if (busyState.value || pendingAction != null) return
        val reader = imageReader
        val handler = captureHandler
        val display = virtualDisplay
        if (reader == null || handler == null || display == null) {
            finishFailure("Phiên chụp màn hình không còn hoạt động.")
            return
        }

        busyState.value = true
        moodState.value = RobotMood.ANALYZING
        updateNotification("Đang chụp đúng một ảnh theo thao tác của bạn.")
        val requestId = ++captureRequestId
        pendingAction = action

        // Đảm bảo không còn frame cũ trong bộ đệm trước khi bật bề mặt chụp.
        runCatching {
            while (true) {
                val stale = reader.acquireLatestImage() ?: break
                stale.close()
            }
        }

        // Ẩn menu trước; VirtualDisplay đang tạm dừng (surface=null) khi không phân tích.
        composeView?.visibility = View.INVISIBLE
        reader.setOnImageAvailableListener({ source ->
            if (requestId != captureRequestId || pendingAction != action) {
                runCatching { source.acquireLatestImage()?.close() }
                return@setOnImageAvailableListener
            }

            source.setOnImageAvailableListener(null, null)
            pendingAction = null
            // Ngắt frame ngay khi đã lấy một ảnh; không tiếp tục capture khi OCR/API đang xử lý.
            runCatching { virtualDisplay?.setSurface(null) }

            val image = runCatching { source.acquireLatestImage() }.getOrNull()
            if (image == null) {
                mainHandler.post {
                    composeView?.visibility = View.VISIBLE
                    finishFailure("Không nhận được ảnh chụp màn hình.")
                }
                return@setOnImageAvailableListener
            }

            val bitmap = try {
                imageToBitmap(image)
            } catch (error: Exception) {
                android.util.Log.e("ScamShieldRobot", "Cannot convert screen frame", error)
                null
            } finally {
                image.close()
            }

            mainHandler.post { composeView?.visibility = View.VISIBLE }
            if (bitmap == null) {
                mainHandler.post { finishFailure("Không đọc được ảnh chụp màn hình.") }
                return@setOnImageAvailableListener
            }

            analysisExecutor.execute {
                try {
                    val outcome = FloatingRobotAnalysis.run(this@FloatingRobotService, action, bitmap)
                    mainHandler.post { finishOutcome(outcome) }
                } catch (error: Exception) {
                    android.util.Log.e("ScamShieldRobot", "Screenshot analysis failed", error)
                    mainHandler.post {
                        finishFailure(
                            error.localizedMessage?.takeIf { it.isNotBlank() }
                                ?: "Không thể phân tích ảnh chụp."
                        )
                    }
                } finally {
                    bitmap.recycle()
                }
            }
        }, handler)

        // Surface chỉ hoạt động sau khi robot đã ẩn; khung hình đầu tiên là ảnh cần phân tích.
        mainHandler.postDelayed({
            if (requestId == captureRequestId && pendingAction == action) {
                try {
                    display.setSurface(reader.surface)
                } catch (error: Exception) {
                    pendingAction = null
                    reader.setOnImageAvailableListener(null, null)
                    composeView?.visibility = View.VISIBLE
                    finishFailure("Không thể bắt đầu chụp màn hình: " + (error.message ?: "lỗi Android"))
                }
            }
        }, 300L)

        mainHandler.postDelayed({
            if (requestId == captureRequestId && pendingAction == action) {
                pendingAction = null
                reader.setOnImageAvailableListener(null, null)
                runCatching { display.setSurface(null) }
                composeView?.visibility = View.VISIBLE
                finishFailure("Chụp màn hình quá thời gian chờ. Hãy thử lại.")
            }
        }, 5_000L)
    }

    private fun imageToBitmap(image: MediaImage): Bitmap {
        val plane = image.planes[0]
        val pixelStride = plane.pixelStride
        val rowPadding = plane.rowStride - pixelStride * image.width
        val paddedWidth = image.width + rowPadding / pixelStride
        val full = Bitmap.createBitmap(paddedWidth, image.height, Bitmap.Config.ARGB_8888)
        val buffer: ByteBuffer = plane.buffer
        buffer.rewind()
        full.copyPixelsFromBuffer(buffer)
        if (paddedWidth == image.width) return full
        val cropped = Bitmap.createBitmap(full, 0, 0, image.width, image.height)
        full.recycle()
        return cropped
    }

    private fun finishOutcome(outcome: FloatingRobotOutcome) {
        if (destroyed) return
        busyState.value = false
        moodState.value = when (outcome.riskLevel) {
            2 -> RobotMood.WARNING
            1 -> RobotMood.THINKING
            else -> RobotMood.CUTE
        }
        updateNotification(outcome.shortStatus)
        if (outcome.riskLevel > 0) {
            Store.log(this, outcome.riskLevel, outcome.title, outcome.details)
            Notifier.show(
                this,
                outcome.title,
                outcome.details,
                feedbackEventId = outcome.learningText?.let { AppChatMonitor.newEventId() },
                feedbackCategory = "FLOATING_ROBOT_SCREENSHOT",
                feedbackConfidence = if (outcome.riskLevel >= 2) "HIGH" else "MEDIUM",
                learningText = outcome.learningText
            )
            Alerter.fire(this, outcome.riskLevel)
        } else {
            Toast.makeText(this, outcome.title + "\n" + outcome.details, Toast.LENGTH_LONG).show()
        }
    }

    private fun finishFailure(message: String) {
        if (destroyed) return
        busyState.value = false
        moodState.value = RobotMood.SAD
        updateNotification(message)
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    override fun onDestroy() {
        destroyed = true
        if (voiceAlertListenerRegistered) {
            VoiceAlerter.removeEnabledListener(voiceAlertPreferenceListener)
            voiceAlertListenerRegistered = false
        }
        running = false
        pendingAction = null
        runCatching { imageReader?.setOnImageAvailableListener(null, null) }
        hideDragTarget()
        runCatching { windowManager?.removeView(composeView) }
        composeView = null
        windowParams = null
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { projection?.stop() }
        projection = null
        captureThread?.quitSafely()
        captureThread = null
        captureHandler = null
        analysisExecutor.shutdownNow()
        stopForeground(true)
        lifecycleRegistry.currentState = Lifecycle.State.DESTROYED
        owningViewModelStore.clear()
        super.onDestroy()
    }

    private val analysisExecutor by lazy { java.util.concurrent.Executors.newSingleThreadExecutor() }
}

/** Trạng thái chạm của robot, tính theo toạ độ MÀN HÌNH (raw) chứ không theo toạ độ trong cửa sổ. */
private class RobotTouchState {
    var active = false
    var dragged = false
    var downRawX = 0f
    var downRawY = 0f
    var lastRawX = 0f
    var lastRawY = 0f
    var accX = 0f
    var accY = 0f

    fun begin(rawX: Float, rawY: Float) {
        active = true
        dragged = false
        downRawX = rawX; downRawY = rawY
        lastRawX = rawX; lastRawY = rawY
        accX = 0f; accY = 0f
    }

    fun reset() {
        active = false
        dragged = false
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun FloatingRobotWindow(
    expanded: Boolean,
    busy: Boolean,
    mood: RobotMood,
    openLeft: Boolean,
    verticalAnchor: FloatingRobotService.VerticalAnchor,
    onRobotTap: () -> Unit,
    onRobotDragStart: () -> Unit,
    onRobotDrag: (Float, Float) -> Unit,
    onRobotDragEnd: () -> Unit,
    dragTargetVisible: Boolean,
    dragTargetActive: Boolean,
    onAction: (FloatingRobotAction) -> Unit,
    voiceAlertEnabled: Boolean,
    onVoiceAlertChange: (Boolean) -> Unit
) {
    val progress = animateFloatAsState(
        targetValue = if (expanded) 1f else 0f,
        animationSpec = tween(if (expanded) 220 else 160),
        label = "floatingRobotAssistiveMenu"
    ).value

    val touch = remember { RobotTouchState() }
    val touchSlop = LocalViewConfiguration.current.touchSlop
    val currentTap = rememberUpdatedState(onRobotTap)
    val currentDragStart = rememberUpdatedState(onRobotDragStart)
    val currentDrag = rememberUpdatedState(onRobotDrag)
    val currentDragEnd = rememberUpdatedState(onRobotDragEnd)

    val rootWidth = if (expanded) FloatingRobotService.EXPANDED_WIDTH_DP.dp else FloatingRobotService.ROBOT_DP.dp
    val rootHeight = if (expanded) FloatingRobotService.EXPANDED_HEIGHT_DP.dp else FloatingRobotService.ROBOT_DP.dp
    val robotX = if (expanded && openLeft) {
        (FloatingRobotService.EXPANDED_WIDTH_DP - FloatingRobotService.ROBOT_DP).dp
    } else 0.dp
    val robotY = if (!expanded) 0.dp else when (verticalAnchor) {
        FloatingRobotService.VerticalAnchor.TOP -> 0.dp
        FloatingRobotService.VerticalAnchor.CENTER -> ((FloatingRobotService.EXPANDED_HEIGHT_DP - FloatingRobotService.ROBOT_DP) / 2).dp
        FloatingRobotService.VerticalAnchor.BOTTOM -> (FloatingRobotService.EXPANDED_HEIGHT_DP - FloatingRobotService.ROBOT_DP).dp
    }

    // Panel stays on the side opposite the robot, like Samsung Assistant menu.
    // The actual WindowManager bounds are expanded only while this panel is visible.
    val panelX = if (openLeft) 0.dp else FloatingRobotService.ROBOT_DP.dp
    val panelY = 0.dp
    val robotCenterX = robotX.value + FloatingRobotService.ROBOT_DP / 2f
    val robotCenterY = robotY.value + FloatingRobotService.ROBOT_DP / 2f

    Box(Modifier.size(rootWidth, rootHeight)) {
        if (expanded) {
            FloatingRobotAssistivePanel(
                x = panelX,
                y = panelY,
                progress = progress,
                busy = busy,
                robotCenterX = robotCenterX,
                robotCenterY = robotCenterY,
                enabled = !busy && progress > 0.96f,
                onMessage = { onAction(FloatingRobotAction.QUICK_MESSAGE) },
                onImage = { onAction(FloatingRobotAction.IMAGE) },
                onUrl = { onAction(FloatingRobotAction.URL) },
                voiceAlertEnabled = voiceAlertEnabled,
                onVoiceAlertChange = onVoiceAlertChange
            )
        }

        Box(
            modifier = Modifier
                .offset(robotX, robotY)
                .size(FloatingRobotService.ROBOT_DP.dp)
                .clip(CircleShape)
                .background(Brush.linearGradient(listOf(Color(0xFF297FE8), Color(0xFF123F83))))
                .border(2.dp, Color.White, CircleShape)
                // Drag and tap are handled only on the robot, never on the full ComposeView.
                // Dùng toạ độ raw (màn hình): cửa sổ di chuyển theo ngón tay nên toạ độ local bị lệch
                // theo từng khung hình, tính delta từ toạ độ local sẽ làm robot giật cách khung.
                .pointerInteropFilter { event ->
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            touch.begin(event.rawX, event.rawY)
                            true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            if (!touch.active) {
                                false
                            } else {
                                val rx = event.rawX
                                val ry = event.rawY
                                if (!touch.dragged) {
                                    val dist = kotlin.math.hypot(
                                        (rx - touch.downRawX).toDouble(),
                                        (ry - touch.downRawY).toDouble()
                                    )
                                    if (dist > touchSlop) {
                                        touch.dragged = true
                                        currentDragStart.value()
                                    }
                                }
                                if (touch.dragged) {
                                    touch.accX += rx - touch.lastRawX
                                    touch.accY += ry - touch.lastRawY
                                    touch.lastRawX = rx
                                    touch.lastRawY = ry
                                    val stepX = touch.accX.roundToInt()
                                    val stepY = touch.accY.roundToInt()
                                    if (stepX != 0 || stepY != 0) {
                                        touch.accX -= stepX
                                        touch.accY -= stepY
                                        currentDrag.value(stepX.toFloat(), stepY.toFloat())
                                    }
                                }
                                true
                            }
                        }
                        MotionEvent.ACTION_UP -> {
                            if (touch.active) {
                                if (touch.dragged) currentDragEnd.value() else currentTap.value()
                            }
                            touch.reset()
                            true
                        }
                        MotionEvent.ACTION_CANCEL -> {
                            if (touch.active && touch.dragged) currentDragEnd.value()
                            touch.reset()
                            true
                        }
                        else -> false
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            RobotMascot(
                modifier = Modifier.size(FloatingRobotService.ROBOT_DP.dp),
                size = 32.dp,
                mood = mood
            )
            if (busy) {
                CircularProgressIndicator(
                    modifier = Modifier.size(54.dp),
                    color = Color.White,
                    strokeWidth = 2.dp
                )
            }
        }
    }
}

/**
 * Compact Assistant-menu style panel: three clear actions in an opaque card.
 * It animates out from the robot and flips to the opposite side near screen edges.
 */
@Composable
private fun FloatingRobotAssistivePanel(
    x: androidx.compose.ui.unit.Dp,
    y: androidx.compose.ui.unit.Dp,
    progress: Float,
    busy: Boolean,
    robotCenterX: Float,
    robotCenterY: Float,
    enabled: Boolean,
    onMessage: () -> Unit,
    onImage: () -> Unit,
    onUrl: () -> Unit,
    voiceAlertEnabled: Boolean,
    onVoiceAlertChange: (Boolean) -> Unit
) {
    val panelWidth = 220.dp
    val panelHeight = FloatingRobotService.EXPANDED_HEIGHT_DP.dp
    val panelCenterX = x.value + panelWidth.value / 2f
    val panelCenterY = y.value + panelHeight.value / 2f

    Surface(
        modifier = Modifier
            .offset(x, y)
            .size(panelWidth, panelHeight)
            .graphicsLayer {
                alpha = progress
                scaleX = 0.94f + 0.06f * progress
                scaleY = 0.94f + 0.06f * progress
                translationX = (robotCenterX - panelCenterX) * (1f - progress)
                translationY = (robotCenterY - panelCenterY) * (1f - progress)
            },
        shape = RoundedCornerShape(24.dp),
        color = Color(0xFF101F3A),
        shadowElevation = 16.dp,
        border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFF3D6DA8))
    ) {
        Column(
            modifier = Modifier.fillMaxSize().padding(horizontal = 10.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically)
        ) {
            Text(
                "TRỢ LÝ SCAMSHIELD",
                color = Color(0xFF9CC8FF),
                fontSize = 10.sp,
                maxLines = 1
            )
            Text(
                "Bạn muốn kiểm tra gì?",
                color = Color.White,
                fontSize = 13.sp,
                maxLines = 1
            )
            FloatingRobotAssistiveAction(
                label = "Tin nhắn nhanh",
                subtitle = "Quét nội dung đang hiển thị",
                icon = Icons.Rounded.Sms,
                iconTint = Color(0xFF65B4FF),
                enabled = enabled,
                onClick = onMessage
            )
            FloatingRobotAssistiveAction(
                label = "Phân tích ảnh",
                subtitle = "Kiểm tra dấu hiệu trong ảnh",
                icon = Icons.Rounded.Image,
                iconTint = Color(0xFF7CD9C2),
                enabled = enabled,
                onClick = onImage
            )
            FloatingRobotAssistiveAction(
                label = "Kiểm tra URL",
                subtitle = "Phát hiện đường dẫn đáng ngờ",
                icon = Icons.Rounded.Link,
                iconTint = Color(0xFFFFC66D),
                enabled = enabled,
                onClick = onUrl
            )
            Row(
                // Material 3 Switch needs a 48dp minimum touch target.
                modifier = Modifier.fillMaxWidth().height(52.dp)
                    .background(Color(0xFF1B3152), RoundedCornerShape(13.dp))
                    .border(1.dp, Color(0xFF355578), RoundedCornerShape(13.dp))
                    .padding(horizontal = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
                    Text("Giọng cảnh báo", color = Color.White, fontSize = 11.sp, maxLines = 1)
                    Text(
                        if (voiceAlertEnabled) "Đang bật · đọc tiếng Việt" else "Đang tắt · chỉ rung/viền",
                        color = Color(0xFFB3C6DD), fontSize = 8.sp, maxLines = 1
                    )
                }
                Switch(
                    modifier = Modifier.size(width = 52.dp, height = 48.dp),
                    checked = voiceAlertEnabled,
                    onCheckedChange = onVoiceAlertChange,
                    enabled = !busy
                )
            }
        }
    }
}

@Composable
private fun FloatingRobotAssistiveAction(
    label: String,
    subtitle: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    iconTint: Color,
    enabled: Boolean,
    onClick: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .height(40.dp)
            .clickable(enabled = enabled, onClick = onClick),
        shape = RoundedCornerShape(13.dp),
        color = Color(0xFF1B3152),
        border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFF355578))
    ) {
        Row(
            modifier = Modifier.fillMaxSize().padding(horizontal = 9.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(27.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(Color(0xFF29486E)),
                contentAlignment = Alignment.Center
            ) {
                Icon(icon, contentDescription = null, tint = iconTint, modifier = Modifier.size(17.dp))
            }
            Column(
                modifier = Modifier.weight(1f).padding(start = 8.dp),
                verticalArrangement = Arrangement.Center
            ) {
                Text(label, color = Color.White, fontSize = 11.sp, maxLines = 1)
                Text(subtitle, color = Color(0xFFB3C6DD), fontSize = 8.sp, maxLines = 1)
            }
            Icon(
                Icons.Rounded.ChevronRight,
                contentDescription = null,
                tint = Color(0xFF9AB6D5),
                modifier = Modifier.size(17.dp)
            )
        }
    }
}

@Composable
private fun FloatingRobotCloseTarget(
    visible: Boolean,
    active: Boolean
) {
    androidx.compose.animation.AnimatedVisibility(
        visible = visible,
        enter = androidx.compose.animation.fadeIn(tween(130)) +
            androidx.compose.animation.scaleIn(tween(160)),
        exit = androidx.compose.animation.fadeOut(tween(100)) +
            androidx.compose.animation.scaleOut(tween(100))
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Surface(
                modifier = Modifier.size(if (active) 66.dp else 58.dp),
                shape = CircleShape,
                color = if (active) Color(0xFFB91C1C) else Color(0xFF28364B),
                shadowElevation = if (active) 16.dp else 8.dp,
                border = androidx.compose.foundation.BorderStroke(
                    if (active) 3.dp else 1.dp,
                    if (active) Color(0xFFFFB4AB) else Color(0xFF70829B)
                )
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        Icons.Rounded.Close,
                        contentDescription = "Thả robot vào đây để tắt",
                        tint = Color.White,
                        modifier = Modifier.size(30.dp)
                    )
                }
            }
            Text(
                if (active) "Thả để tắt" else "Tắt robot",
                color = Color.White,
                fontSize = 10.sp,
                maxLines = 1
            )
        }
    }
}