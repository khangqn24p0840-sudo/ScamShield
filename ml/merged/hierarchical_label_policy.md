# ScamShield – Quy tắc gán nhãn phân loại hai tầng

## Mục tiêu
- Tầng 1: phân biệt `legitimate`, `spam`, `scam`.
- Tầng 2: chỉ chạy với mẫu đã xác nhận là `scam`; gồm `phishing`, `financial_scam`, `job_scam`, `impersonation_scam`.
- Không sử dụng lớp dự phòng `other_scam`. Nếu mẫu lừa đảo không phù hợp rõ với bốn nhóm trên, đặt `review_status=uncertain` để chờ rà soát hoặc mở rộng taxonomy sau này.
- Tầng 2 không chạy với `legitimate` hoặc `spam`.

## Quy tắc tầng 1

| Nhãn | Ý nghĩa |
|---|---|
| legitimate | Thông báo, giao dịch hoặc dịch vụ hợp pháp; nội dung người nhận có lý do hợp lý để mong đợi. |
| spam | Tin quảng cáo hoặc tin rác không mong muốn nhưng chưa có bằng chứng lừa đảo. |
| scam | Có dấu hiệu gian dối nhằm chiếm đoạt tiền, thông tin, tài khoản, quyền truy cập hoặc khiến người nhận thực hiện hành động gây hại. |

Quảng cáo thương mại có thể là legitimate hoặc spam tùy tính chất và sự đồng ý nhận tin; không tự động là scam. Quảng cáo khoản vay không tự động là financial_scam. Không kết luận scam chỉ vì có URL, số điện thoại, OTP hoặc giọng điệu khẩn cấp.

## Quy tắc tầng 2

| Nhãn | Chỉ gán khi nội dung hỗ trợ mục đích chính |
|---|---|
| phishing | Dụ cung cấp OTP, mật khẩu, thông tin đăng nhập, dữ liệu tài khoản hoặc truy cập trang/ứng dụng giả để chiếm quyền. |
| financial_scam | Dụ chuyển tiền, trả phí trước, nộp tiền, thanh toán khoản nợ giả, tham gia đầu tư giả hoặc chiếm đoạt tài sản. |
| job_scam | Tuyển dụng, việc làm hoặc nhiệm vụ giả để thu phí, tiền nạp, đặt cọc hoặc chiếm đoạt tiền/thông tin. |
| impersonation_scam | Mạo danh cơ quan, tổ chức, ngân hàng, đơn vị giao hàng hoặc cá nhân để dựng tình huống giả/gây áp lực, khi chưa có mục tiêu cụ thể hơn phù hợp với lớp khác. |

### Chọn một lớp tầng 2
Chọn theo mục tiêu chính, không theo từ khóa nổi bật. Khi nhiều dấu hiệu cùng xuất hiện, ưu tiên:
1. job_scam: mục đích chính là dụ tham gia công việc/nhiệm vụ giả.
2. phishing: mục đích chính là lấy thông tin xác thực hoặc quyền truy cập tài khoản.
3. financial_scam: mục đích chính là lấy tiền, phí, chuyển khoản, đặt cọc hoặc tiền đầu tư.
4. impersonation_scam: mạo danh là thủ đoạn trung tâm nhưng chưa xác định mục tiêu cụ thể hơn.

Nếu không thể xác định mục tiêu chính hoặc không thuộc bốn nhóm trên, đặt `review_status=uncertain`, để trống nhãn tầng 2; không ép vào một lớp gần giống.

## Cách rà soát
1. Giữ `current_binary_label` và `proposed_*` để tham khảo; chúng không phải nhãn đã xác minh.
2. Điền `final_stage1_label` bằng `legitimate`, `spam` hoặc `scam`.
3. Nếu `final_stage1_label=scam`, điền `final_stage2_label` bằng một trong bốn lớp tầng 2.
4. Nếu `final_stage1_label` là `legitimate` hoặc `spam`, để `final_stage2_label` trống.
5. Chỉ đặt `review_status=confirmed` khi có đủ căn cứ; nếu chưa rõ, dùng `pending_review` hoặc `uncertain`.
6. Không tự tạo nhãn chỉ để cân bằng số lượng lớp.

## Lưu ý dữ liệu
- Chỉ dùng các dòng `confirmed` để huấn luyện.
- Giữ tập external test riêng, không nhập vào train.
- Mẫu do người dùng đóng góp phải được ẩn danh, có sự đồng ý sử dụng và được rà soát trước khi xác nhận nhãn.
