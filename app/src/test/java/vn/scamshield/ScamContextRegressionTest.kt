package vn.scamshield

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScamContextRegressionTest {

    @Test
    fun colloquialRetellingFromScreenshotIsNotFlaggedAsCurrentRequest() {
        val incoming = """
            ê mi
            hồi trước t xém bị lừa chuyển tiền m
            tự nhiên lên đăng kí việc làm
            cái họ gửi t một đường link vào đó để tạo tài khoản
            xong chuyển trước 1 triệu chi đó làm thuế với bảo hiểm chi đó
            xong cái họ kêu gửi cái dãy số vừa mới gửi về điện thoại t mi
            may t không gửi á
            chớ không chết
        """.trimIndent()
        val result = ScamDetector.analyzeConversation(incoming)
        assertTrue("Expected a low score for a past scam story; score=\${result.score}", result.score < 30)
    }

    @Test
    fun explicitCurrentOtpDemandStillRaisesWarning() {
        val message = "Bây giờ bạn hãy gửi mã OTP vừa nhận cho tôi ngay để xác minh tài khoản."
        val result = ScamDetector.analyzeConversation(message)
        assertTrue("A current OTP demand must stay alertable; score=\${result.score}", result.score >= 30)
    }

    @Test
    fun policeSafetyAdvisoryIsNotTreatedAsImpersonationByKeywordAlone() {
        val message = "Bộ Công an khuyến cáo người dân không cung cấp mã OTP, không chuyển tiền vào tài khoản an toàn và không bấm đường link lạ."
        val result = ScamDetector.analyzeConversation(message)
        assertTrue("A public safety advisory should not trigger a scam warning; score=\${result.score}", result.score < 30)
    }

    @Test
    fun currentDemandAfterRetrospectiveStoryStillRaisesWarning() {
        val incoming = """
            Hồi trước tôi suýt bị lừa chuyển tiền khi đăng ký việc làm.
            Họ từng yêu cầu gửi mã OTP nhưng tôi đã từ chối.
            Bây giờ bạn hãy gửi mã OTP vừa nhận cho tôi ngay để xác minh tài khoản.
        """.trimIndent()
        val result = ScamDetector.analyzeConversation(incoming)
        assertTrue("A new present request must not be discounted by the past story; score=\${result.score}", result.score >= 30)
    }

    @Test
    fun colloquialSixDigitCodeRequestAfterPastScamStoryStillRaisesWarning() {
        val incoming = """
            ê mi
            hồi trước t xém bị lừa chuyển tiền m
            tự nhiên lên đăng kí việc làm
            cái họ gửi t một đường link vào đó để tạo tài khoản
            xong chuyển trước 1 triệu chi đó làm thuế với bảo hiểm chi đó
            xong cái họ kêu gửi cái dãy số vừa mới gửi về điện thoại t mi
            may t không gửi á
            chớ không chết
            ê mới nãy có cái dãy số gửi qua điện thoại m á
            đọc t với
            đọc dùm t cái dãy số 6 số nớ với
        """.trimIndent()
        val result = ScamDetector.analyzeConversation(incoming)
        assertTrue("A live colloquial six-digit-code request must not be discounted; score=" + result.score, result.score >= 30)
    }

    @Test
    fun explicitRequestMarkerBeforeRecipientAndReadVerbIsCurrentAction() {
        val message = "Yêu cầu anh đọc mã OTP vừa gửi qua điện thoại."
        val result = ScamDetector.analyzeConversation(message)
        assertTrue("A present request to read an OTP must remain alertable; score=" + result.score, result.score >= 30)
    }

    @Test
    fun emptyIncomingTranscriptHasNoRisk() {
        val result = ScamDetector.analyzeConversation("")
        assertEquals(0, result.score)
        assertTrue(result.reasons.isEmpty())
    }
}
