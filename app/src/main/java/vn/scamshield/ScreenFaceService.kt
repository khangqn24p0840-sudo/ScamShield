package vn.scamshield

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.IBinder
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import vn.scamshield.face.*
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.min

/**
 * Theo dõi video call sau khi người dùng đồng ý chia sẻ màn hình.
 * Xử lý cục bộ bằng ML Kit + TFLite; nếu người dùng bật riêng tùy chọn AI,
 * chỉ ảnh crop khuôn mặt (không gửi toàn màn hình hay âm thanh) được gửi theo lô tới server.
 */
class ScreenFaceService : Service() {
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var worker: android.os.HandlerThread? = null
    private var observer: FaceObserver? = null
    private val analyzer = FaceLivenessAnalyzer()
    private val gate = FaceAlertGate(suspiciousHoldMs = 3_000)
    private var lastFrameAt = 0L
    private var lastEvalAt = 0L
    private var startedAt = 0L

    private var cloudFrames = JSONArray()
    private var cloudBatchStartedAt = 0L
    private var lastCloudSampleAt = 0L
    private var cloudUploadInFlight = false
    private var lastCloudAlertAt = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (projection != null) return START_NOT_STICKY
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(
                NotificationChannel("face", "Kiểm tra khuôn mặt", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, "face")
            else Notification.Builder(this)
        val notification = builder
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("🎭 ScamShield đang kiểm tra khuôn mặt video call")
            .setContentText("Phân tích cục bộ; chỉ gửi ảnh crop lên AI nếu bạn bật tùy chọn.")
            .setOngoing(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    this, 0, Intent(this, MainActivity::class.java),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            ).build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(8, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(8, notification)
        }

        val startIntent = intent
        if (startIntent == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        val data = startIntent.getParcelableExtra<Intent>("data")
        if (data == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        val managerProjection = getSystemService(MediaProjectionManager::class.java)
        val createdProjection = managerProjection.getMediaProjection(startIntent.getIntExtra("code", 0), data)
        if (createdProjection == null) {
            stopForeground(true)
            stopSelf()
            return START_NOT_STICKY
        }
        projection = createdProjection
        createdProjection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopSelf() }
        }, Handler(Looper.getMainLooper()))

        val metrics = resources.displayMetrics
        val width = max(1, metrics.widthPixels / 2)
        val height = max(1, metrics.heightPixels / 2)
        worker = android.os.HandlerThread("scamshield-face-analysis").also { it.start() }
        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        virtualDisplay = createdProjection.createVirtualDisplay(
            "scamshield-face", width, height, metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.surface, null, null
        )

        val classifier = TfliteDeepfakeClassifier(this)
        observer = FaceObserver(this, classifier)
        FaceBus.deepfakeModelReady = classifier.isAvailable
        FaceBus.cloudStatus = when {
            !Store.flag(this, "face_live_cloud_ai") -> "AI server video call đang tắt; xử lý bằng mô hình trên máy."
            Store.str(this, "token").isBlank() -> "Cần đăng nhập để gửi khung hình lên AI server."
            else -> "Đã bật gửi ảnh crop khuôn mặt lên AI server."
        }
        startedAt = SystemClock.elapsedRealtime()
        FaceBus.verdict = null
        FaceBus.running = true
        reader.setOnImageAvailableListener({ handle(it) }, Handler(worker!!.looper))
        return START_NOT_STICKY
    }

    private fun handle(reader: ImageReader) {
        val image = reader.acquireLatestImage() ?: return
        var wide: Bitmap? = null
        var frame: Bitmap? = null
        try {
            val now = SystemClock.elapsedRealtime()
            if (now - lastFrameAt < 110L) return
            lastFrameAt = now
            if (now - startedAt > 20 * 60_000L) {
                Handler(Looper.getMainLooper()).post { stopSelf() }
                return
            }
            val plane = image.planes[0]
            val padding = plane.rowStride - plane.pixelStride * image.width
            wide = Bitmap.createBitmap(
                image.width + padding / plane.pixelStride,
                image.height,
                Bitmap.Config.ARGB_8888
            )
            wide!!.copyPixelsFromBuffer(plane.buffer)
            frame = if (wide!!.width != image.width) {
                Bitmap.createBitmap(wide!!, 0, 0, image.width, image.height)
            } else wide

            val bitmap = frame!!
            val observation = observer?.observe(bitmap, now) ?: FaceObservation.none(now)
            analyzer.add(observation)
            collectCloudFaceFrame(bitmap, observation, now)

            if (now - lastEvalAt >= 1000L) {
                lastEvalAt = now
                val verdict = analyzer.evaluate()
                FaceBus.verdict = verdict
                if (gate.shouldAlert(verdict, now)) alertLocal(verdict)
            }
        } catch (error: Exception) {
            android.util.Log.e("ScamShieldFace", "Frame analysis failed", error)
        } finally {
            image.close()
            if (frame != null && frame !== wide) frame?.recycle()
            wide?.recycle()
        }
    }

    @Synchronized
    private fun collectCloudFaceFrame(bitmap: Bitmap, observation: FaceObservation, now: Long) {
        if (!Store.flag(this, "face_live_cloud_ai")) return
        if (Store.str(this, "token").isBlank()) {
            FaceBus.cloudStatus = "Cần đăng nhập để gửi khung hình lên AI server."
            return
        }
        if (cloudUploadInFlight || !observation.faceFound || now - lastCloudSampleAt < 1000L) return

        if (cloudBatchStartedAt == 0L) cloudBatchStartedAt = now
        val faceRect = Rect(
            observation.faceLeft, observation.faceTop,
            observation.faceRight, observation.faceBottom
        )
        if (faceRect.width() < 20 || faceRect.height() < 20) return
        val padX = (faceRect.width() * 0.22f).toInt()
        val padY = (faceRect.height() * 0.22f).toInt()
        faceRect.inset(-padX, -padY)
        if (!faceRect.intersect(0, 0, bitmap.width, bitmap.height)) return

        var crop: Bitmap? = null
        var scaled: Bitmap? = null
        try {
            val faceCrop = Bitmap.createBitmap(bitmap, faceRect.left, faceRect.top, faceRect.width(), faceRect.height())
            crop = faceCrop
            val maxSide = 384
            val scale = min(1.0, maxSide.toDouble() / max(faceCrop.width, faceCrop.height))
            val width = max(1, (faceCrop.width * scale).toInt())
            val height = max(1, (faceCrop.height * scale).toInt())
            val scaledBitmap = if (width != faceCrop.width || height != faceCrop.height)
                Bitmap.createScaledBitmap(faceCrop, width, height, true) else faceCrop
            scaled = scaledBitmap

            val output = ByteArrayOutputStream()
            var quality = 72
            var bytes: ByteArray
            do {
                output.reset()
                scaledBitmap.compress(Bitmap.CompressFormat.JPEG, quality, output)
                bytes = output.toByteArray()
                quality -= 8
            } while (bytes.size > 220 * 1024 && quality >= 40)
            if (bytes.isEmpty() || bytes.size > 250 * 1024) return

            cloudFrames.put(
                JSONObject()
                    .put("timestamp_ms", (now - cloudBatchStartedAt).coerceAtLeast(0L))
                    .put("mime", "image/jpeg")
                    .put("data", android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP))
            )
            lastCloudSampleAt = now
            FaceBus.cloudStatus = "Đã lấy \${cloudFrames.length()} khung khuôn mặt; đang chuẩn bị gửi AI."
            if (cloudFrames.length() >= 16 && now - cloudBatchStartedAt >= 14_000L) {
                submitCloudBatch(now)
            }
        } finally {
            if (scaled != null && scaled !== crop) scaled?.recycle()
            crop?.recycle()
        }
    }

    @Synchronized
    private fun submitCloudBatch(now: Long) {
        if (cloudUploadInFlight || cloudFrames.length() < 16) return
        val frames = cloudFrames
        val duration = (now - cloudBatchStartedAt).coerceIn(1000L, 30_000L)
        cloudFrames = JSONArray()
        cloudBatchStartedAt = 0L
        cloudUploadInFlight = true
        FaceBus.cloudStatus = "Đang gửi \${frames.length()} ảnh crop khuôn mặt lên AI server…"

        val payload = JSONObject()
            .put("duration_ms", duration)
            .put("frames", frames)
        Api.call(this, "POST", "/api/analyze/video", payload) { code, response ->
            synchronized(this@ScreenFaceService) {
                cloudUploadInFlight = false
                if (code in 200..299 && response != null) {
                    val verdict = response.optString("verdict")
                    val count = response.optInt("frames_analyzed", frames.length())
                    val confidence = response.optString("confidence", "LOW").uppercase()
                    val note = response.optString("note").take(500)
                    FaceBus.cloudStatus = "AI server đã phân tích $count khung hình · độ tin cậy $confidence. " +
                        (note.ifBlank { "Kết quả chỉ mang tính chỉ báo." })
                    if (verdict == "likely_fake" || verdict == "suspicious") {
                        val current = SystemClock.elapsedRealtime()
                        if (current - lastCloudAlertAt >= 60_000L) {
                            lastCloudAlertAt = current
                            val high = verdict == "likely_fake"
                            val title = if (high) {
                                "🚨 AI server nghi phát hiện video deepfake"
                            } else {
                                "⚠️ AI server phát hiện video có dấu hiệu bất thường"
                            }
                            val detail = buildString {
                                append(note.ifBlank { "AI server phát hiện dấu hiệu cần kiểm tra thêm." })
                                append("\\nĐộ tin cậy: ").append(confidence)
                                append("\\nHãy xác minh người gọi bằng một kênh liên lạc khác.")
                            }
                            Alerter.fire(this@ScreenFaceService, if (high) 2 else 1)
                            Notifier.show(this@ScreenFaceService, title, detail)
                            Store.log(this@ScreenFaceService, if (high) 2 else 1, title, detail)
                        }
                    }
                } else {
                    val error = response?.optString("error")?.takeIf { it.isNotBlank() }
                        ?: "Chưa nhận được phản hồi từ AI server (HTTP $code)."
                    FaceBus.cloudStatus = error
                    android.util.Log.w("ScamShieldFace", error)
                }
                if (cloudFrames.length() >= 16) submitCloudBatch(SystemClock.elapsedRealtime())
            }
        }
    }

    private fun alertLocal(verdict: FaceVerdict) {
        val level = if (verdict.level == FaceLevel.HIGH) 2 else 1
        Alerter.fire(this, level)
        Notifier.show(
            this,
            if (level == 2) "🚨 Nghi giả mạo khuôn mặt trong video call" else "⚠️ Khuôn mặt có dấu hiệu bất thường",
            verdict.headline + ".\\n" + verdict.advice
        )
        Store.log(this, level, "Khuôn mặt video call nghi giả mạo", verdict.headline)
    }

    override fun onDestroy() {
        FaceBus.running = false
        FaceBus.deepfakeModelReady = false
        imageReader?.setOnImageAvailableListener(null, null)
        virtualDisplay?.release()
        projection?.stop()
        worker?.quitSafely()
        observer?.close()
        super.onDestroy()
    }
}
