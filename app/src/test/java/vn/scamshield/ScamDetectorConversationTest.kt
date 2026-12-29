package vn.scamshield

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScamDetectorConversationTest {
    @Test
    fun flagsTravelDepositScarcityAndPaymentLinkSequence() {
        val transcript = """
            Bên em đang có combo chỉ 3 triệu/người trong 3n2d tại Đà Lạt nếu mình đi 4 người trở lên.
            Hiện chỉ còn đúng 2 suất cuối cùng trong ngày hôm nay thôi ạ.
            Anh chốt nhanh để em giữ mã đặt chỗ vé máy bay nhé.
            Để xác nhận giữ suất, anh chuyển khoản đặt cọc trước 50% anh nhé.
            Dạ anh chuyển vào đây ạ. STK: 5005820498 MB bank ạ.
            Dạ em xác nhận là anh đã chuyển khoản, bây giờ anh vào link https://dulichdala.com để xem chi tiết hướng dẫn ạ.
            Anh vào https://www.facebook.com/?locale=vi_VN để xác nhận thông tin thanh toán ạ.
        """.trimIndent()

        val result = ScamDetector.analyzeConversation(transcript)

        assertTrue("Expected high-risk level but got score=${result.score}, reasons=${result.reasons}", result.level >= 2)
        assertTrue(result.reasons.any { it.contains("du lịch") })
        assertTrue(result.reasons.any { it.contains("số tài khoản") })
        assertTrue(result.reasons.any { it.contains("liên kết") })
    }

    @Test
    fun flagsBankImpersonationAlertWithUnusualTransactionAndVerificationLink() {
        val transcript = """
            MB Bank Cảnh báo: Tài khoản của quý khách đang có giao dịch bất thường 15.000.000đ.
            Vui lòng xác minh ngay tại https://xacminh-baomat-vn[.]example/otp
            và không chia sẻ mã OTP cho bất kỳ ai trừ hệ thống tự động.
        """.trimIndent()

        val result = ScamDetector.analyzeConversation(transcript)

        assertTrue("Bank impersonation + unusual transaction + verification link should alert: score=${result.score}, reasons=${result.reasons}", result.level >= 1)
        assertTrue(result.reasons.any { it.contains("Giả mạo cảnh báo ngân hàng") })
    }

    @Test
    fun doesNotFlagBankSafetyReminderWithoutVerificationLink() {
        val transcript = """
            MB Bank: Tài khoản của quý khách vừa có giao dịch bất thường.
            Vui lòng mở ứng dụng MB Bank chính thức để tự kiểm tra.
            Không chia sẻ mã OTP cho bất kỳ ai.
        """.trimIndent()

        val result = ScamDetector.analyzeConversation(transcript)

        assertEquals("A bank safety reminder without a verification link should not trigger this pattern", 0, result.level)
    }

    @Test
    fun treatsColloquialQuotedOtpInstructionAsRetellingNotAnActiveScamRequest() {
        val variants = listOf(
            "Họ kêu t truy cập cái link xong rồi chuyển cái mã OTP chi đó",
            "Người ta bảo tui bấm đường dẫn rồi nhập mã OTP, nghe kỳ quá.",
            "Nó nhắn là t phải vào link rồi cung cấp mã OTP.",
            "Bên kia kêu mình truy cập liên kết, sau đó gửi mã xác thực."
        )

        variants.forEach { phrase ->
            val result = ScamDetector.analyzeConversation(phrase)
            assertEquals("Retelling must not be treated as a direct scam request: $phrase", 0, result.score)
        }
    }

    @Test
    fun stillFlagsANewDirectOtpRequestAfterAReportedStory() {
        val transcript = """
            Họ kêu t truy cập cái link xong rồi chuyển cái mã OTP chi đó.
            Bây giờ em gửi mã OTP cho anh để xác nhận ngay.
        """.trimIndent()

        val result = ScamDetector.analyzeConversation(transcript)

        assertTrue("A separate current request must still alert: score=${result.score}", result.level >= 1)
    }

    @Test
    fun recognizesTravelDepositVariantsAcrossDifferentWording() {
        val variants = listOf(
            """
                Bên em còn đúng hai suất tour Đà Lạt cuối cùng.
                Anh chuyển trước 50% tiền cọc vào STK 1234567890 tại MB Bank để giữ chỗ.
                Sau đó bấm https://booking-example.test để xác nhận thanh toán.
            """.trimIndent(),
            """
                Combo nghỉ dưỡng chỉ còn 2 phòng hôm nay, chị chốt nhanh giúp em.
                Muốn giữ phòng thì thanh toán cọc trước 30% vào số tài khoản 987654321.
                Mở https://resort-example.test để xác nhận thông tin thanh toán.
            """.trimIndent(),
            """
                Vé máy bay và khách sạn chỉ còn một số chỗ.
                Để giữ mã đặt chỗ, vui lòng chuyển khoản tiền đặt cọc trước vào STK 123456789.
                Truy cập https://tour-example.test để xác nhận giao dịch.
            """.trimIndent()
        )

        variants.forEach { transcript ->
            val result = ScamDetector.analyzeConversation(transcript)
            assertTrue("Travel deposit pattern should be high risk: score=${result.score}; ${result.reasons}", result.level >= 2)
        }
    }

    @Test
    fun doesNotFlagOrdinaryTravelOfferWithoutScarcityAndAdvancePayment() {
        val ordinary = """
            Công ty có combo du lịch Đà Lạt 3 ngày 2 đêm giá 3 triệu mỗi người.
            Bạn có thể xem lịch trình và dịch vụ tại website của công ty.
            Sau khi chọn ngày đi, nhân viên sẽ gửi hợp đồng và hóa đơn để gia đình xem trước.
        """.trimIndent()

        val result = ScamDetector.analyzeConversation(ordinary)

        assertTrue("A normal offer should not be high risk: score=${result.score}", result.level < 2)
    }

    @Test
    fun doesNotFlagEducationalLinkAsTravelDepositFunnel() {
        val ordinary = "Em ơi, em truy cập vào link này để xem tài liệu học tập nhé: https://colab.research.google.com/drive/example"

        val result = ScamDetector.analyzeConversation(ordinary)

        assertEquals(0, result.level)
    }

    @Test
    fun keepsRetrospectiveScamStorySuppressed() {
        val story = "Tôi muốn kể lại trường hợp trước đây tôi đã bị lừa khi đặt cọc tour du lịch."

        val result = ScamDetector.analyzeConversation(story)

        assertEquals(0, result.score)
    }
}
