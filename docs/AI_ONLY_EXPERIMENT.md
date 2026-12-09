# Thử nghiệm cảnh báo tin nhắn chỉ dùng AI

Nhánh: `experiment/ai-only-message-alerts`

## Mục tiêu

So sánh cảnh báo tin nhắn khi chỉ dùng AI phía máy chủ với chế độ hiện tại (quy tắc + mô hình TFLite). Nhánh này không sửa `main`.

## Cách bật

1. Build và cài APK từ nhánh thử nghiệm này.
2. Đăng nhập ScamShield và bảo đảm máy chủ có endpoint `POST /api/monitor/conversation` đang hoạt động.
3. Bật quyền bảo vệ SMS hoặc quét chat/Trợ năng tùy tình huống muốn kiểm tra.
4. Vào **Theo dõi tin nhắn**, bật **Thử nghiệm: chỉ dùng AI để cảnh báo tin nhắn** và chấp nhận hộp thoại đồng ý gửi nội dung.
5. Thử bằng các ví dụ có nội dung hợp lệ, tin nhắc đến cơ quan nhà nước, lời kể lại sự việc cũ và các tình huống lừa đảo giả lập.

## Phạm vi thay đổi

- SMS của số đã theo dõi đi qua hàng đợi phân tích hội thoại; SMS đủ điều kiện từ nguồn bảo vệ nhưng chưa có thread theo dõi được gửi qua worker AI-only.
- Thông báo chat của thread đã theo dõi đi qua `ConversationAiMonitor`; thread chưa theo dõi dùng worker AI-only với ngữ cảnh thông báo gần đây.
- Accessibility vẫn gom văn bản nhìn thấy được theo thread và gửi qua `/api/monitor/conversation` sau khi nhận diện được tiêu đề ổn định.
- Trong chế độ thử nghiệm, các đường cảnh báo tin nhắn không sử dụng điểm từ bộ quy tắc từ khóa/TFLite.
- Điểm rủi ro trong nhật ký tin nhắn không bị tự chấm SAFE từ phân tích cục bộ khi AI-only đang bật.
- Phân tích URL là luồng riêng: kiểm tra cục bộ và VirusTotal sau khi người dùng bật đồng ý riêng. Màn hình dán link cũng gọi `POST /api/scan/url`.
- Phân tích cuộc gọi, video/deepfake và các chức năng khác không thuộc thí nghiệm cảnh báo tin nhắn này.

## Ngưỡng cảnh báo AI

- AI score 35–69: cảnh báo mức thận trọng.
- AI score từ 70: cảnh báo mức cao.
- Dưới 35: không phát cảnh báo.

Với thread được theo dõi, cơ chế chống cảnh báo lặp và cảnh báo khi mức rủi ro tăng của `ConversationAiMonitor` được giữ nguyên. Với tin nhắn đơn lẻ, worker chống cảnh báo trùng theo nội dung/thread.

## Giới hạn cần đo

- AI-only phụ thuộc mạng, đăng nhập, quota và nhà cung cấp AI đang cấu hình ở server; nếu không có kết quả AI thì không có cảnh báo tin nhắn dự phòng.
- Tin nhắn đơn lẻ có thể thiếu ngữ cảnh; nên kiểm thử theo chuỗi hội thoại khi có thể.
- Accessibility chỉ thu thập text node đang hiển thị; cần tiêu đề chat nhận diện ổn định để tạo thread.
- Nên ghi lại false positive, false negative, precision, recall, F1, độ trễ cảnh báo, tỷ lệ lỗi API và số lần phân tích trùng.
- Chưa thể xem đây là bản phát hành: cần build Android và kiểm thử thiết bị thực tế trước.
