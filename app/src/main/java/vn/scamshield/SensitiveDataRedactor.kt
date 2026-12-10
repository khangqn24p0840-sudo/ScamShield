package vn.scamshield

import org.json.JSONArray
import org.json.JSONObject

/**
 * Client-side best-effort redaction used immediately before any conversation payload
 * is sent to the ScamShield server. Original messages remain local to the device.
 */
object SensitiveDataRedactor {
    private val otp = Regex(
        """(?i)\\b(otp|mã\\s*(?:xác\\s*thực|xác\\s*minh|bảo\\s*mật)|verification\\s*code)\\b\\s*(?:là\\s*)?[:：=#-]?\\s*\\d{4,8}\\b"""
    )
    private val password = Regex(
        """(?i)\\b(mật\\s*khẩu|password|passcode|mã\\s*pin|pin)\\s*(?:là\\s*)?[:：=]\\s*[^\\s,;]{3,}"""
    )
    private val bearerOrToken = Regex(
        """(?i)\\b(bearer|access[_ -]?token|refresh[_ -]?token|api[_ -]?key|secret[_ -]?key|private[_ -]?key)\\b\\s*[:=]\\s*[A-Za-z0-9._~+/=-]{8,}"""
    )
    private val email = Regex(
        """(?i)\\b[A-Z0-9._%+-]+@[A-Z0-9.-]+\\.[A-Z]{2,}\\b"""
    )
    private val phone = Regex(
        """(?<!\\d)(?:\\+?84|0)(?:[\\s().-]*\\d){8,10}(?!\\d)"""
    )
    private val identityNumber = Regex(
        """(?i)(CCCD|CMND|căn\\s*cước(?:\\s*công\\s*dân)?|số\\s*định\\s*danh(?:\\s*cá\\s*nhân)?)\\s*(?:là\\s*)?[:：=]?\\s*\\d[\\d .-]{7,17}\\d"""
    )
    private val bankAccount = Regex(
        """(?i)(số\\s*tài\\s*khoản|STK|tài\\s*khoản\\s*ngân\\s*hàng|account\\s*number)\\s*(?:là\\s*)?[:：=]?\\s*\\d[\\d -]{5,22}\\d"""
    )
    private val cardNumber = Regex(
        """(?<!\\d)(?:\\d[ -]?){12,18}\\d(?!\\d)"""
    )
    private val iban = Regex(
        """(?i)\\b[A-Z]{2}\\d{2}(?:\\s?[A-Z0-9]){11,30}\\b"""
    )
    private val longDigits = Regex(
        """(?<!\\d)\\d{9,19}(?!\\d)"""
    )
    private val credentialUrlParameter = Regex(
        """(?i)([?&](?:access_?token|refresh_?token|auth|authorization|code|api_?key|token|session|signature|phone|email)=)[^&#\\s]+"""
    )
    private val accountHolder = Regex(
        """(?i)((?:họ\\s*và\\s*tên|họ\\s*tên|tên\\s*chủ\\s*tài\\s*khoản|chủ\\s*tài\\s*khoản|người\\s*thụ\\s*hưởng|tên\\s*người\\s*nhận)\\s*(?:là\\s*|[:：=]\\s*))[^\\n,;]{2,80}"""
    )
    private val address = Regex(
        """(?i)((?:địa\\s*chỉ(?:\\s*nhận\\s*hàng)?|nơi\\s*ở|số\\s*nhà)\\s*(?:là\\s*|[:：=]\\s*))[^\\n,;]{5,120}"""
    )

    fun redact(input: String): String {
        var text = input
        text = otp.replace(text) { it.groupValues[1] + " [đã ẩn]" }
        text = password.replace(text) { it.groupValues[1] + ": [đã ẩn]" }
        text = bearerOrToken.replace(text) { it.groupValues[1] + ": [đã ẩn]" }
        text = identityNumber.replace(text) { it.groupValues[1] + ": [đã ẩn]" }
        text = bankAccount.replace(text) { it.groupValues[1] + ": [đã ẩn]" }
        text = accountHolder.replace(text) { it.groupValues[1] + "[đã ẩn]" }
        text = address.replace(text) { it.groupValues[1] + "[đã ẩn]" }
        text = credentialUrlParameter.replace(text) { it.groupValues[1] + "[đã ẩn]" }
        text = email.replace(text, "[email đã ẩn]")
        text = phone.replace(text, "[số điện thoại đã ẩn]")
        text = iban.replace(text, "[IBAN đã ẩn]")
        text = cardNumber.replace(text, "[dãy số thẻ đã ẩn]")
        text = longDigits.replace(text, "[dãy số đã ẩn]")
        return text
    }

    /** Scrub strings recursively so remembered AI summaries cannot re-send PII. */
    fun redactJsonObject(input: JSONObject): JSONObject {
        val output = JSONObject()
        val keys = input.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            output.put(key, redactJsonValue(input.opt(key)))
        }
        return output
    }

    private fun redactJsonArray(input: JSONArray): JSONArray {
        val output = JSONArray()
        for (index in 0 until input.length()) {
            output.put(redactJsonValue(input.opt(index)))
        }
        return output
    }

    private fun redactJsonValue(value: Any?): Any? = when (value) {
        is String -> redact(value)
        is JSONObject -> redactJsonObject(value)
        is JSONArray -> redactJsonArray(value)
        else -> value
    }
}
