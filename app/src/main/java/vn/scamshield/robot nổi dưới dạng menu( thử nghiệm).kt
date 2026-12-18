package vn.scamshield

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.util.Base64
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

internal enum class FloatingRobotAction {
    QUICK_MESSAGE,
    IMAGE,
    URL
}

internal data class FloatingRobotOutcome(
    val title: String,
    val details: String,
    val riskLevel: Int,
    val shortStatus: String
)

/**
 * Phân tích đúng một bitmap lấy từ MediaProjection sau thao tác của người dùng.
 * Tin nhắn chỉ OCR/chấm điểm cục bộ. Ảnh chỉ gửi lên API khi bấm nút Ảnh.
 * URL chỉ gửi lên VirusTotal nếu tùy chọn riêng của người dùng đã bật.
 */
internal object FloatingRobotAnalysis {
    private const val MAX_URLS = 3
    private const val MAX_UPLOAD_BYTES = 4_600_000

    fun run(context: Context, action: FloatingRobotAction, screenshot: Bitmap): FloatingRobotOutcome {
        return when (action) {
            FloatingRobotAction.QUICK_MESSAGE -> analyzeMessageScreenshot(screenshot)
            FloatingRobotAction.IMAGE -> analyzeImageScreenshot(context, screenshot)
            FloatingRobotAction.URL -> analyzeUrlScreenshot(context, screenshot)
        }
    }

    private fun analyzeMessageScreenshot(bitmap: Bitmap): FloatingRobotOutcome {
        // Cùng quy trình với chấm tin nhắn thật (SMS / chat): chỉ lấy nội dung tin ĐẾN, bỏ nhãn giao diện,
        // rồi chấm bằng ScamDetector.analyzeConversation và dùng đúng lời cảnh báo của ScamWarningCopy.
        val text = incomingMessageText(recognize(bitmap))
        if (text.isBlank()) {
            return FloatingRobotOutcome(
                "Không tìm thấy nội dung tin nhắn",
                "Ảnh chụp không có văn bản đủ rõ để nhận dạng. Hãy đưa tin nhắn vào giữa màn hình rồi thử lại.",
                0,
                "Chưa nhận dạng được chữ"
            )
        }

        // Xử lý hoàn toàn tại máy: không gửi ảnh hoặc nội dung OCR lên máy chủ.
        val result = ScamDetector.analyzeConversation(text)
        if (result.level < 1) {
            return FloatingRobotOutcome(
                "ScamShield: chưa thấy dấu hiệu nổi bật",
                "Chưa thấy dấu hiệu lừa đảo rõ ràng trong tin nhắn đang hiển thị. Kết quả thấp không đồng nghĩa chắc chắn an toàn.",
                0,
                "Đã phân tích tin nhắn"
            )
        }

        val warning = ScamWarningCopy.fromReasons(result.reasons)
        // Không hiển thị điểm số hay phần trăm TFLite, giống cảnh báo tin nhắn.
        val signs = result.reasons
            .filterNot { it.contains("TFLite", ignoreCase = true) || it.contains("Mô hình học máy") }
            .take(3)
        val details = buildString {
            append(warning.message)
            if (signs.isNotEmpty()) {
                append("\nDấu hiệu: ").append(signs.joinToString("; "))
            }
        }.take(1_000)
        return FloatingRobotOutcome(warning.title, details, result.level, "Đã phân tích tin nhắn")
    }

    private fun analyzeImageScreenshot(context: Context, bitmap: Bitmap): FloatingRobotOutcome {
        if (Store.str(context, "token").isBlank()) {
            return FloatingRobotOutcome(
                "Cần đăng nhập để phân tích ảnh",
                "Ảnh chụp chưa được gửi đi. Hãy đăng nhập ScamShield rồi bấm lại chức năng Phân tích ảnh.",
                0,
                "Cần đăng nhập để phân tích ảnh"
            )
        }

        val bytes = encodeJpeg(bitmap)
        val payload = JSONObject()
            .put("mime", "image/jpeg")
            .put("data", Base64.encodeToString(bytes, Base64.NO_WRAP))
        val (code, response) = Api.callBlocking(context, "POST", "/api/analyze/media", payload)
        val details = fmtMedia(code, response)
        val score = response?.optInt("scam_score", -1) ?: -1
        val verdict = response?.optString("scam_verdict").orEmpty()
        val fakeVerdict = response?.optString("fake_verdict").orEmpty()
        val level = when {
            code !in 200..299 || response == null -> 1
            verdict == "likely_scam" || score >= 70 -> 2
            verdict == "suspicious" || score in 35..69 || fakeVerdict == "likely_fake" -> 1
            response.has("scam_score") && !response.optBoolean("ai", false) -> 1
            else -> 0
        }
        val title = when (level) {
            2 -> "ScamShield: ảnh có nguy cơ lừa đảo cao"
            1 -> "ScamShield: ảnh chưa thể xác minh an toàn"
            else -> "ScamShield: kết quả phân tích ảnh"
        }
        return FloatingRobotOutcome(title, details.take(1_200), level, "Đã phân tích ảnh chụp")
    }

    private fun analyzeUrlScreenshot(context: Context, bitmap: Bitmap): FloatingRobotOutcome {
        val text = recognizeText(bitmap).trim()
        val pattern = Regex("""(?i)\b(?:https?://|www\.)[^\s<>{}\[\]"']+""")
        val urls = pattern.findAll(text)
            .map { it.value.trim().trimEnd('.', ',', ';', ':', '!', '?', ')', ']', '}') }
            .filter { it.length in 8..2_048 }
            .map { raw -> if (raw.startsWith("www.", true)) "https://" + raw else raw }
            .distinctBy { it.lowercase() }
            .take(MAX_URLS)
            .toList()

        if (urls.isEmpty()) {
            return FloatingRobotOutcome(
                "Không tìm thấy URL trong ảnh",
                "ScamShield không nhận dạng được đường dẫn http(s):// hoặc www. trong ảnh chụp. OCR có thể bỏ sót URL nhỏ, bị che hoặc xuống dòng.",
                0,
                "Không tìm thấy URL"
            )
        }

        val hasToken = Store.str(context, "token").isNotBlank()
        val uploadEnabled = UrlThreatMonitor.isEnabled(context) && hasToken
        var highestLevel = 0
        val report = StringBuilder()
        report.append("Đã nhận dạng ").append(urls.size).append(" URL. ScamShield không mở bất kỳ liên kết nào.\n")

        urls.forEachIndexed { index, url ->
            val local = runCatching { linkCheck(url) }.getOrNull()
            val localScore = local?.score ?: 0
            var level = when {
                localScore >= 70 -> 2
                localScore >= 45 -> 1
                else -> 0
            }
            val host = runCatching {
                val parsed = Uri.parse(url)
                parsed.host?.take(100) ?: url.substringAfter("://").substringBefore('/').take(100)
            }.getOrDefault("đường dẫn")
            report.append("\n").append(index + 1).append(". ").append(host)
            report.append("\n   Heuristic trên máy: ").append(localScore).append("/100")
            if (!local?.reasons.isNullOrEmpty()) {
                report.append("\n   ").append(local!!.reasons.take(3).joinToString("; "))
            }

            if (uploadEnabled) {
                val (code, response) = Api.callBlocking(
                    context,
                    "POST",
                    "/api/scan/url",
                    // Không gửi query/fragment có thể chứa mã phiên hoặc dữ liệu riêng tư.
                    JSONObject().put("url", Uri.parse(url).buildUpon().clearQuery().fragment(null).build().toString())
                )
                if (code in 200..299 && response != null) {
                    val verdict = response.optString("verdict")
                    val malicious = response.optInt("malicious", 0).coerceAtLeast(0)
                    val suspicious = response.optInt("suspicious", 0).coerceAtLeast(0)
                    when {
                        verdict == "malicious" || malicious > 0 -> {
                            level = 2
                            report.append("\n   VirusTotal: phát hiện ").append(malicious)
                                .append(" nguồn độc hại, ").append(suspicious).append(" nguồn nghi ngờ.")
                        }
                        verdict == "suspicious" || suspicious > 0 -> {
                            level = maxOf(level, 1)
                            report.append("\n   VirusTotal: ").append(suspicious).append(" nguồn nghi ngờ.")
                        }
                        verdict == "pending" -> {
                            report.append("\n   VirusTotal: yêu cầu đang chờ kết quả; chưa thể kết luận.")
                        }
                        else -> report.append("\n   VirusTotal: chưa ghi nhận phát hiện trong kết quả trả về.")
                    }
                } else {
                    level = maxOf(level, 1)
                    report.append("\n   VirusTotal: hiện chưa truy vấn được (HTTP ").append(code).append(").")
                }
            }
            highestLevel = maxOf(highestLevel, level)
        }

        if (!UrlThreatMonitor.isEnabled(context)) {
            report.append("\n\nChỉ phân tích dấu hiệu trên thiết bị. Chưa gửi URL đến VirusTotal vì bạn chưa bật tùy chọn đồng ý riêng.")
        } else if (!hasToken) {
            report.append("\n\nChỉ phân tích dấu hiệu trên thiết bị. Muốn dùng VirusTotal cần đăng nhập ScamShield.")
        }
        val title = when (highestLevel) {
            2 -> "ScamShield: phát hiện URL nguy hiểm"
            1 -> "ScamShield: URL cần thận trọng"
            else -> "ScamShield: kết quả kiểm tra URL"
        }
        return FloatingRobotOutcome(title, report.toString().take(1_400), highestLevel, "Đã kiểm tra URL")
    }

    private class OcrBlock(val text: String, val left: Int, val top: Int, val right: Int, val bottom: Int)

    private class OcrResult(val fullText: String, val blocks: List<OcrBlock>, val width: Int, val height: Int)

    private fun recognize(bitmap: Bitmap): OcrResult {
        val source = scaledBitmap(bitmap, 1_800)
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        return try {
            val task = recognizer.process(InputImage.fromBitmap(source, 0))
            val recognized = Tasks.await(task, 25, TimeUnit.SECONDS)
            val blocks = recognized.textBlocks.mapNotNull { block ->
                val box = block.boundingBox ?: return@mapNotNull null
                val value = block.text.trim()
                if (value.isEmpty()) null else OcrBlock(value, box.left, box.top, box.right, box.bottom)
            }
            OcrResult(recognized.text, blocks, source.width, source.height)
        } finally {
            recognizer.close()
            if (source !== bitmap) source.recycle()
        }
    }

    private fun recognizeText(bitmap: Bitmap): String = recognize(bitmap).fullText

    /**
     * Lọc văn bản OCR giống luồng chat: bỏ thanh trạng thái, nhãn giao diện và tin do chính người dùng gửi
     * (bong bóng căn phải). Nếu lọc xong không còn gì thì dùng lại toàn bộ chữ để không bỏ sót.
     */
    private fun incomingMessageText(ocr: OcrResult): String {
        val width = ocr.width.toFloat()
        val height = ocr.height.toFloat()
        val usable = ocr.blocks
            .filter { it.bottom > height * 0.05f && !MonitorStore.isScreenUiArtifact(it.text) }
            .sortedBy { it.top }
        val incoming = usable.filterNot { it.left >= width * 0.25f && it.right >= width * 0.82f }
        val chosen = if (incoming.isNotEmpty()) incoming else usable
        val joined = chosen.joinToString("\n") { it.text }.trim()
        return joined.ifBlank { ocr.fullText.trim() }.take(8_000)
    }

    private fun scaledBitmap(source: Bitmap, maxSide: Int): Bitmap {
        val longest = maxOf(source.width, source.height)
        if (longest <= maxSide) return source
        val scale = maxSide.toFloat() / longest.toFloat()
        return Bitmap.createScaledBitmap(
            source,
            maxOf(1, (source.width * scale).toInt()),
            maxOf(1, (source.height * scale).toInt()),
            true
        )
    }

    private fun encodeJpeg(source: Bitmap): ByteArray {
        val scaled = scaledBitmap(source, 1_440)
        try {
            val output = ByteArrayOutputStream()
            var quality = 84
            var bytes: ByteArray
            do {
                output.reset()
                scaled.compress(Bitmap.CompressFormat.JPEG, quality, output)
                bytes = output.toByteArray()
                quality -= 8
            } while (bytes.size > MAX_UPLOAD_BYTES && quality >= 52)
            if (bytes.isEmpty() || bytes.size > MAX_UPLOAD_BYTES) {
                throw IllegalArgumentException("Ảnh chụp vượt giới hạn 4,6 MB sau khi nén.")
            }
            return bytes
        } finally {
            if (scaled !== source) scaled.recycle()
        }
    }
}
