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
