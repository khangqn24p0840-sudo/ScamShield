package vn.scamshield

/**
 * Resolves sender identity only from structured messaging metadata or a safe
 * one-to-one notification header fallback. A null MessagingStyle sender means "me".
 */
internal data class ResolvedSocialSender(
    val displayName: String,
    val identity: String,
    val isOutgoing: Boolean,
    val identitySource: String
)

internal object SocialSenderResolver {
    fun fallbackName(
        title: String,
        conversationTitle: String,
        isGroupConversation: Boolean
    ): String? {
        val genericTitles = setOf(
            "zalo", "messenger", "messenger lite", "facebook", "telegram",
            "viber", "instagram", "whatsapp", "tiktok", "tin nhan google",
            "messages", "new message", "tin nhan moi", "thong bao"
        )
        fun usable(value: String): String? {
            val candidate = value.trim()
            if (candidate.isBlank()) return null
            val normalized = ScamDetector.norm(candidate)
                .replace(Regex("[^a-z0-9 ]"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
            return candidate.takeIf { normalized !in genericTitles }
        }

        val titleName = usable(title)
        val conversationName = usable(conversationTitle)
        if (isGroupConversation) {
            return titleName?.takeIf {
                !it.equals(conversationTitle.trim(), ignoreCase = true)
            }
        }
        return titleName ?: conversationName
    }

    fun resolveMessagingStyleSender(
        hasSenderPerson: Boolean,
        personName: String?,
        personKey: String?,
        personUri: String?,
        legacySenderName: String?,
        fallbackName: String?
    ): ResolvedSocialSender {
        val name = personName?.trim()?.takeIf { it.isNotBlank() }
            ?: legacySenderName?.trim()?.takeIf { it.isNotBlank() }
        val phone = personUri
            ?.takeIf { it.startsWith("tel:", ignoreCase = true) }
            ?.substringAfter(':')
            ?.filter { it.isDigit() }
            ?.takeIf { it.length >= 7 }
        val key = personKey?.trim()?.takeIf { it.isNotBlank() }

        if (!hasSenderPerson && name.isNullOrBlank()) {
            return ResolvedSocialSender(
                displayName = "Bạn",
                identity = "",
                isOutgoing = true,
                identitySource = "current_user"
            )
        }

        val displayName = name ?: fallbackName ?: phone?.let { "+$it" } ?: "Người gửi"
        val identity = when {
            !phone.isNullOrBlank() -> "phone:$phone"
            !key.isNullOrBlank() -> "person:$key"
            !name.isNullOrBlank() -> "name:$name"
            !fallbackName.isNullOrBlank() -> "name:$fallbackName"
            else -> ""
        }
        val source = when {
            !phone.isNullOrBlank() -> "person_phone"
            !key.isNullOrBlank() -> "person_key"
            !personName.isNullOrBlank() -> "person_name"
            !legacySenderName.isNullOrBlank() -> "legacy_sender_name"
            !fallbackName.isNullOrBlank() -> "one_to_one_header"
            else -> "unknown_sender"
        }
        return ResolvedSocialSender(
            displayName = displayName,
            identity = identity,
            isOutgoing = false,
            identitySource = source
        )
    }

    /** Only called after the full context matched the debt-transfer sequence. */
    fun isDebtTransferEvidenceMessage(message: String): Boolean {
        val normalized = ScamDetector.norm(message)
        val hasTransferInstruction = Regex(
            """\b(?:chuyen(?:\s+tiep)?|chuyen\s+khoan|gui\s+tien|qua\s+stk)\b"""
        ).containsMatchIn(normalized)
        val hasAmountOrRecipient = Regex(
            """\b\d+(?:[.,]\d+)?\s*(?:trieu|tr|nghin|ngan|dong|k)\b|\b(?:cho|vao|qua)\s+(?:han|ho|no|nguoi\s+do|ben\s+kia)\b|\bstk\b|\btai\s+khoan\b"""
        ).containsMatchIn(normalized)
        return hasTransferInstruction && hasAmountOrRecipient
    }
}
