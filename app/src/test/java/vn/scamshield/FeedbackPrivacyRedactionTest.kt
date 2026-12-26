package vn.scamshield

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FeedbackPrivacyRedactionTest {
    @Test
    fun removesEmailsUrlsPhoneNumbersAndLongNumericCodes() {
        val source = "Liên hệ demo.user@example.com, mở https://example.test/path, " +
            "gọi 09123456789 và nhập OTP 123456; STK 123456789012."
        val safe = LocalFeedbackLearner.redactSensitiveText(source)

        assertFalse(safe.contains("demo.user@example.com"))
        assertFalse(safe.contains("https://example.test/path"))
        assertFalse(safe.contains("09123456789"))
        assertFalse(safe.contains("123456"))
        assertFalse(safe.contains("123456789012"))
    }

    @Test
    fun keepsOrdinaryVietnameseContextAfterRedaction() {
        val source = "Ngân hàng yêu cầu xác minh tài khoản và không được cung cấp mã OTP."
        val safe = LocalFeedbackLearner.redactSensitiveText(source)

        assertTrue(safe.contains("Ngân hàng"))
        assertTrue(safe.contains("xác minh tài khoản"))
        assertTrue(safe.contains("OTP"))
    }
}
