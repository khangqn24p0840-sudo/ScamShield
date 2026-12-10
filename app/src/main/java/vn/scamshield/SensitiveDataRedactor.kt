package vn.scamshield

import org.json.JSONArray
import org.json.JSONObject

/**
 * Client-side best-effort redaction used immediately before any conversation payload
 * is sent to the ScamShield server. Original messages remain local to the device.
 */
object SensitiveDataRedactor {
    private val otp = Regex(
        """(?i)\b(otp|mã\s*(?:xác\s*thực|xác\s*minh|bảo\s*mật)|verification\s*code)\b\s*(?:là\s*)?[:：=#-]?\s*\d{4,8}\b"""
    )
    private val password = Regex(
        """(?i)\b(mật\s*khẩu|password|passcode|mã\s*pin|pin|cvv|cvc|security\s*code)\b\s*(?:là\s*|[:：=]\s*)[^\s,;]{3,}"""
    )
    private val bearerOrToken = Regex(
        """(?i)\b(bearer|access[_ -]?token|refresh[_ -]?token|api[_ -]?key|secret[_ -]?key|private[_ -]?key)\b\s*(?:[:=]\s*|\s+)[A-Za-z0-9._~+/=-]{8,}"""
    )
    private val email = Regex(
        """(?i)\b[A-Z0-9._%+-]+@[A-Z0-9.-]+\.[A-Z]{2,}\b"""
    )
    private val phone = Regex(
        """(?<!\d)(?:\+?84|0)(?:[\s().-]*\d){8,10}(?!\d)"""
    )
    private val identityNumber = Regex(
        """(?i)(CCCD|CMND|căn\s*cước(?:\s*công\s*dân)?|số\s*định\s*danh(?:\s*cá\s*nhân)?)\s*(?:là\s*)?[:：=]?\s*\d[\d .-]{7,17}\d"""
    )
    private val bankAccount = Regex(
        """(?i)(số\s*tài\s*khoản|STK|tài\s*khoản\s*ngân\s*hàng|account\s*number)\s*(?:là\s*)?[:：=]?\s*\d[\d -]{5,22}\d"""
    )
    private val cardNumber = Regex(
        """(?<!\d)(?:\d[ -]?){12,18}\d(?!\d)"""
    )
    private val spacedLongDigits = Regex(
        """(?<!\d)\d{3,4}(?:[ -]\d{3,4}){2,4}(?!\d)"""
    )
    private val iban = Regex(
        """(?i)\b[A-Z]{2}\d{2}(?:\s?[A-Z0-9]){11,30}\b"""
    )
    private val longDigits = Regex(
        """(?<!\d)\d{9,19}(?!\d)"""
    )
    private val credentialUrlParameter = Regex(
        """(?i)([?&](?:access_?token|refresh_?token|auth|authorization|code|api_?key|token|session|signature|phone|email)=)[^&#\s]+"""
    )
    private val accountHolder = Regex(
        """(?i)((?:họ\s*và\s*tên|họ\s*tên|tên\s*chủ\s*tài\s*khoản|chủ\s*tài\s*khoản|người\s*thụ\s*hưởng|tên\s*người\s*nhận|tên\s*tài\s*khoản|tên\s*đăng\s*nhập|account\s*holder|beneficiary|full\s*name|recipient\s*name|username)\s*(?:là\s*|[:：=]\s*))[^
,;]{2,80}"""
    )
    private val address = Regex(
        """(?i)((?:địa\s*chỉ(?:\s*nhận\s*hàng)?|nơi\s*ở|số\s*nhà)\s*(?:là\s*|[:：=]\s*|\s+))[^\n]{5,120}"""
    )
    private val birthDate = Regex(
        """(?i)(ngày\s*sinh|sinh\s*ngày|date\s*of\s*birth|dob)\s*(?:là\s*|[:：=]\s*)\d{1,2}[/-]\d{1,2}[/-]\d{2,4}"""
    )
    private val passport = Regex(
        """(?i)(hộ\s*chiếu|passport)\s*(?:là\s*|[:：=]\s*)[A-Z0-9]{6,12}"""
    )
    private val sensitiveUrlKeys = setOf(
        "token", "access_token", "accesstoken", "refresh_token", "refreshtoken",
        "auth", "authorization", "code", "otp", "session", "signature",
        "api_key", "apikey", "secret", "phone", "phone_number", "mobile",
        "mobile_number", "msisdn", "email", "email_address", "user_email",
        "cccd", "cmnd", "citizen_id", "citizenid", "national_id", "nationalid",
        "government_id", "id_number", "account", "account_id", "account_number",
        "accountno", "card", "card_number", "cardno", "iban", "dob", "birthdate",
        "birth_date"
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
        text = birthDate.replace(text) { it.groupValues[1] + ": [đã ẩn]" }
        text = passport.replace(text) { it.groupValues[1] + ": [đã ẩn]" }
        text = credentialUrlParameter.replace(text) { it.groupValues[1] + "[đã ẩn]" }
        text = email.replace(text, "[email đã ẩn]")
        text = phone.replace(text, "[số điện thoại đã ẩn]")
        text = iban.replace(text, "[IBAN đã ẩn]")
        text = cardNumber.replace(text, "[dãy số thẻ đã ẩn]")
        text = spacedLongDigits.replace(text, "[dãy số đã ẩn]")
        text = longDigits.replace(text, "[dãy số đã ẩn]")
        return text
    }

    /**
     * URLs carrying likely credentials or personal identifiers are skipped rather than edited:
     * removing query parameters could change the resource being scanned.
     */
    fun hasSensitiveUrlParameters(url: String): Boolean {
        val query = listOf(
            url.substringAfter('?', "").substringBefore('#'),
            url.substringAfter('#', "")
        ).filter { it.isNotBlank() }.joinToString("&")
        if (query.isBlank()) return false
        return query.split('&').any { part ->
            val key = part.substringBefore('=').lowercase().replace("%5f", "_")
            val value = part.substringAfter('=', "")
            val decodedValue = runCatching {
                java.net.URLDecoder.decode(value, "UTF-8")
            }.getOrDefault(value)
            key in sensitiveUrlKeys ||
                email.containsMatchIn(decodedValue) ||
                phone.containsMatchIn(decodedValue) ||
                longDigits.containsMatchIn(decodedValue) ||
                spacedLongDigits.containsMatchIn(decodedValue) ||
                cardNumber.containsMatchIn(decodedValue)
        }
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
