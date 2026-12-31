package vn.scamshield

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Downloads the multilingual Whisper tiny model once into app-private storage.
 * The native AAR used by this test build currently supports arm64-v8a only.
 */
object WhisperModelManager {
    private const val MODEL_FILE_NAME = "ggml-tiny.bin"
    private const val MODEL_URL =
        "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-tiny.bin?download=true"
    private const val GGML_FILE_MAGIC = 0x67676d6c
    private const val MAX_MODEL_BYTES = 100L * 1024L * 1024L
    private const val MIN_MODEL_BYTES = 50L * 1024L * 1024L

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ScamShield-WhisperModelInstall").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val installing = AtomicBoolean(false)

    fun isSupportedDevice(): Boolean =
        Build.SUPPORTED_ABIS.any { it.equals("arm64-v8a", ignoreCase = true) }

    fun modelFile(context: Context): File =
        File(File(context.applicationContext.filesDir, "whisper"), MODEL_FILE_NAME)

    fun isInstalled(context: Context): Boolean {
        val file = modelFile(context)
        if (!file.isFile || file.length() !in MIN_MODEL_BYTES..MAX_MODEL_BYTES) return false
        return hasGgmlMagic(file)
    }

    fun isDownloading(): Boolean = installing.get()

    /**
     * Download the multilingual ggml-tiny model (~75 MiB).
     * Progress and completion callbacks are always delivered on the main thread.
     */
    fun install(
        context: Context,
        onProgress: (Int, String) -> Unit,
        onComplete: (Boolean, String?) -> Unit
    ) {
        val app = context.applicationContext
        if (!isSupportedDevice()) {
            mainHandler.post {
                onComplete(false, "Whisper bản thử nghiệm hiện yêu cầu thiết bị arm64-v8a.")
            }
            return
        }
        if (isInstalled(app)) {
            mainHandler.post { onComplete(true, null) }
            return
        }
        if (!installing.compareAndSet(false, true)) {
            mainHandler.post { onComplete(false, "Quá trình tải mô hình Whisper đang chạy.") }
            return
        }

        executor.execute {
            var connection: HttpURLConnection? = null
            val modelDirectory = File(app.filesDir, "whisper")
            val partial = File(modelDirectory, "$MODEL_FILE_NAME.part")
            val destination = modelFile(app)
            try {
                modelDirectory.mkdirs()
                partial.delete()

                postProgress(onProgress, 0, "Đang tải Whisper tiny đa ngôn ngữ (~75 MB)…")
                connection = (URL(MODEL_URL).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 30_000
                    readTimeout = 120_000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "ScamShield-VN/4.24")
                }
                val responseCode = connection.responseCode
                if (responseCode !in 200..299) {
                    throw IOException("Máy chủ mô hình Whisper trả HTTP $responseCode.")
                }

                val expectedLength = connection.contentLengthLong
                if (expectedLength > MAX_MODEL_BYTES) {
                    throw IOException("Mô hình Whisper vượt giới hạn dung lượng cho phép.")
                }

                var downloaded = 0L
                connection.inputStream.use { input ->
                    BufferedOutputStream(FileOutputStream(partial)).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var lastProgress = -1
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            if (count == 0) continue
                            downloaded += count
                            if (downloaded > MAX_MODEL_BYTES) {
                                throw IOException("Mô hình Whisper tải về vượt giới hạn dung lượng.")
                            }
                            output.write(buffer, 0, count)
                            val denominator = if (expectedLength > 0L) expectedLength else 75L * 1024L * 1024L
                            val progress = (downloaded * 95L / denominator).toInt().coerceIn(0, 95)
                            if (progress != lastProgress) {
                                lastProgress = progress
                                val downloadedMb = downloaded / (1024L * 1024L)
                                postProgress(onProgress, progress, "Đang tải mô hình Whisper… " + downloadedMb + " MB")
                            }
                        }
                    }
                }

                if (partial.length() < MIN_MODEL_BYTES) {
                    throw IOException("Tệp Whisper tải về quá nhỏ hoặc bị gián đoạn.")
                }
                if (expectedLength > 0L && downloaded != expectedLength) {
                    throw IOException("Tệp Whisper tải chưa đủ dung lượng, vui lòng tải lại.")
                }
                if (!hasGgmlMagic(partial)) {
                    throw IOException(
                        "Tệp tải về không phải mô hình Whisper GGML hợp lệ. " +
                            "Có thể máy chủ đã trả về trang HTML thay vì dữ liệu mô hình."
                    )
                }

                if (destination.exists() && !destination.delete()) {
                    throw IOException("Không thể thay thế mô hình Whisper cũ.")
                }
                if (!partial.renameTo(destination)) {
                    throw IOException("Không thể hoàn tất cài đặt mô hình Whisper.")
                }

                postProgress(onProgress, 100, "Đã cài Whisper tiny. Có thể nhận dạng offline.")
                mainHandler.post { onComplete(true, null) }
            } catch (error: Exception) {
                partial.delete()
                val message = error.localizedMessage?.takeIf { it.isNotBlank() }
                    ?: "Không thể tải hoặc cài mô hình Whisper."
                mainHandler.post { onComplete(false, message) }
            } finally {
                connection?.disconnect()
                installing.set(false)
            }
        }
    }

    /** Remove the previous Vosk model left behind by an upgrade, freeing app storage. */
    fun removeLegacyVoskModel(context: Context) {
        val app = context.applicationContext
        executor.execute {
            runCatching {
                File(app.filesDir, "vosk-model-small-vn-0.4").deleteRecursively()
                File(app.filesDir, "vosk-model-small-vn-0.4.installing").deleteRecursively()
            }
        }
    }

    /**
     * whisper.cpp writes GGML_FILE_MAGIC (0x67676d6c) as a little-endian
     * 32-bit integer. Its four bytes on disk are therefore "lmgg", not the
     * printable string "ggml".
     */
    private fun hasGgmlMagic(file: File): Boolean = runCatching {
        file.inputStream().use { input ->
            val header = ByteArray(4)
            input.read(header) == 4 &&
                ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).getInt() == GGML_FILE_MAGIC
        }
    }.getOrDefault(false)

    private fun postProgress(callback: (Int, String) -> Unit, progress: Int, message: String) {
        mainHandler.post { callback(progress, message) }
    }
}
