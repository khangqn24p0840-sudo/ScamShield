package vn.scamshield

import android.content.Context
import android.os.Handler
import android.os.Looper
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
import java.util.zip.ZipInputStream

/**
 * Installs the Vietnamese Vosk model into app-private storage.
 *
 * The model is downloaded once during setup. All speech recognition after installation
 * runs locally and does not require network access.
 */
object VoskModelManager {
    private const val MODEL_NAME = "vosk-model-small-vn-0.4"
    private const val MODEL_URL = "https://alphacephei.com/vosk/models/vosk-model-small-vn-0.4.zip"
    private const val MAX_ARCHIVE_BYTES = 100L * 1024L * 1024L
    private const val MAX_UNPACKED_BYTES = 220L * 1024L * 1024L

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ScamShield-VoskModelInstall").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val installing = AtomicBoolean(false)

    fun modelDirectory(context: Context): File =
        File(context.applicationContext.filesDir, MODEL_NAME)

    fun isInstalled(context: Context): Boolean {
        val root = modelDirectory(context)
        return File(root, "am/final.mdl").isFile &&
            File(root, "conf/model.conf").isFile &&
            File(root, "graph").isDirectory
    }

    fun isDownloading(): Boolean = installing.get()

    /**
     * Downloads and unpacks the official ~32 MB small Vietnamese model.
     * Progress and completion callbacks are always invoked on the main thread.
     */
    fun install(
        context: Context,
        onProgress: (Int, String) -> Unit,
        onComplete: (Boolean, String?) -> Unit
    ) {
        val app = context.applicationContext
        if (isInstalled(app)) {
            mainHandler.post { onComplete(true, null) }
            return
        }
        if (!installing.compareAndSet(false, true)) {
            mainHandler.post { onComplete(false, "Quá trình tải mô hình đang chạy.") }
            return
        }

        executor.execute {
            val archive = File(app.cacheDir, "$MODEL_NAME.zip.part")
            val staging = File(app.filesDir, "$MODEL_NAME.installing")
            var connection: HttpURLConnection? = null
            try {
                archive.delete()
                staging.deleteRecursively()
                staging.mkdirs()

                postProgress(onProgress, 0, "Đang tải mô hình tiếng Việt (~34 MB)…")
                connection = (URL(MODEL_URL).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 20_000
                    readTimeout = 60_000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "ScamShield-VN/4.23")
                }
                val responseCode = connection.responseCode
                if (responseCode !in 200..299) {
                    throw IOException("Máy chủ mô hình trả HTTP $responseCode.")
                }

                val expectedLength = connection.contentLengthLong
                if (expectedLength > MAX_ARCHIVE_BYTES) {
                    throw IOException("Tệp mô hình vượt giới hạn dung lượng an toàn.")
                }

                var downloaded = 0L
                connection.inputStream.use { input ->
                    BufferedOutputStream(FileOutputStream(archive)).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var count: Int
                        var lastProgress = -1
                        while (input.read(buffer).also { count = it } >= 0) {
                            if (count == 0) continue
                            downloaded += count
                            if (downloaded > MAX_ARCHIVE_BYTES) {
                                throw IOException("Tệp tải về vượt giới hạn dung lượng an toàn.")
                            }
                            output.write(buffer, 0, count)
                            val progress = if (expectedLength > 0L) {
                                (downloaded * 68L / expectedLength).toInt().coerceIn(0, 68)
                            } else {
                                0
                            }
                            if (progress != lastProgress) {
                                lastProgress = progress
                                postProgress(onProgress, progress, "Đang tải mô hình tiếng Việt…")
                            }
                        }
                    }
                }
                if (archive.length() < 1024L * 1024L) {
                    throw IOException("Tệp mô hình tải về không hợp lệ hoặc bị gián đoạn.")
                }

                postProgress(onProgress, 70, "Đang giải nén mô hình…")
                var unpackedBytes = 0L
                ZipInputStream(BufferedInputStream(FileInputStream(archive))).use { zip ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        val normalizedName = entry.name.replace('\\\\', '/').removePrefix("./")
                        val parts = normalizedName.split('/').filter { it.isNotEmpty() }
                        if (parts.isEmpty() || parts.any { it == "." || it == ".." }) {
                            throw IOException("Gói mô hình chứa đường dẫn không hợp lệ.")
                        }
                        val relativeParts = if (parts.first() == MODEL_NAME) parts.drop(1) else parts
                        if (relativeParts.isEmpty()) {
                            zip.closeEntry()
                            continue
                        }

                        val target = File(staging, relativeParts.joinToString(File.separator))
                        val canonicalRoot = staging.canonicalFile
                        val canonicalTarget = target.canonicalFile
                        if (!canonicalTarget.path.startsWith(canonicalRoot.path + File.separator)) {
                            throw IOException("Gói mô hình chứa đường dẫn thoát khỏi thư mục cài đặt.")
                        }

                        if (entry.isDirectory) {
                            target.mkdirs()
                        } else {
                            target.parentFile?.mkdirs()
                            BufferedOutputStream(FileOutputStream(target)).use { output ->
                                while (true) {
                                    val count = zip.read(buffer)
                                    if (count < 0) break
                                    unpackedBytes += count
                                    if (unpackedBytes > MAX_UNPACKED_BYTES) {
                                        throw IOException("Mô hình giải nén vượt giới hạn dung lượng an toàn.")
                                    }
                                    output.write(buffer, 0, count)
                                }
                            }
                        }
                        zip.closeEntry()
                    }
                }

                if (!File(staging, "am/final.mdl").isFile ||
                    !File(staging, "conf/model.conf").isFile ||
                    !File(staging, "graph").isDirectory
                ) {
                    throw IOException("Gói tải về thiếu tệp mô hình Vosk cần thiết.")
                }

                val destination = modelDirectory(app)
                if (destination.exists() && !destination.deleteRecursively()) {
                    throw IOException("Không thể thay thế mô hình Vosk cũ.")
                }
                if (!staging.renameTo(destination)) {
                    throw IOException("Không thể hoàn tất cài đặt mô hình Vosk.")
                }

                archive.delete()
                postProgress(onProgress, 100, "Đã cài mô hình tiếng Việt. Nhận dạng có thể chạy offline.")
                mainHandler.post { onComplete(true, null) }
            } catch (error: Exception) {
                archive.delete()
                staging.deleteRecursively()
                val message = error.localizedMessage?.takeIf { it.isNotBlank() }
                    ?: "Không thể tải hoặc cài mô hình Vosk."
                mainHandler.post { onComplete(false, message) }
            } finally {
                connection?.disconnect()
                installing.set(false)
            }
        }
    }

    private fun postProgress(callback: (Int, String) -> Unit, progress: Int, message: String) {
        mainHandler.post { callback(progress, message) }
    }
}
