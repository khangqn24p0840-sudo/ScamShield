package vn.scamshield

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SenderTrustPolicyTest {
    @Test
    fun asksOnlyAfterTwoDistinctSuspiciousMessagesFromSameSender() {
        assertFalse(SenderTrustPolicy.shouldAsk(1, SenderTrustStore.UNDECIDED))
        assertTrue(SenderTrustPolicy.shouldAsk(2, SenderTrustStore.UNDECIDED))
        assertTrue(SenderTrustPolicy.shouldAsk(5, SenderTrustStore.UNDECIDED))
    }

    @Test
    fun doesNotAskAgainAfterTheUserHasChosen() {
        assertFalse(SenderTrustPolicy.shouldAsk(3, SenderTrustStore.TRUSTED))
        assertFalse(SenderTrustPolicy.shouldAsk(3, SenderTrustStore.UNTRUSTED))
    }

    @Test
    fun trustSuppressesOnlySoftYellowWarnings() {
        assertTrue(SenderTrustPolicy.shouldSuppressTrustedWarning(1, listOf("Tạo áp lực thời gian"), SenderTrustStore.TRUSTED))
        assertFalse(SenderTrustPolicy.shouldSuppressTrustedWarning(2, listOf("Tạo áp lực thời gian"), SenderTrustStore.TRUSTED))
    }

    @Test
    fun trustNeverSuppressesStrongEvidence() {
        assertFalse(SenderTrustPolicy.shouldSuppressTrustedWarning(
            1,
            listOf("Yêu cầu gửi / cung cấp mã OTP"),
            SenderTrustStore.TRUSTED
        ))
        assertFalse(SenderTrustPolicy.shouldSuppressTrustedWarning(
            1,
            listOf("Giả mạo cảnh báo ngân hàng kèm liên kết xác minh"),
            SenderTrustStore.TRUSTED
        ))
    }

    @Test
    fun untrustedAndUndecidedSendersAreNeverSilentlySuppressed() {
        val soft = listOf("Tạo áp lực thời gian")
        assertFalse(SenderTrustPolicy.shouldSuppressTrustedWarning(1, soft, SenderTrustStore.UNTRUSTED))
        assertFalse(SenderTrustPolicy.shouldSuppressTrustedWarning(1, soft, SenderTrustStore.UNDECIDED))
    }
}
