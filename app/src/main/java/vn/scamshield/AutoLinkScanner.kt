package vn.scamshield

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Patterns
import org.json.JSONObject
import java.net.URI
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.LinkedHashMap

/**
 * Checks URLs visible in an explicitly enabled chat app.
 *
 * Only the extracted URL is sent to ScamShield's server. Message text, screenshots,
 * sender names and conversation history are never uploaded by this class.
 */
object AutoLinkScanner {
    private const val REQUEST_INTERVAL_MS = 60_000L
    private const val POLL_INTERVAL_MS = 12_000L
    private const val DEDUPE_TTL_MS = 6 * 60 * 60 * 1000L
    private const val MAX_PENDING_URLS = 40
    private const val MAX_POLLS = 2

    private data class PendingUrl(
        val context: Context,
        val packageName: String,
        val url: String,
        val fingerprint: String
    )

    private val handler = Handler(Looper.getMainLooper())
    private val lock = Any()
    private val pending = ArrayDeque<PendingUrl>()
    private val recent = LinkedHashMap<String, Long>()
    private var requestInFlight = false
    private var dispatchScheduled = false
    private var lastRequestAt = 0L
    private var warnedLogin = false
    private var warnedUnavailable = false

    private val sensitivePath = Regex(
        "(?i)(?:^|/)(?:reset|invite|invitation|verify|verification|auth|login|token|session|password|otp)(?:/|$)"
    )
    private val longPathToken = Regex("/[A-Za-z0-9_-]{40,}(?:/|$)")
    private val ipAddress = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")

    /** Called with text nodes from the active, user-visible chat window only. */
    fun inspectVisibleText(context: Context, packageName: String, visibleText: List<String>) {
        if (!AppChatMonitor.isVirusTotalLinkScanEnabled(context, packageName)) return

        if (Store.str(context, "token").isBlank()) {
            warnLoginOnce(context)
            return
        }

        val urls = visibleText.flatMap(::extractUrls).distinct().take(8)
        if (urls.isEmpty()) return

        val now = System.currentTimeMillis()
        synchronized(lock) {
            val iterator = recent.entries.iterator()
            while (iterator.hasNext()) {
                if (now - iterator.next().value > DEDUPE_TTL_MS) iterator.remove()
            }

            for (url in urls) {
                val fingerprint = sha256(url)
                if (recent.containsKey(fingerprint)) continue
                if (pending.size >= MAX_PENDING_URLS) break
                recent[fingerprint] = now
                pending.addLast(
                    PendingUrl(context.applicationContext, packageName, url, fingerprint)
                )
            }

            while (recent.size > 800) {
                val oldest = recent.entries.iterator()
                if (oldest.hasNext()) {
                    oldest.next()
                    oldest.remove()
                } else break
            }
        }
        scheduleNext()
    }

    private fun extractUrls(text: String): List<String> {
        val result = linkedSetOf<String>()
        val matcher = Patterns.WEB_URL.matcher(text)
        while (matcher.find()) {
            val start = matcher.start()
            if (start > 0 && text[start - 1] == '@') continue

            val rawCandidate = matcher.group().trim()
            val end = matcher.end()
            // Patterns.WEB_URL may stop before a query/fragment on some Android releases.
            // Detect the delimiter in the raw match and immediately after it before trimming.
            if (rawCandidate.contains('?') || rawCandidate.contains('#')) continue
            if (end < text.length && (text[end] == '?' || text[end] == '#')) continue
            val candidate = rawCandidate.trimEnd('.', ',', '!', '?', ';', ':', ')', ']', '}', '>', '"', '\'', '»')
            if (candidate.isBlank() || candidate.length > 2048) continue

            val normalized = when {
                candidate.startsWith("https://", ignoreCase = true) ||
                    candidate.startsWith("http://", ignoreCase = true) -> candidate
                else -> "https://" + candidate
            }

            val uri = runCatching { URI(normalized) }.getOrNull() ?: continue
            val host = uri.host?.lowercase() ?: continue
            val scheme = uri.scheme?.lowercase() ?: continue
            if (scheme != "http" && scheme != "https") continue
            if (uri.userInfo != null || host == "localhost" || host.endsWith(".local")) continue
            if (!host.contains('.') || host.startsWith('.') || host.endsWith('.')) continue
            if (ipAddress.matches(host)) continue

            // Query strings and fragments often carry session, invitation or reset tokens.
            // Skip them rather than exposing them to a third-party URL reputation service.
            if (!uri.rawQuery.isNullOrEmpty() || !uri.rawFragment.isNullOrEmpty()) continue
            if (sensitivePath.containsMatchIn(uri.rawPath.orEmpty())) continue
            if (longPathToken.containsMatchIn(uri.rawPath.orEmpty())) continue

            val safeUrl = runCatching { uri.normalize().toASCIIString() }.getOrNull() ?: continue
            result += safeUrl
        }
        return result.toList()
    }

    private fun scheduleNext() {
        val delay: Long
        synchronized(lock) {
            if (requestInFlight || dispatchScheduled || pending.isEmpty()) return
            dispatchScheduled = true
            delay = (REQUEST_INTERVAL_MS - (System.currentTimeMillis() - lastRequestAt))
                .coerceAtLeast(0L)
        }

        handler.postDelayed({
            val item = synchronized(lock) {
                dispatchScheduled = false
                if (requestInFlight || pending.isEmpty()) {
                    null
                } else {
                    requestInFlight = true
                    pending.removeFirst().also { lastRequestAt = System.currentTimeMillis() }
                }
            }
            if (item != null) checkUrl(item, 0)
        }, delay)
    }

    private fun checkUrl(item: PendingUrl, poll: Int) {
        if (!AppChatMonitor.isVirusTotalLinkScanEnabled(item.context, item.packageName)) {
            finishAndContinue()
            return
        }

        Api.call(
            item.context,
            "POST",
            "/api/security/url-check",
            JSONObject().put("url", item.url)
        ) { code, response ->
            if (!AppChatMonitor.isVirusTotalLinkScanEnabled(item.context, item.packageName)) {
                finishAndContinue()
                return@call
            }

            val status = response?.optString("status").orEmpty()
            if (code in 200..299 && status == "pending" && poll < MAX_POLLS) {
                handler.postDelayed({ checkUrl(item, poll + 1) }, POLL_INTERVAL_MS)
                return@call
            }

            if (code in 200..299 && response != null) {
                handleResult(item, response)
            } else {
                val detail = response?.optString("message").orEmpty().ifBlank { response?.optString("error").orEmpty() }
                handleUnavailable(item, detail, retryable = true)
            }
            finishAndContinue()
        }
    }

    private fun handleResult(item: PendingUrl, response: JSONObject) {
        val status = response.optString("status")
        val host = response.optString("host")
            .ifBlank { runCatching { URI(item.url).host.orEmpty() }.getOrDefault("") }
            .take(120)
        val malicious = response.optInt("malicious", 0).coerceAtLeast(0)
        val suspicious = response.optInt("suspicious", 0).coerceAtLeast(0)
        val appName = AppChatMonitor.appLabel(item.context, item.packageName) ?: "ứng dụng chat"

        when {
            status == "malicious" || malicious > 0 -> {
                val title = "🚨 VirusTotal phát hiện link độc hại"
                val detail = "Link trên " + appName + " dẫn tới " + host +
                    ". VirusTotal ghi nhận " + malicious + " công cụ đánh dấu độc hại và " +
                    suspicious + " công cụ đánh dấu đáng ngờ. Không mở link hoặc nhập thông tin."
                Alerter.fire(item.context, 2)
                Notifier.show(item.context, title, detail)
                Store.log(item.context, 2, title, detail)
            }
            status == "suspicious" || suspicious > 0 -> {
                val title = "⚠️ Link chat có dấu hiệu đáng ngờ"
                val detail = "Link trên " + appName + " dẫn tới " + host +
                    ". VirusTotal ghi nhận " + suspicious +
                    " công cụ đánh dấu đáng ngờ. Hãy xác minh người gửi và tên miền qua kênh chính thức."
                Alerter.fire(item.context, 1)
                Notifier.show(item.context, title, detail)
                Store.log(item.context, 1, title, detail)
            }
            status == "no_detection" -> {
                // No detections is not proof that a URL is safe; do not issue a green verdict.
                android.util.Log.i("ScamShieldUrlScan", "No VirusTotal detections for host=" + host)
            }
            status == "skipped_private" -> {
                android.util.Log.i("ScamShieldUrlScan", "Skipped sensitive URL in package=" + item.packageName)
            }
            status == "unknown" -> {
                handleUnavailable(item, "VirusTotal chưa có đủ dữ liệu để kết luận. Hãy xem link là chưa được xác minh.")
            }
            status == "pending" -> {
                handleUnavailable(item, "VirusTotal vẫn đang xử lý; ScamShield chưa có kết quả xác minh.")
            }
            status == "unavailable" || status == "rate_limited" || status == "unknown" -> {
                handleUnavailable(item, response.optString("message"), retryable = status == "unavailable" || status == "rate_limited")
            }
        }
    }

    private fun handleUnavailable(item: PendingUrl, message: String, retryable: Boolean = false) {
        if (retryable) synchronized(lock) { recent.remove(item.fingerprint) }
        val show = synchronized(lock) {
            if (warnedUnavailable) false else {
                warnedUnavailable = true
                true
            }
        }
        if (!show) return
        val detail = message.takeIf { it.isNotBlank() }
            ?: "VirusTotal chưa trả kết quả. Không xem link này là an toàn; hãy xác minh trước khi mở."
        Notifier.show(item.context, "Chưa xác minh được đường link", detail)
    }

    private fun warnLoginOnce(context: Context) {
        val show = synchronized(lock) {
            if (warnedLogin) false else {
                warnedLogin = true
                true
            }
        }
        if (show) {
            Notifier.show(
                context,
                "Cần đăng nhập để kiểm tra link",
                "Hãy đăng nhập ScamShield để gửi riêng URL đã trích xuất tới máy chủ kiểm tra VirusTotal."
            )
        }
    }

    private fun finishAndContinue() {
        synchronized(lock) { requestInFlight = false }
        scheduleNext()
    }

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
