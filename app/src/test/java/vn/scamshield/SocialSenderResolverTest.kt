package vn.scamshield

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SocialSenderResolverTest {
    @Test
    fun nullMessagingStyleSenderIsTheCurrentUserNotTheContact() {
        val sender = SocialSenderResolver.resolveMessagingStyleSender(
            hasSenderPerson = false,
            personName = null,
            personKey = null,
            personUri = null,
            legacySenderName = null,
            fallbackName = "Khang Trọng"
        )

        assertEquals("Bạn", sender.displayName)
        assertTrue(sender.isOutgoing)
        assertEquals("", sender.identity)
        assertEquals("current_user", sender.identitySource)
    }

    @Test
    fun usesMessagingPersonNameAndStablePersonKeyWhenAvailable() {
        val sender = SocialSenderResolver.resolveMessagingStyleSender(
            hasSenderPerson = true,
            personName = "Khang Trọng",
            personKey = "messenger-user-123",
            personUri = null,
            legacySenderName = null,
            fallbackName = "Tiêu đề chat"
        )

        assertEquals("Khang Trọng", sender.displayName)
        assertEquals("person:messenger-user-123", sender.identity)
        assertFalse(sender.isOutgoing)
        assertEquals("person_key", sender.identitySource)
    }

    @Test
    fun supportsLegacyMessagingStyleSenderName() {
        val sender = SocialSenderResolver.resolveMessagingStyleSender(
            hasSenderPerson = false,
            personName = null,
            personKey = null,
            personUri = null,
            legacySenderName = "Khang Trọng",
            fallbackName = null
        )

        assertEquals("Khang Trọng", sender.displayName)
        assertEquals("name:Khang Trọng", sender.identity)
        assertFalse(sender.isOutgoing)
        assertEquals("legacy_sender_name", sender.identitySource)
    }

    @Test
    fun doesNotUseGroupConversationTitleAsSenderIdentity() {
        assertEquals(
            null,
            SocialSenderResolver.fallbackName(
                title = "Nhóm lớp 12A",
                conversationTitle = "Nhóm lớp 12A",
                isGroupConversation = true
            )
        )
    }

    @Test
    fun canUseOneToOneConversationTitleWhenNotificationTitleIsGeneric() {
        assertEquals(
            "Khang Trọng",
            SocialSenderResolver.fallbackName(
                title = "Messenger",
                conversationTitle = "Khang Trọng",
                isGroupConversation = false
            )
        )
    }

    @Test
    fun countsOnlyTransferMessagesThatContainASecondClueAfterContextMatch() {
        assertTrue(SocialSenderResolver.isDebtTransferEvidenceMessage("Chuyển cho hắn 20 triệu trước"))
        assertTrue(SocialSenderResolver.isDebtTransferEvidenceMessage("Qua STK ni nè 2981936 MB Bank"))
        assertTrue(SocialSenderResolver.isDebtTransferEvidenceMessage("Chị chuyển hộ 12 triệu cho người đó"))
        assertFalse(SocialSenderResolver.isDebtTransferEvidenceMessage("Thằng bạn em hẹn nợ 80 triệu"))
        assertFalse(SocialSenderResolver.isDebtTransferEvidenceMessage("Ok cảm ơn chị"))
    }
}
