# Theo dõi hội thoại theo ngữ cảnh

## Luồng xử lý

1. `SocialListener` chỉ đọc phần nội dung ứng dụng nhắn tin đưa vào thông báo Android để phục vụ hồ sơ theo dõi thủ công. Nó không truy cập cơ sở dữ liệu riêng hay toàn bộ lịch sử chat.
1a. `ChatAccessibilityService` là luồng riêng: sau khi người dùng bật chế độ quét chung và cấp quyền Trợ năng Android, nó đọc node văn bản không phải ô nhập đang hiển thị ở các ứng dụng nhắn tin/mạng xã hội trong danh sách hỗ trợ. Nó không chụp màn hình, không đọc ô nhập/mật khẩu và không truy cập dữ liệu ẩn của ứng dụng.
2. Trên Android 11 trở lên, nếu thông báo dùng `Notification.MessagingStyle`, ứng dụng tách các tin có người gửi và dấu thời gian. Android cũ hoặc ứng dụng không dùng kiểu thông báo này sẽ dùng nội dung văn bản thông báo làm phương án dự phòng.
3. `MonitorStore` lưu tin trong SQLite cục bộ. Hồ sơ theo dõi thủ công vẫn khớp theo người gửi/nhóm người dùng đã thêm. Riêng Accessibility tự tạo hồ sơ nội bộ theo package + tiêu đề chat nhận diện được; người dùng không phải chọn ứng dụng hoặc người gửi. Những hồ sơ này xuất hiện riêng trong giao diện để xem kết quả hoặc xóa dữ liệu.
4. Bộ quy tắc và TFLite vẫn phân tích cục bộ khi có tin từ thông báo hoặc văn bản mới được đọc qua Accessibility.
4a. Khi có văn bản mới, Accessibility trích các URL `http(s)://`/`www.` đang hiển thị và chạy `linkCheck` cục bộ ngay, không cần mở hoặc bấm vào liên kết. URL được chống quét lặp trong bộ nhớ tạm; chỉ liên kết có điểm cảnh báo đủ cao mới tạo cảnh báo. Đây là heuristic trên thiết bị, chưa phải kết quả VirusTotal.
5. AI cloud mặc định tắt. Người dùng phải đăng nhập, bật công tắc **ScamShield tự động hiểu ngữ cảnh** và xác nhận đồng ý riêng. Khi bật, cả tin trong hồ sơ theo dõi thủ công và văn bản mới thu được từ Accessibility đều có thể được gom theo đúng thread, chờ khoảng 15 giây rồi gửi tối đa 12 tin gần nhất. Luồng Accessibility chỉ gửi khi nhận diện được tiêu đề chat ổn định; nếu không, nó bỏ qua để tránh trộn nhiều cuộc trò chuyện. Có giới hạn 45 giây cho từng thread và giới hạn tần suất phía server.
6. Ứng dụng gọi endpoint `POST /api/monitor/conversation`. APK không đóng gói model cloud; việc chọn model/provider và cấu hình khóa nằm ở server. Khi đổi model, server cần tiếp tục nhận cùng payload và trả về các trường kết quả mà app sử dụng. Server không lưu transcript theo hợp đồng hiện tại; app lưu kết quả phân tích/bộ nhớ trên thiết bị.
7. Nút phân tích thủ công trong Theo dõi chat vẫn hoạt động, dùng cùng endpoint và cùng thread gần nhất.

## Giao thức máy chủ

Ứng dụng dùng endpoint riêng `POST /api/monitor/conversation`:

```json
{
  "messages": [
    {"sender": "Người gửi", "text": "Nội dung", "timestamp": 1794900000000}
  ]
}
```

Endpoint yêu cầu đăng nhập, tối đa 12 tin/6.000 ký tự, có giới hạn tần suất và trả về điểm rủi ro, mức độ, tóm tắt, bằng chứng, khuyến nghị và độ tin cậy. Transcript không được lưu trên server.

Đối với endpoint hội thoại, ứng dụng gửi `messages` (mỗi phần tử có `sender`, `text`, `timestamp`) cùng `memory`. Không dùng schema của endpoint chatbot `/api/chat` cho luồng này. Khi thay hoặc mua model AI, phần server phải tiếp tục nhận payload này và trả tối thiểu `risk_score` cùng `summary`; các trường `evidence`, `recommended_action`, `confidence` và `conversation_memory` được dùng khi có.

## Giới hạn và quyền riêng tư

- Nội dung mạng xã hội chỉ có thể được thu thập khi xuất hiện trong thông báo; không đảm bảo có tin nhắn đã gửi, tin bị ẩn, media, hoặc toàn bộ lịch sử.
- Quét URL trong chat nhận dạng chuỗi liên kết hiện rõ trong node văn bản; URL bị rút gọn/ẩn trong nút, hình ảnh hoặc nội dung webview không có text node có thể bị bỏ sót. Bộ `linkCheck` luôn chạy cục bộ. Nếu người dùng bật công tắc đồng ý VirusTotal riêng và đã đăng nhập, app gửi URL qua `POST /api/scan/url`; server cần cấu hình `VIRUSTOTAL_API_KEY`. URL có thể chứa tham số riêng tư, nên mặc định không chia sẻ và người dùng có thể tắt bất cứ lúc nào.
- Tích hợp `/api/scan/url` và `/api/analyze/video` nằm trong PR server `server-8-12#2`, cần merge/cập nhật server trước khi hai luồng cloud hoạt động. API key VirusTotal không được nhúng trong APK.
- Luồng video call hiện gửi một số ảnh crop khuôn mặt lấy mẫu từ phiên MediaProjection do người dùng chủ động cấp quyền; không gửi toàn bộ màn hình liên tục. Kết quả là chỉ báo AI, không phải mô hình deepfake theo thời gian đã được xác thực.
- Khóa nhận diện thread ưu tiên shortcut ID, sau đó dùng tiêu đề hội thoại/tiêu đề thông báo. Nếu ứng dụng nguồn không cung cấp định danh ổn định, một số thread có thể vẫn bị gộp hoặc thiếu dữ liệu.
- Cảnh báo cục bộ vẫn chạy trên thiết bị. Nội dung chỉ được gửi tới server/nhà cung cấp AI sau khi người dùng bật riêng tính năng tự động hiểu ngữ cảnh và đã đăng nhập.
- Không gửi OTP, mật khẩu, mã khôi phục, số thẻ, thông tin đăng nhập hoặc dữ liệu riêng tư không cần thiết. Mô hình có thể sai; luôn xem kết quả là chỉ báo chứ không phải kết luận.


## Bộ nhớ ngữ cảnh xuyên suốt cuộc trò chuyện

- Mỗi cặp `target_id + conversation_key` có một bộ nhớ riêng lưu trong SQLite trên thiết bị.
- Bộ nhớ chỉ gồm tóm tắt diễn biến, sự kiện quan trọng, hành vi quan sát được và câu hỏi còn thiếu; không thay thế bản ghi tin nhắn gốc.
- Mỗi lần Gemini phân tích, app gửi bộ nhớ cũ cùng tối đa 12 tin nhắn mới nhất thuộc đúng thread đó. Gemini trả về bộ nhớ đã cập nhật cùng đánh giá rủi ro mới.
- Server không lưu nội dung hội thoại hoặc bộ nhớ lâu dài. Người dùng có thể tắt tự động phân tích; xóa đối tượng theo dõi sẽ xóa cả tin nhắn, kết quả phân tích và bộ nhớ liên quan.
- Bộ nhớ là dữ liệu tóm tắt hỗ trợ ngữ cảnh, không phải bằng chứng độc lập. Gemini phải đánh giá lại bằng chứng mới và hạ độ tin cậy khi thông báo thiếu tin nhắn/thiếu chiều hội thoại.
