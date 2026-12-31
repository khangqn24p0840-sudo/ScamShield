package vn.scamshield

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Downloads the official Sherpa-ONNX Vietnamese Zipformer INT8 bundle (~74 MB extracted).
 * Attribution and license details are documented in docs/THIRD_PARTY_ASR_NOTICE.md.
 */
object SherpaModelManager {
    private const val MODEL_DIRECTORY = "sherpa-onnx-zipformer-vi-int8"
    private const val ARCHIVE_NAME = "sherpa-onnx-zipformer-vi-int8-2025-04-20.tar.bz2"
    private const val ARCHIVE_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-zipformer-vi-int8-2025-04-20.tar.bz2"
    private const val EXPECTED_ARCHIVE_BYTES = 60_181_038L
    private const val MIN_ARCHIVE_BYTES = 50L * 1024L * 1024L
    private const val MAX_ARCHIVE_BYTES = 80L * 1024L * 1024L
    private const val MAX_ENTRY_BYTES = 90L * 1024L * 1024L

    private val requiredFiles = setOf(
        "encoder-epoch-12-avg-8.int8.onnx",
        "decoder-epoch-12-avg-8.onnx",
        "joiner-epoch-12-avg-8.int8.onnx",
        "tokens.txt"
    )
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ScamShield-SherpaModelInstall").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val installing = AtomicBoolean(false)

    fun isSupportedDevice(): Boolean =
        Build.SUPPORTED_ABIS.any { it.equals("arm64-v8a", ignoreCase = true) }

    fun modelDirectory(context: Context): File =
        File(context.applicationContext.filesDir, MODEL_DIRECTORY)

    fun encoderFile(context: Context): File = File(modelDirectory(context), "encoder-epoch-12-avg-8.int8.onnx")
    fun decoderFile(context: Context): File = File(modelDirectory(context), "decoder-epoch-12-avg-8.onnx")
    fun joinerFile(context: Context): File = File(modelDirectory(context), "joiner-epoch-12-avg-8.int8.onnx")
    fun tokensFile(context: Context): File = File(modelDirectory(context), "tokens.txt")

    fun isInstalled(context: Context): Boolean {
        if (!isSupportedDevice()) return false
        val encoder = encoderFile(context)
        val decoder = decoderFile(context)
        val joiner = joinerFile(context)
        val tokens = tokensFile(context)
        return modelDirectory(context).isDirectory &&
            encoder.isFile && encoder.length() in (40L * 1024L * 1024L)..(90L * 1024L * 1024L) &&
            decoder.isFile && decoder.length() in (1L * 1024L * 1024L)..(10L * 1024L * 1024L) &&
            joiner.isFile && joiner.length() in (100L * 1024L)..(5L * 1024L * 1024L) &&
            tokens.isFile && tokens.length() in (10L * 1024L)..(500L * 1024L)
    }

    fun isDownloading(): Boolean = installing.get()

    fun install(
        context: Context,
        onProgress: (Int, String) -> Unit,
        onComplete: (Boolean, String?) -> Unit
    ) {
        val app = context.applicationContext
        if (!isSupportedDevice()) {
            mainHandler.post {
                onComplete(false, "Sherpa-ONNX bản này hiện yêu cầu thiết bị arm64-v8a.")
            }
            return
        }
        if (isInstalled(app)) {
            mainHandler.post { onComplete(true, null) }
            return
        }
        if (!installing.compareAndSet(false, true)) {
            mainHandler.post { onComplete(false, "Quá trình tải mô hình Sherpa-ONNX đang chạy.") }
            return
        }

        executor.execute {
            var connection: HttpURLConnection? = null
            val modelRoot = File(app.filesDir, MODEL_DIRECTORY)
            val staging = File(app.filesDir, "$MODEL_DIRECTORY.installing")
            val archive = File(app.cacheDir, ARCHIVE_NAME)
            try {
                staging.deleteRecursively()
                archive.delete()
                postProgress(onProgress, 0, "Đang tải Zipformer tiếng Việt INT8 (~60,2 MB)…")

                connection = (URL(ARCHIVE_URL).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 30_000
                    readTimeout = 180_000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "ScamShield-VN/4.26")
                    setRequestProperty("Accept", "application/octet-stream")
                }
                val code = connection.responseCode
                if (code !in 200..299) throw IOException("Máy chủ mô hình Sherpa-ONNX trả HTTP $code.")
                val expectedLength = connection.contentLengthLong
                if (expectedLength > MAX_ARCHIVE_BYTES) throw IOException("Gói mô hình Sherpa-ONNX vượt giới hạn dung lượng.")

                var downloaded = 0L
                connection.inputStream.use { input ->
                    BufferedOutputStream(FileOutputStream(archive)).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var lastProgress = -1
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            if (count == 0) continue
                            downloaded += count
                            if (downloaded > MAX_ARCHIVE_BYTES) throw IOException("Gói mô hình tải về vượt giới hạn dung lượng.")
                            output.write(buffer, 0, count)
                            val progress = (downloaded * 70L / EXPECTED_ARCHIVE_BYTES).toInt().coerceIn(0, 70)
                            if (progress != lastProgress) {
                                lastProgress = progress
                                postProgress(onProgress, progress, "Đang tải mô hình Sherpa-ONNX… " +
                                    (downloaded / (1024L * 1024L)) + " MB")
                            }
                        }
                    }
                }
                if (downloaded !in MIN_ARCHIVE_BYTES..MAX_ARCHIVE_BYTES) {
                    throw IOException("Gói mô hình Sherpa-ONNX tải về không đủ hoặc sai dung lượng.")
                }
                if (expectedLength > 0L && downloaded != expectedLength) {
                    throw IOException("Gói mô hình Sherpa-ONNX tải chưa hoàn tất. Vui lòng thử lại.")
                }
                if (downloaded != EXPECTED_ARCHIVE_BYTES) {
                    throw IOException("Kích thước gói mô hình không khớp phiên bản đã kiểm thử.")
                }

                postProgress(onProgress, 72, "Đang giải nén các tệp ONNX và tokens.txt…")
                extractModelArchive(archive, staging, onProgress)
                if (!hasValidModelFiles(staging)) throw IOException("Gói tải về thiếu encoder, decoder, joiner hoặc tokens.txt.")

                if (modelRoot.exists() && !modelRoot.deleteRecursively()) {
                    throw IOException("Không thể thay thế mô hình Sherpa-ONNX cũ.")
                }
                if (!staging.renameTo(modelRoot)) throw IOException("Không thể hoàn tất cài đặt mô hình Sherpa-ONNX.")
                archive.delete()
                postProgress(onProgress, 100, "Đã cài Zipformer tiếng Việt INT8 (~70 MB). Có thể nghe offline.")
                mainHandler.post { onComplete(true, null) }
            } catch (error: Exception) {
                staging.deleteRecursively()
                archive.delete()
                val message = error.localizedMessage?.takeIf { it.isNotBlank() }
                    ?: "Không thể tải hoặc cài mô hình Sherpa-ONNX."
                mainHandler.post { onComplete(false, message) }
            } finally {
                connection?.disconnect()
                installing.set(false)
            }
        }
    }

    private fun extractModelArchive(
        archive: File,
        outputDirectory: File,
        onProgress: (Int, String) -> Unit
    ) {
        if (!outputDirectory.mkdirs() && !outputDirectory.isDirectory) {
            throw IOException("Không thể tạo thư mục mô hình Sherpa-ONNX.")
        }
        val extracted = mutableSetOf<String>()
        val buffer = ByteArray(64 * 1024)
        TarArchiveInputStream(
            BZip2CompressorInputStream(BufferedInputStream(FileInputStream(archive)))
        ).use { tar ->
            var entry = tar.nextTarEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val name = entry.name.substringAfterLast('/')
                    if (name in requiredFiles && name !in extracted) {
                        if (entry.size <= 0L || entry.size > MAX_ENTRY_BYTES) {
                            throw IOException("Tệp mô hình không hợp lệ: " + name)
                        }
                        BufferedOutputStream(FileOutputStream(File(outputDirectory, name))).use { output ->
                            var copied = 0L
                            while (true) {
                                val count = tar.read(buffer)
                                if (count < 0) break
                                if (count == 0) continue
                                copied += count
                                if (copied > entry.size || copied > MAX_ENTRY_BYTES) {
                                    throw IOException("Tệp mô hình vượt kích thước khai báo: " + name)
                                }
                                output.write(buffer, 0, count)
                            }
                            if (copied != entry.size) throw IOException("Tệp mô hình bị thiếu dữ liệu: " + name)
                        }
                        extracted += name
                        postProgress(
                            onProgress,
                            72 + extracted.size * 23 / requiredFiles.size,
                            "Đã giải nén " + name + " (" + extracted.size + "/" + requiredFiles.size + ")…"
                        )
                    }
                }
                entry = tar.nextTarEntry
            }
        }
        if (extracted != requiredFiles) {
            throw IOException("Archive Sherpa-ONNX không chứa đủ bốn tệp mô hình cần thiết.")
        }
    }

    private fun hasValidModelFiles(directory: File): Boolean {
        fun valid(name: String, min: Long, max: Long): Boolean {
            val file = File(directory, name)
            return file.isFile && file.length() in min..max
        }
        return valid("encoder-epoch-12-avg-8.int8.onnx", 40L * 1024L * 1024L, 90L * 1024L * 1024L) &&
            valid("decoder-epoch-12-avg-8.onnx", 1L * 1024L * 1024L, 10L * 1024L * 1024L) &&
            valid("joiner-epoch-12-avg-8.int8.onnx", 100L * 1024L, 5L * 1024L * 1024L) &&
            valid("tokens.txt", 10L * 1024L, 500L * 1024L)
    }

    private fun postProgress(callback: (Int, String) -> Unit, progress: Int, message: String) {
        mainHandler.post { callback(progress, message) }
    }

    /** Delete old speech-recognition files after upgrading from Vosk/Whisper. */
    fun removeLegacySpeechModels(context: Context) {
        val app = context.applicationContext
        executor.execute {
            runCatching {
                File(app.filesDir, "vosk-model-small-vn-0.4").deleteRecursively()
                File(app.filesDir, "vosk-model-small-vn-0.4.installing").deleteRecursively()
                File(app.filesDir, "whisper").deleteRecursively()
            }
        }
    }
}
