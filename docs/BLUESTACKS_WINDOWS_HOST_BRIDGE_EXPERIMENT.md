# Thử nghiệm đọc cửa sổ Windows từ ScamShield chạy trong BlueStacks

## Mục tiêu đã chốt

- Giao diện chính vẫn là ứng dụng Android ScamShield đang chạy bên trong BlueStacks.
- Không chuyển ScamShield thành một ứng dụng Windows có giao diện riêng.
- ScamShield phải nhận diện và phân tích nội dung của cửa sổ ứng dụng Windows bên ngoài BlueStacks (ví dụ cửa sổ đang hoạt động trên desktop).
- Khi người dùng thu nhỏ cửa sổ ScamShield/BlueStacks, giám sát vẫn tiếp tục trong phiên đã bật.
- Khi người dùng tắt tính năng giám sát hoặc thoát hẳn ScamShield, capture phải dừng và tài nguyên phải được giải phóng.
- Không tự đọc mọi cửa sổ đang mở. Chỉ đọc cửa sổ desktop đang hoạt động hoặc cửa sổ mà người dùng đã chủ động chọn, ngoại trừ cửa sổ BlueStacks/ScamShield và chính helper.

## Giới hạn nền tảng

Ứng dụng Android chạy trong BlueStacks chỉ có quyền truy cập Android guest display và các API Android được giả lập. Android MediaProjection/Accessibility bên trong guest không thể tự đọc desktop Windows bên ngoài cửa sổ BlueStacks. Cấp quyền Accessibility trong Android guest cũng không cấp quyền Windows UI Automation.

Vì vậy không thể thực hiện yêu cầu chỉ bằng APK Android. Muốn đọc cửa sổ host Windows, bắt buộc phải có một thành phần nhỏ chạy ở phía Windows. Thành phần này là **host bridge**, không phải một giao diện ScamShield Windows thứ hai.

Android guest cũng không có cơ chế chung để tự khởi chạy tùy ý một tiến trình Windows trên máy chủ. Vì vậy host bridge phải được khởi động/đăng ký riêng ở Windows (có thể là helper không giao diện chạy nền và chỉ ở trạng thái chờ khi ScamShield chưa kết nối). Không thể vừa không có bất kỳ tiến trình Windows nào, vừa yêu cầu APK Android đọc trực tiếp desktop host.

## Kiến trúc đề xuất

1. **Android ScamShield (trong BlueStacks)**
   - Bổ sung màn hình/công tắc bật giám sát desktop Windows.
   - Khi bật, giữ kết nối tới host bridge bằng một service phù hợp với vòng đời Android.
   - Khi Activity bị thu nhỏ, service tiếp tục duy trì phiên; hiển thị trạng thái đang giám sát.
   - Khi người dùng tắt giám sát hoặc app thoát, gửi lệnh dừng và đóng kết nối.
   - Nhận text/OCR và đưa vào cùng pipeline ScamDetector.analyzeConversation hiện có; không tạo một bộ kết luận riêng.

2. **Windows host bridge (không có cửa sổ giao diện)**
   - Tiến trình nhẹ, không tạo cửa sổ ứng dụng; có thể chạy dạng trayless helper/service.
   - Có thể nằm chờ ở trạng thái idle, nhưng chỉ capture khi nhận được phiên giám sát hợp lệ từ ScamShield trong BlueStacks.
   - Dùng Windows UI Automation để lấy nội dung có cấu trúc từ cửa sổ được phép đọc.
   - Khi UI Automation không cung cấp nội dung (canvas, video, nội dung custom-drawn…), dùng Windows Graphics Capture cho đúng cửa sổ đã chọn/đang hoạt động và OCR cục bộ.
   - Gửi text đã nhận dạng về Android qua kênh LAN/loopback phù hợp với mạng BlueStacks; phải kiểm thử đường truyền thực tế thay vì giả định localhost của guest trỏ đến host.
   - Ngắt capture khi mất heartbeat/kết nối, người dùng tắt tính năng, hoặc cửa sổ mục tiêu không còn hợp lệ.

3. **Quản lý vòng đời**
   - Thu nhỏ ScamShield: giữ giám sát; không dừng bridge.
   - Tắt công tắc: dừng capture ngay.
   - Thoát/force-stop Android app hoặc BlueStacks: bridge mất heartbeat và tự dừng capture sau timeout ngắn.
   - Thoát Windows: tiến trình bridge kết thúc cùng hệ điều hành.

## Quyền riêng tư và an toàn

- Phiên capture phải có dấu hiệu rõ ràng trên giao diện ScamShield trong BlueStacks.
- Chỉ đọc cửa sổ đang được chọn/hoạt động; không quét toàn bộ desktop hoặc lưu lịch sử hình ảnh.
- Mặc định OCR và phân tích ở máy; không gửi screenshot hoặc nội dung OCR lên server nếu chưa có lựa chọn đồng ý riêng.
- Không capture mật khẩu, trường nhập nhạy cảm, cửa sổ bảo mật hoặc nội dung mà Windows đánh dấu không cho capture.
- Không tự click, nhập liệu, điều khiển hoặc thay đổi nội dung ứng dụng Windows.
- Có nút dừng khẩn cấp trong ScamShield; bridge phải dừng khi mất kết nối.

## Thứ tự triển khai thử nghiệm

1. Làm prototype Windows host bridge chỉ đọc title + text từ cửa sổ foreground bằng UI Automation; loại trừ BlueStacks.
2. Kiểm thử trao đổi text một chiều từ Windows host bridge sang APK trong BlueStacks.
3. Gắn text vào pipeline phân tích hiện hữu của ScamShield và hiển thị cảnh báo trong app.
4. Bổ sung capture + OCR cho ứng dụng không expose text qua UI Automation.
5. Kiểm tra vòng đời: thu nhỏ, khôi phục, tắt switch, force-stop APK, đóng BlueStacks và mất mạng.

## Điều kiện chưa được giả định

- Không giả định mọi ứng dụng Windows đều expose text qua UI Automation.
- Không giả định BlueStacks guest truy cập host bằng localhost; phải kiểm thử mạng BlueStacks.
- Không tuyên bố đã đọc được các cửa sổ host cho đến khi kiểm thử trên Windows thực tế.
- Một số cửa sổ được bảo vệ, chạy ở quyền khác, hoặc ứng dụng render nội dung riêng có thể không cho đọc/capture đầy đủ.
