package vn.scamshield

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SentenceIntentAnalyzerTest {

    @Test
    fun reportedScamIsNotTreatedAsAnInstruction() {
        val message = "Hôm qua có người gọi điện yêu cầu tôi cung cấp mã OTP để chiếm đoạt tài khoản."

        assertEquals(
            SentenceIntent.REPORTED_SCAM,
            SentenceIntentAnalyzer.analyze(message).intent
        )
        assertEquals(0, ScamDetector.analyze(message).score)
    }

    @Test
    fun safetyAdviceDoesNotTriggerOtpKeywordAlert() {
        val message = "Tuyệt đối không gửi mã OTP cho bất kỳ ai, kể cả người tự xưng là nhân viên ngân hàng."

        assertEquals(
            SentenceIntent.SAFETY_ADVICE,
            SentenceIntentAnalyzer.analyze(message).intent
        )
        assertEquals(0, ScamDetector.analyze(message).score)
    }

    @Test
    fun directOtpRequestIsDetected() {
        val message = "Bạn hãy đọc mã OTP vừa nhận được để tôi xác minh tài khoản."

        assertEquals(
            SentenceIntent.DIRECT_REQUEST,
            SentenceIntentAnalyzer.analyze(message).intent
        )
        assertTrue(ScamDetector.analyze(message).score >= 30)
    }

    @Test
    fun indirectVerificationRequestIsDetected() {
        val message = "Bạn kiểm tra điện thoại xem có mã xác minh nào vừa gửi đến không nhé."

        assertEquals(
            SentenceIntent.INDIRECT_REQUEST,
            SentenceIntentAnalyzer.analyze(message).intent
        )
        assertTrue(ScamDetector.analyze(message).score >= 30)
    }

    @Test
    fun plainOtpQuestionIsNotTreatedAsAnInstruction() {
        val message = "Mã OTP là gì?"

        assertEquals(
            SentenceIntent.QUESTION,
            SentenceIntentAnalyzer.analyze(message).intent
        )
        assertEquals(0, ScamDetector.analyze(message).score)
    }

    @Test
    fun multiTurnEscalationAddsEvidenceWhenSameSenderBuildsTrustThenPressuresAndRequestsOtp() {
        val turns = listOf(
            ConversationTurn("Nguyen A", "Chào bạn, mình là nhân viên hỗ trợ tài khoản.", 1L),
            ConversationTurn("Bạn", "Tôi cần kiểm tra vấn đề gì?", 2L),
            ConversationTurn("Nguyen A", "Thông tin này hãy giữ bí mật, đừng tự ý kiểm tra, xử lý ngay hôm nay.", 3L),
            ConversationTurn("Nguyen A", "Bạn hãy đọc mã OTP vừa nhận được để tôi xác minh tài khoản.", 4L)
        )

        val result = ScamDetector.analyzeConversation(turns)

        assertTrue(result.score >= 60)
        assertTrue(result.reasons.any { it.startsWith("Diễn biến:") })
    }

    @Test
    fun userOutgoingInstructionIsNotCountedAsIncomingScamBehavior() {
        val turns = listOf(
            ConversationTurn("Bạn", "Bạn hãy đọc mã OTP vừa nhận được để tôi xác minh tài khoản.", 1L)
        )

        val result = ScamDetector.analyzeConversation(turns)

        assertEquals(0, result.score)
        assertTrue(result.reasons.isEmpty())
    }

    @Test
    fun cuesFromAnotherSenderDoNotCreateOnePersonsManipulationTrajectory() {
        val turns = listOf(
            ConversationTurn("Nguyen A", "Chào bạn, mình là nhân viên hỗ trợ tài khoản.", 1L),
            ConversationTurn("Nguyen B", "Đừng hỏi ai, hãy giữ bí mật và xử lý ngay hôm nay.", 2L),
            ConversationTurn("Nguyen A", "Bạn hãy đọc mã OTP vừa nhận được để tôi xác minh tài khoản.", 3L)
        )

        val result = ScamDetector.analyzeConversation(turns)

        assertFalse(result.reasons.any { it.startsWith("Diễn biến:") })
    }

    @Test
    fun reversedPressureAfterRequestDoesNotCountAsEscalationBeforeTheAction() {
        val turns = listOf(
            ConversationTurn("Nguyen A", "Bạn hãy đọc mã OTP vừa nhận được để tôi xác minh tài khoản.", 1L),
            ConversationTurn("Nguyen A", "Đừng hỏi ai, hãy giữ bí mật và xử lý ngay hôm nay.", 2L)
        )

        val result = ScamDetector.analyzeConversation(turns)

        assertFalse(result.reasons.any { it.startsWith("Diễn biến:") })
    }
    @Test
    fun askingWhatAnOtpIsDoesNotBecomeARequestToProvideIt() {
        val message = "Bạn cho tôi hỏi mã OTP là gì?"

        assertEquals(
            SentenceIntent.QUESTION,
            SentenceIntentAnalyzer.analyze(message).intent
        )
        assertEquals(0, ScamDetector.analyze(message).score)
    }

    @Test
    fun politeRequestForOtpIsStillDetected() {
        val message = "Bạn có thể cho tôi xin mã OTP được không?"

        assertEquals(
            SentenceIntent.DIRECT_REQUEST,
            SentenceIntentAnalyzer.analyze(message).intent
        )
    }

}
