# Phản hồi người dùng và bộ học cá nhân trên thiết bị

## Mục tiêu

Nút **Đúng / Không đúng** trên cảnh báo văn bản không còn chỉ ghi nhận ý kiến. Khi người dùng chọn một trong hai hành động, ứng dụng cập nhật một bộ phân loại Naive Bayes cá nhân chạy trên thiết bị.

- **Đúng**: người dùng xác nhận cảnh báo có cơ sở; mẫu được gán nhãn `scam = 1`.
- **Không đúng**: người dùng xác nhận đây là cảnh báo nhầm; mẫu được gán nhãn `scam = 0`.

Hai lựa chọn này chỉ xuất hiện trên thông báo có mã sự kiện phản hồi. Dữ liệu huấn luyện chỉ được tạo cho các cảnh báo có văn bản nguồn.

## Dữ liệu được lưu

Ứng dụng dùng cùng bộ trích xuất đặc trưng với `TextModel.kt`: unigram/bigram được băm thành 4.096 chiều. Ngay khi tạo cảnh báo, văn bản nguồn được chuyển thành danh sách chỉ số đặc trưng thưa. Hàng chờ chỉ lưu:

- mã sự kiện ngẫu nhiên;
- loại cảnh báo;
- chữ ký SHA-256 của vector đặc trưng;
- danh sách chỉ số bucket đặc trưng;
- thời điểm tạo.

Không lưu nguyên văn SMS, hội thoại, lời thoại, số điện thoại, danh tính liên hệ, ảnh chụp hoặc URL gốc trong hàng chờ học. Các vector được lưu trong vùng dữ liệu riêng của ứng dụng, không gửi đến máy chủ.

## Cách mô hình học

Mỗi phản hồi hợp lệ thêm một ví dụ đã gán nhãn vào bộ dữ liệu cá nhân. Bộ học cập nhật thống kê tần suất đặc trưng theo hai lớp (nghi vấn và bình thường). Nội dung mới được so sánh với các đặc trưng đã học để tạo một mức điều chỉnh điểm.

Để hạn chế một lượt bấm nhầm làm lệch kết quả:

1. Cần tối thiểu 5 mẫu ở mỗi lớp trước khi bộ học ảnh hưởng đến kết quả.
2. Mỗi mẫu đặc trưng giống hệt chỉ được tính một lần.
3. Nếu cùng một chữ ký đặc trưng đã có nhãn đối nghịch, mẫu mới không được tự động nhập vào bộ học.
4. Mức ảnh hưởng bị giới hạn trong khoảng ±8 điểm.
5. Phản hồi cá nhân không được hạ điểm của một kết quả đã đạt ngưỡng nguy hiểm từ 60 điểm.

Bộ học được cập nhật ngay khi người dùng gửi phản hồi; nó không cần chờ huấn luyện lại TFLite. Khi đủ ví dụ ở hai lớp, nó bắt đầu điều chỉnh điểm khi phân tích văn bản mới.

## Phân biệt với TFLite nền

`scam_text.tflite` hiện tại vẫn là mô hình nền chỉ suy luận. Android `Interpreter` trong ứng dụng không cập nhật trọng số TFLite. Bộ Naive Bayes cá nhân là một lớp học bổ sung độc lập, được huấn luyện tăng dần từ phản hồi tại máy và chỉ điều chỉnh điểm trong giới hạn trên.

Vì vậy, không được mô tả rằng mỗi lượt bấm đã huấn luyện lại hoặc phát hành một phiên bản `scam_text.tflite` mới. Việc tạo một model TFLite chung mới vẫn cần quy trình huấn luyện ngoại tuyến, đánh giá trên tập kiểm thử độc lập, kiểm tra chất lượng và phát hành phiên bản có thể khôi phục.

## Phạm vi

Nguồn văn bản được hỗ trợ gồm SMS, văn bản chat đang hiển thị, thông báo mạng xã hội, bản chép lời nhận dạng trong cuộc gọi và OCR tin nhắn từ robot nổi. Kết quả phân tích ảnh hoặc URL không được đưa vào bộ phân loại văn bản. Cảnh báo chỉ dựa trên số điện thoại cũng không được xem là ví dụ văn bản để huấn luyện.

Trong Cài đặt, ScamShield hiển thị số mẫu đã học ở mỗi lớp và số cảnh báo đang chờ đánh giá. Người dùng có thể tắt riêng giọng đọc cảnh báo; việc này không tắt rung hoặc viền cảnh báo.
