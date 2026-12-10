# Thử nghiệm cảnh báo tin nhắn chỉ dùng AI

Nhánh: `experiment/ai-only-message-alerts`

## Mục tiêu

So sánh cảnh báo tự động tin nhắn khi chỉ dùng AI phía máy chủ với chế độ hiện tại (quy tắc + TFLite). Nhánh này không sửa `main`.

## Điều kiện trước khi thử

1. Build và cài APK từ nhánh thử nghiệm này.
2. Đăng nhập ScamShield, bật đúng quyền SMS/bảo vệ SMS hoặc quyền đọc chat/Trợ năng tùy nguồn cần thử.
3. Kiểm tra `GET /health` của máy chủ. Cần `ai=true` và `ai_provider` là `gemini` hoặc `ollama`; nếu trả `ai=false` / `rules`, AI chưa sẵn sàng.
4. Vào **Theo dõi tin nhắn**, bật **Thử nghiệm: AI-only cho cảnh báo tự động tin nhắn** và chấp nhận hộp thoại đồng ý gửi nội dung.
5. Thử bằng tin nhắn giả lập: nội dung trung tính có nhắc đến cơ quan nhà nước, lời kể lại sự việc đã qua, và tình huống yêu cầu OTP/chuyển tiền/cài ứng dụng/chia sẻ màn hình.

## Luồng xử lý

- Khi AI-only được bật, mọi SMS đến mà Android chuyển cho `SmsReceiver` đều được xếp hàng gửi lên server, kể cả khi công tắc bảo vệ SMS cục bộ đang tắt. SMS thuộc hồ sơ đã theo dõi đi qua `ConversationAiMonitor`; SMS khác đi qua `AiOnlyMessageWorker`. Các SMS riêng lẻ được nối hàng bằng `APPEND_OR_REPLACE`, tránh tin mới ghi đè tin đang chờ.
- Thông báo chat mới từ các ứng dụng được hỗ trợ được phân luồng tự động: thread đã theo dõi đi qua `ConversationAiMonitor`; thread chưa theo dõi dùng `AiOnlyMessageWorker` với ngữ cảnh các tin gần đây của cùng cuộc trò chuyện.
- Accessibility gom các node văn bản tin nhắn đang hiển thị, gồm cả phía gửi và phía nhận khi Android phơi bày được vai trò bong bóng, rồi gửi theo thread qua `/api/monitor/conversation` sau khi nhận diện được tiêu đề chat ổn định. Cơ chế này bổ sung cho thông báo, giúp đọc được tin gửi đi khi chúng xuất hiện trên màn hình.
- Ứng dụng đồng bộ đồng ý lên `POST /api/monitor/consent` trước khi gửi transcript; server yêu cầu cờ đồng ý này.
- Trong chế độ AI-only, tất cả đường cảnh báo tin nhắn tự động không dùng điểm từ quy tắc từ khóa/TFLite trên máy. Kết quả `risk_score`, tóm tắt và bằng chứng từ server cập nhật robot; mức 35–69 phát cảnh báo thận trọng, từ 70 phát cảnh báo cao. Nếu AI không có kết quả, hệ thống không quay lại luật để cảnh báo; WorkManager giữ và thử gửi lại khi có mạng.
- Nguồn tin nhắn được gắn khóa thread riêng đã băm, tránh gộp nhiều cuộc trò chuyện vào cùng khóa mặc định trên server. Trước khi tạo payload, `SensitiveDataRedactor` chạy trên thiết bị để ẩn OTP, mật khẩu/PIN, CVV/CVC, token/secret có nhãn, email, số điện thoại, CCCD/CMND, hộ chiếu, ngày sinh, số tài khoản, dãy số giống số thẻ/IBAN, tham số URL chứa token/mã, địa chỉ và tên chủ tài khoản/tên đăng nhập khi có nhãn rõ ràng. Tên người gửi được thay bằng “Bạn”, “Người gửi” hoặc nhãn nguồn chung; bộ nhớ hội thoại JSON cũng được lọc đệ quy.
- Phân tích URL là luồng riêng: khi người dùng bật đồng ý VirusTotal và đã đăng nhập, ứng dụng chỉ gửi URL tới `POST /api/scan/url`. URL có query/fragment được nhận diện chứa token, mã đăng nhập, số điện thoại, email hoặc định danh cá nhân sẽ bị bỏ qua để tránh gửi bí mật sang dịch vụ ngoài; thay vì sửa URL làm thay đổi đích quét. Quét URL tự động trong chat không dùng heuristic cục bộ để phát cảnh báo; chỉ verdict `suspicious` hoặc `malicious` từ VirusTotal mới tạo cảnh báo. Trạng thái `pending`, không phát hiện, bị giới hạn, bị bỏ qua hoặc lỗi dịch vụ chỉ cập nhật thông tin, không phát âm thanh/viền cảnh báo. Màn hình dán link thủ công vẫn giữ phân tích cục bộ để tham khảo và gọi `POST /api/scan/url` khi người dùng đã bật đồng ý.
- Màn **Phân tích nhanh (trong máy)** và màn **Phân tích nội dung bằng AI** thủ công chưa được chuyển sang AI-only. Trên server hiện tại, `/api/analyze/text` còn trộn 70% điểm AI với 30% heuristic; khi AI không sẵn sàng thì trả về điểm heuristic. Đây là ngoài phạm vi thử nghiệm cảnh báo tự động.
- Phân tích cuộc gọi, video/deepfake và các chức năng khác không thuộc thí nghiệm này.

## Robot nổi – mức an toàn

- Trong **Cài đặt bảo vệ → Cảnh báo nâng cao**, bật **Robot nổi – mức an toàn**.
- Robot dùng lại composable `RobotMascot` của app, có thể kéo thả trên màn hình; chạm robot để mở menu, xem trạng thái và bấm **Mở ScamShield**.
- Cửa sổ nổi chạy qua `TYPE_ACCESSIBILITY_OVERLAY` của `ChatAccessibilityService`. Vì vậy cần bật dịch vụ ScamShield trong cài đặt Trợ năng; không cần thêm quyền `SYSTEM_ALERT_WINDOW` riêng cho robot này.
- Trạng thái tự cập nhật sau kết quả AI hội thoại/tin nhắn và các cảnh báo cục bộ. Ngưỡng AI: dưới 35 là “chưa thấy dấu hiệu rủi ro”, 35–69 là “đáng ngờ”, từ 70 là “nguy cơ cao”.
- Nếu chưa có dữ liệu, robot hiển thị “Chưa có kết quả”. Trạng thái chỉ mô tả nội dung mới nhất đã phân tích, không chứng minh toàn bộ điện thoại hoặc mọi cuộc trò chuyện đều an toàn.
- Tắt công tắc trong Cài đặt để ẩn robot. Khi tắt dịch vụ Trợ năng, cửa sổ nổi cũng không còn được hiển thị.

## Ngưỡng cảnh báo AI

- AI score 35–69: cảnh báo mức thận trọng.
- AI score từ 70: cảnh báo mức cao.
- Dưới 35: không phát cảnh báo.

Với thread được theo dõi, cơ chế chống cảnh báo lặp và cảnh báo khi mức rủi ro tăng của `ConversationAiMonitor` được giữ nguyên. Với tin nhắn đơn lẻ, worker chống cảnh báo trùng theo nội dung và thread.

## Lưu ý dữ liệu và giới hạn

- Mã nguồn server `scamsheildserver12/server.py` hiện được kiểm tra có lưu nội dung vào bảng `monitor_messages`, giới hạn giữ 1.000 tin mới nhất trên mỗi thread. Cần xác nhận server triển khai đang dùng đúng phiên bản này và chính sách lưu/xóa dữ liệu trước khi thử với hội thoại thật. Nên dùng nội dung giả lập hoặc nội dung đã được phép chia sẻ.
- AI-only phụ thuộc mạng, đăng nhập, quota và nhà cung cấp AI đang cấu hình ở server. Nếu `AI_PROVIDER=rules`, thiếu khóa Gemini/Ollama hoặc AI không trả JSON hợp lệ, endpoint hội thoại trả lỗi; sẽ không có cảnh báo dự phòng bằng quy tắc.
- Tin nhắn đơn lẻ có thể thiếu ngữ cảnh; nên kiểm thử theo chuỗi hội thoại khi có thể.
- “Mọi tin nhắn” ở đây có nghĩa là mọi SMS đến được Android chuyển cho receiver và mọi nội dung chat mà nguồn thông báo/Trợ năng thực sự cung cấp. Đây không phải quyền đọc cơ sở dữ liệu riêng của các ứng dụng chat: thông báo có thể ẩn/bỏ bớt nội dung, còn Accessibility chỉ đọc text node đang hiển thị và cần tiêu đề chat nhận diện ổn định. Nếu ứng dụng không phát thông báo và nội dung không hiện trên màn hình, ScamShield không thể thu thập tin đó.
- Bộ lọc dữ liệu nhạy cảm dựa trên mẫu và chỉ là biện pháp giảm thiểu rủi ro, không phải DLP hoàn chỉnh; tên riêng, địa chỉ hoặc mã bí mật viết tự do có thể không được nhận diện. Các bản gốc vẫn được lưu cục bộ trong hồ sơ theo dõi; server chỉ nhận bản đã lọc qua các luồng AI này. Không gửi hội thoại thật có thông tin nhạy cảm nếu chưa kiểm tra nội dung và chính sách lưu trữ của máy chủ. Không gửi hội thoại thật có thông tin nhạy cảm nếu chưa kiểm tra nội dung và chính sách lưu trữ của máy chủ.
- Nên ghi lại false positive, false negative, precision, recall, F1, độ trễ cảnh báo, tỷ lệ lỗi API và số lần phân tích trùng.
- Chưa thể xem đây là bản phát hành: cần build Android và kiểm thử thiết bị thực tế trước.
