package vn.scamshield

/**
 * Chuyển các nhãn phân tích nội bộ thành lời cảnh báo ngắn, tập trung vào hành động an toàn.
 * Không hiển thị điểm số, phần trăm TFLite hoặc tên kỹ thuật của mô hình.
 */
data class ScamWarningCopy(val title: String, val message: String) {
    companion object {
        fun fromReasons(reasons: List<String>): ScamWarningCopy {
            val r = reasons.joinToString(" | ").lowercase()
            return when {
                "yêu cầu gửi / cung cấp mã otp" in r ->
                    ScamWarningCopy("🚨 Cảnh báo yêu cầu mã OTP",
                        "Người gửi đang yêu cầu bạn cung cấp mã OTP. Không gửi, không đọc mã OTP cho họ và hãy xác minh qua kênh chính thức."),
                "yêu cầu đọc lại / chuyển tiếp dãy số có thể là mã xác thực" in r ->
                    ScamWarningCopy("⚠️ Cẩn thận với yêu cầu đọc lại dãy số",
                        "Người gửi đang nhờ bạn đọc lại hoặc chuyển tiếp một dãy số. Dãy số đó có thể là mã OTP hoặc mã xác thực. Hãy kiểm tra rõ đó là mã gì và vì sao họ cần; không đọc hoặc chia sẻ mã OTP/mã xác thực cho người khác.")
                "link rút gọn / tên miền đáng ngờ" in r || "chứa đường link" in r ->
                    ScamWarningCopy("⚠️ Cảnh báo đường link đáng ngờ",
                        "Tin nhắn có đường link cần kiểm tra. Không bấm vào link hoặc nhập mật khẩu, mã OTP hay thông tin cá nhân. Hãy tự mở ứng dụng hoặc trang web chính thức.")
                "yêu cầu chuyển tiền" in r || "yêu cầu đặt cọc / đóng phí trước" in r ->
                    ScamWarningCopy("🚨 Cảnh báo yêu cầu chuyển tiền",
                        "Người gửi đang yêu cầu bạn chuyển tiền hoặc đóng phí. Đừng chuyển tiền vội; hãy xác minh người nhận và thông tin qua một kênh độc lập.")
                "giả danh cơ quan chức năng" in r ||
                    "dọa liên quan vụ án / yêu cầu xác minh danh tính" in r ->
                    ScamWarningCopy("🚨 Cảnh báo giả danh cơ quan chức năng",
                        "Tin nhắn có dấu hiệu giả danh cơ quan chức năng để gây áp lực. Không chuyển tiền, không cung cấp thông tin cá nhân và hãy liên hệ cơ quan qua số chính thức.")
                "dọa khóa/đóng băng tài khoản" in r || "giả mạo dịch vụ công / tiện ích" in r ->
                    ScamWarningCopy("⚠️ Cảnh báo giả mạo tài khoản/dịch vụ",
                        "Có dấu hiệu giả mạo thông báo về tài khoản hoặc dịch vụ. Không làm theo đường link hay số điện thoại trong tin nhắn; hãy kiểm tra trực tiếp trên ứng dụng chính thức.")
                "hỏi thông tin nhạy cảm" in r ->
                    ScamWarningCopy("🚨 Cảnh báo yêu cầu thông tin bảo mật",
                        "Người gửi đang hỏi thông tin bảo mật của bạn. Không cung cấp mật khẩu, mã xác thực, số thẻ hoặc mã bảo mật.")
                "yêu cầu cài app / chia sẻ màn hình" in r ->
                    ScamWarningCopy("🚨 Cảnh báo cài ứng dụng lạ",
                        "Người gửi yêu cầu cài ứng dụng hoặc chia sẻ màn hình. Không cài ứng dụng điều khiển từ xa và không cấp quyền truy cập thiết bị.")
                "lừa tuyển việc làm online / nhiệm vụ" in r ||
                    "lừa đầu tư sinh lời" in r ||
                    "lừa vay tiền / thu phí trước" in r ->
                    ScamWarningCopy("⚠️ Cảnh báo lời mời tài chính đáng ngờ",
                        "Lời mời việc làm, đầu tư hoặc vay tiền có dấu hiệu rủi ro. Không nộp phí hay chuyển tiền trước khi xác minh đơn vị qua nguồn độc lập.")
                "giả giao hàng / hoàn tiền" in r ->
                    ScamWarningCopy("⚠️ Cảnh báo giao hàng/hoàn tiền",
                        "Tin nhắn có dấu hiệu giả mạo giao hàng hoặc hoàn tiền. Không cung cấp mã xác thực hay thông tin thanh toán qua đường link trong tin nhắn.")
                "tạo áp lực thời gian" in r ||
                    "chuỗi hội thoại có dấu hiệu tạo tin tưởng" in r ->
                    ScamWarningCopy("⚠️ Cảnh báo gây áp lực",
                        "Người gửi đang thúc giục bạn quyết định nhanh hoặc giữ bí mật. Hãy dừng lại, tự kiểm chứng và hỏi người đáng tin cậy trước khi làm theo.")
                else ->
                    ScamWarningCopy("⚠️ ScamShield phát hiện dấu hiệu đáng ngờ",
                        "Tin nhắn có dấu hiệu rủi ro. Hãy tạm dừng và xác minh người gửi cùng yêu cầu qua kênh chính thức trước khi thực hiện.")
            }
        }
    }
}
