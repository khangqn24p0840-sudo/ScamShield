package vn.scamshield

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.ContactsContract
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale

internal data class SenderReputation(
    val key: String,
    val displayName: String,
    val suspiciousCount: Int,
    val decision: String,
    val shouldAsk: Boolean
)

/** Policy kept pure so threshold and trust behavior can be unit-tested without Android storage. */
internal object SenderTrustPolicy {
    fun shouldAsk(suspiciousCount: Int, decision: String): Boolean =
        suspiciousCount >= 2 && decision == SenderTrustStore.UNDECIDED

    /**
     * "Tin tưởng" only suppresses repeated low-level noise.
     * A red alert or explicit high-confidence evidence always remains visible.
     */
    fun shouldSuppressTrustedWarning(level: Int, reasons: List<String>, decision: String): Boolean {
        if (decision != SenderTrustStore.TRUSTED) return false
        if (level >= 2) return false
        val strongEvidence = setOf(
            "Giả danh cơ quan chức năng kèm yêu cầu hành động đáng ngờ",
            "Giả mạo cảnh báo ngân hàng kèm liên kết xác minh",
            "Yêu cầu gửi / cung cấp mã OTP",
            "Yêu cầu đọc lại / chuyển tiếp dãy số có thể là mã xác thực",
            "Thông báo phạt nguội kèm liên kết tra cứu / thanh toán cần xác minh",
            "Yêu cầu xác minh thông tin nhạy cảm qua liên kết giả danh dịch vụ công"
        )
        return reasons.none { it in strongEvidence }
    }
}

/**
 * Persistent on-device sender reputation.
 * Only a salted-by-app SHA-256 key and message fingerprints are used for identity matching;
 * the visible sender label is kept locally so future warnings can name the sender.
 * No sender profile or message text is uploaded to the server.
 */
object SenderTrustStore {
    const val UNDECIDED = "UNDECIDED"
    const val TRUSTED = "TRUSTED"
    const val UNTRUSTED = "UNTRUSTED"

    private const val PREFS = "scamshield_sender_reputation_v1"
    private const val PROFILE_PREFIX = "sender_"
    private const val MAX_EVENT_FINGERPRINTS = 48
    private const val MAX_DISPLAY_NAME = 96
    private val lock = Any()

    /**
     * senderIdentity should be a stable phone/person key when available.
     * Name-only identities are scoped to the conversation to avoid merging two people
     * who happen to use the same display name.
     */
    internal fun recordSuspicious(
        context: Context,
        packageName: String,
        conversationKey: String,
        senderIdentity: String,
        displayName: String,
        eventFingerprint: String
    ): SenderReputation? {
        val identity = senderIdentity.trim().take(256)
        val name = displayName.trim().take(MAX_DISPLAY_NAME)
        if (identity.isBlank() || name.isBlank()) return null
        if (normalize(name) in setOf("nguoi gui", "ban", "you")) return null

        val identityScope = when {
            identity.startsWith("phone:", ignoreCase = true) ->
                "phone|" + Store.digits(identity.substringAfter(':'))
            identity.startsWith("person:", ignoreCase = true) ->
                packageName.trim().lowercase(Locale.ROOT) + "|person|" + identity.substringAfter(':')
            else ->
                packageName.trim().lowercase(Locale.ROOT) + "|thread|" +
                    normalize(conversationKey) + "|name|" + normalize(identity.removePrefix("name:"))
        }
        if (identityScope.isBlank() || identityScope.endsWith("|")) return null

        val key = sha256("scamshield-sender|$identityScope")
        val eventId = sha256(eventFingerprint.take(2_000))
        synchronized(lock) {
            val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val profileKey = PROFILE_PREFIX + key
            val json = runCatching { JSONObject(prefs.getString(profileKey, "{}") ?: "{}") }
                .getOrElse { JSONObject() }
            val oldEvents = json.optJSONArray("events") ?: JSONArray()
            val alreadyRecorded = (0 until oldEvents.length()).any { oldEvents.optString(it) == eventId }
            if (alreadyRecorded) {
                return snapshot(key, json, name)
            }

            val nextEvents = JSONArray()
            val start = (oldEvents.length() - (MAX_EVENT_FINGERPRINTS - 1)).coerceAtLeast(0)
            for (i in start until oldEvents.length()) nextEvents.put(oldEvents.get(i))
            nextEvents.put(eventId)

            val count = (json.optInt("suspicious_count", 0) + 1).coerceAtMost(9_999)
            val decision = json.optString("decision", UNDECIDED).takeIf {
                it == TRUSTED || it == UNTRUSTED
            } ?: UNDECIDED

            json.put("display_name", name)
                .put("suspicious_count", count)
                .put("decision", decision)
                .put("events", nextEvents)
                .put("last_seen_at", System.currentTimeMillis())

            prefs.edit().putString(profileKey, json.toString()).apply()
            return SenderReputation(
                key = key,
                displayName = name,
                suspiciousCount = count,
                decision = decision,
                shouldAsk = SenderTrustPolicy.shouldAsk(count, decision)
            )
        }
    }

    /** Read an existing profile without counting this message as another suspicious event. */
    internal fun findProfile(
        context: Context,
        packageName: String,
        conversationKey: String,
        senderIdentity: String,
        displayName: String
    ): SenderReputation? {
        val identity = senderIdentity.trim().take(256)
        val name = displayName.trim().take(MAX_DISPLAY_NAME)
        if (identity.isBlank() || name.isBlank()) return null
        val identityScope = when {
            identity.startsWith("phone:", ignoreCase = true) -> {
                val digits = Store.digits(identity.substringAfter(':'))
                if (digits.isBlank()) return null
                "phone|$digits"
            }
            identity.startsWith("person:", ignoreCase = true) ->
                packageName.trim().lowercase(Locale.ROOT) + "|person|" + identity.substringAfter(':')
            else ->
                packageName.trim().lowercase(Locale.ROOT) + "|thread|" +
                    normalize(conversationKey) + "|name|" + normalize(identity.removePrefix("name:"))
        }
        if (identityScope.isBlank() || identityScope.endsWith("|")) return null
        val key = sha256("scamshield-sender|$identityScope")
        synchronized(lock) {
            val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val raw = prefs.getString(PROFILE_PREFIX + key, null) ?: return null
            val json = runCatching { JSONObject(raw) }.getOrNull() ?: return null
            if (json.optInt("suspicious_count", 0) <= 0) return null
            return snapshot(key, json, name)
        }
    }

    fun setDecision(context: Context, memoryKey: String, trusted: Boolean): Boolean {
        if (!memoryKey.matches(Regex("[0-9a-f]{64}"))) return false
        synchronized(lock) {
            val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val profileKey = PROFILE_PREFIX + memoryKey
            val json = runCatching { JSONObject(prefs.getString(profileKey, "{}") ?: "{}") }
                .getOrElse { JSONObject() }
            if (json.optInt("suspicious_count", 0) < 2) return false
            json.put("decision", if (trusted) TRUSTED else UNTRUSTED)
                .put("decision_at", System.currentTimeMillis())
            return prefs.edit().putString(profileKey, json.toString()).commit()
        }
    }

    fun shouldSuppressTrustedWarning(risk: Result, decision: String): Boolean =
        SenderTrustPolicy.shouldSuppressTrustedWarning(risk.level, risk.reasons, decision)

    /** Resolve a saved contact name for SMS; use the number when Contacts access is unavailable. */
    fun resolveSmsDisplayName(context: Context, address: String): String {
        val fallback = address.trim().ifBlank { "Người gửi không xác định" }
        if (Build.VERSION.SDK_INT >= 23 &&
            context.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED
        ) return fallback

        return runCatching {
            val uri = Uri.withAppendedPath(
                ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                Uri.encode(address)
            )
            context.contentResolver.query(
                uri,
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getString(0)?.trim()?.takeIf { it.isNotBlank() } ?: fallback
                } else fallback
            } ?: fallback
        }.getOrDefault(fallback)
    }

    private fun snapshot(key: String, json: JSONObject, fallbackName: String): SenderReputation {
        val name = json.optString("display_name", fallbackName).ifBlank { fallbackName }
        val count = json.optInt("suspicious_count", 0).coerceAtLeast(0)
        val decision = json.optString("decision", UNDECIDED).takeIf {
            it == TRUSTED || it == UNTRUSTED
        } ?: UNDECIDED
        return SenderReputation(
            key = key,
            displayName = name,
            suspiciousCount = count,
            decision = decision,
            shouldAsk = SenderTrustPolicy.shouldAsk(count, decision)
        )
    }

    private fun normalize(value: String): String {
        val decomposed = Normalizer.normalize(value.lowercase(Locale.ROOT), Normalizer.Form.NFD)
        return decomposed.replace(Regex("\\p{Mn}+"), "")
            .replace('đ', 'd')
            .replace(Regex("[^a-z0-9]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
