# Robot nổi phân tích nhanh bằng ảnh chụp màn hình

## Hành vi

- Robot là một cửa sổ nổi độc lập. Khi thu gọn, cửa sổ chỉ có kích thước bằng robot; khi mở, cửa sổ mở rộng theo menu để tránh một lớp trong suốt lớn chặn thao tác trên ứng dụng bên dưới.
- Menu có ba nút: **Tin nhắn nhanh**, **Phân tích ảnh**, **Kiểm tra URL**. Các nút xuất hiện theo cung và tự đổi phía mở khi robot nằm gần mép phải.
- Kéo và chạm chỉ được xử lý bằng `pointerInput` trên riêng robot. Không gắn `setOnTouchListener` lên toàn bộ `ComposeView`.
- Robot không dùng Accessibility để đọc cây giao diện. Mỗi thao tác phân tích tạo một yêu cầu chụp riêng; robot ẩn trước khi frame được lấy. VirtualDisplay dùng `surface = null` lúc rảnh, chỉ gắn ImageReader khi người dùng bấm nút, sau một frame thì tháo surface để dừng capture.

## Ba chức năng

1. **Tin nhắn nhanh:** OCR từ screenshot bằng ML Kit Text Recognition, sau đó dùng `ScamDetector` / TFLite ngay trên máy. Nội dung OCR và ảnh không được gửi tới server.
2. **Phân tích ảnh:** nén screenshot thành JPEG và gửi qua `POST /api/analyze/media`. Cần đăng nhập. Ảnh chụp màn hình sẽ có thể chứa nội dung đang hiển thị; chỉ bấm khi bạn đồng ý gửi ảnh đó tới máy chủ.
3. **Kiểm tra URL:** OCR URL từ screenshot và chạy `linkCheck` trên máy. Nếu người dùng đã bật tùy chọn VirusTotal riêng và đã đăng nhập, URL được gửi qua `POST /api/scan/url`; query string và fragment bị loại bỏ trước khi upload. ScamShield không mở link.

## Quyền và xung đột dịch vụ

- Cần quyền hiển thị trên ứng dụng khác và màn hình xác nhận chia sẻ màn hình của Android. Người dùng phải chấp thuận mỗi lần bắt đầu một phiên MediaProjection.
- Robot và dịch vụ phân tích video call hiện tại không chạy đồng thời vì Android chỉ cho phép quản lý một luồng MediaProjection cho tính năng này; tắt một dịch vụ trước khi mở dịch vụ kia.
- Dịch vụ robot giữ thông báo foreground có hành động tắt. Dừng robot sẽ tháo cửa sổ, dừng MediaProjection, đóng ImageReader và giải phóng VirtualDisplay.
- Không thay đổi hoặc xóa dịch vụ Accessibility hiện có. Ba chức năng robot không gọi, không đăng ký và không phụ thuộc dịch vụ đó.

## Phiên bản

ScamShield 4.21 (versionCode 26). Build kiểm tra qua GitHub Actions trước khi merge.

## Cập nhật nhận diện hội thoại và góp ý cảnh báo

- Phân tích nhập thủ công và nút Tin nhắn nhanh sử dụng `ScamDetector.analyzeConversation`, không chỉ chấm điểm từng câu riêng.
- Nhận diện lời kể khẩu ngữ như "họ kêu t truy cập link rồi chuyển mã OTP", đồng thời vẫn kiểm tra yêu cầu hành động mới nằm ngoài phần lời kể.
- Thêm bộ kiểm thử biến thể cho tour/đặt cọc/giữ chỗ/chuyển khoản/tài khoản/link và kiểm thử câu kể lại OTP.
- Cảnh báo do robot tạo có hai nút góp ý **Đúng** và **Không đúng**. Phản hồi chỉ lưu metadata (event ID, nhóm cảnh báo, mức tin cậy, lựa chọn, thời điểm) trên thiết bị. Không lưu ảnh, OCR transcript hay tin nhắn gốc.
- Góp ý không tự thay đổi model, ngưỡng hoặc dữ liệu huấn luyện. Mẫu chỉ được đưa vào quy trình đánh giá/huấn luyện ngoại tuyến sau khi có bằng chứng riêng, đồng ý lưu nội dung, rà soát nhãn và kiểm tra quyền riêng tư.


## Giao diện Menu hỗ trợ kiểu Samsung Assistant menu

- Robot là nút nổi duy nhất để mở/đóng bảng hỗ trợ.
- Khi mở, hiển thị một thẻ công cụ bo góc, nền xanh đậm, cao hết vùng mở rộng, gồm đúng ba hàng: Tin nhắn nhanh, Phân tích ảnh, Kiểm tra URL.
- Bảng nằm ở phía đối diện robot; tự lật trái/phải khi robot kéo gần mép màn hình.
- Robot được giữ nguyên vị trí trong lúc cửa sổ WindowManager nở ra/co lại; bảng tự căn trên/giữa/dưới theo khoảng trống dọc.
- Menu đóng: cửa sổ chỉ bằng kích thước robot 64dp; vùng trống không nằm trong cửa sổ overlay. Khi mở, panel và robot ghép sát nhau để hạn chế vùng trong suốt bị bắt chạm.
- Drag/tap tiếp tục chỉ gắn vào pointerInput của robot. Mỗi hàng công cụ có clickable riêng; không dùng setOnTouchListener trên ComposeView.


## Kéo robot vào vùng X để tắt
- Khi người dùng bắt đầu kéo robot, một biểu tượng X màu đỏ xuất hiện ở giữa cạnh dưới màn hình.
- Lớp X là một cửa sổ overlay riêng có cờ `FLAG_NOT_TOUCHABLE`, chỉ hiển thị và không nhận/chặn sự kiện chạm.
- Khi tâm robot đi vào vùng đích, X đổi màu/kích thước và hiện “Thả để tắt”.
- Khi thả trong vùng đích, dịch vụ dừng, cửa sổ robot và X được tháo, MediaProjection/VirtualDisplay/ImageReader được giải phóng qua `onDestroy()`.
- Nếu thả ngoài vùng đích, robot tiếp tục hoạt động như bình thường.
