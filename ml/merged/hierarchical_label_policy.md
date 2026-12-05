# ScamShield – Quy tắc gán nhãn phân loại hai tầng

## Mục tiêu
- Tầng 1: phân biệt legitimate, spam, scam.
- Tầng 2: chỉ chạy với mẫu đã xác nhận là scam; gồm phishing, financial_scam, job_scam, impersonation_scam, other_scam.
- Đây là phân loại phân cấp. Tầng 2 không chạy với legitimate hoặc spam.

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
| other_scam | Lừa đảo đã xác minh nhưng không thuộc bốn nhóm trên. |

### Chọn một lớp tầng 2
Chọn theo mục tiêu chính, không theo từ khóa nổi bật. Khi nhiều dấu hiệu cùng xuất hiện, dùng thứ tự phân xử:
1. job_scam: mục đích chính là dụ tham gia công việc/nhiệm vụ giả.
2. phishing: mục đích chính là lấy thông tin xác thực hoặc quyền truy cập tài khoản.
3. financial_scam: mục đích chính là lấy tiền, phí, chuyển khoản, đặt cọc hoặc tiền đầu tư.
4. impersonation_scam: mạo danh là thủ đoạn trung tâm nhưng chưa xác định mục tiêu cụ thể hơn.
5. other_scam: trường hợp còn lại đã có căn cứ là scam.

Nếu không thể xác định mục tiêu chính, đặt review_status=uncertain, không ép nhãn.

## Cách rà soát hierarchical_label_review.csv
1. Giữ current_binary_label và proposed_* để tham khảo; chúng không phải nhãn đã xác minh.
2. Điền final_stage1_label bằng legitimate, spam hoặc scam.
3. Nếu final_stage1_label=scam, bắt buộc điền final_stage2_label bằng một trong năm lớp tầng 2.
4. Nếu final_stage1_label là legitimate hoặc spam, để final_stage2_label trống.
5. Chỉ đặt review_status=confirmed khi nội dung đã được kiểm tra và có đủ căn cứ. Nếu chưa chắc, đặt uncertain và ghi lý do trong review_notes.
6. Không đổi nhãn chỉ vì mô hình dự đoán sai. Lỗi mô hình là tín hiệu để điều tra, không phải bằng chứng nhãn gốc sai.

## Cột trong bảng rà soát
- review_id: mã dòng.
- content: nội dung tin nhắn.
- source, source_category: nguồn và danh mục cũ.
- current_binary_label: nhãn nhị phân cũ, giữ nguyên để đối chiếu.
- proposed_stage1_label, proposed_stage2_label: gợi ý ban đầu, không phải ground truth.
- final_stage1_label, final_stage2_label: nhãn mới sau xác minh.
- review_priority: P1, P2, P3.
- review_status: pending_review, pending_subtype, confirmed hoặc uncertain.
- review_reason, review_notes: lý do và ghi chú.

## Chống rò rỉ dữ liệu
- Không đưa validation_binary.csv, test_binary.csv, test_adversarial_binary.csv, external_test_binary.csv hoặc external_robustness_variants.csv vào tập huấn luyện.
- Nếu cùng một tin nhắn hoặc biến thể gần giống nhau xuất hiện ở nhiều tập, gom chúng cùng một nhóm trước khi chia train/validation/test.
- Không gọi một tập test là độc lập nếu đã dùng nó để chọn nhãn, chỉnh mô hình hoặc chọn ngưỡng.

## Trạng thái hiện tại
Toàn bộ dòng trong bảng rà soát đang chờ xác minh. Không có nhãn mới nào được tự động xác nhận. Các nhóm scam_loan, other_scam và binary_only được ưu tiên vì danh mục cũ không đủ tin cậy để ánh xạ thẳng sang taxonomy mới.


## Dữ liệu do người dùng đóng góp

Người dùng có thể đóng góp mẫu đã ẩn danh để mở rộng dữ liệu, nhất là các tình huống mới có thể thuộc `other_scam`.

- Mẫu người dùng gửi chỉ là **ứng viên cần rà soát**, không phải nhãn đúng đã xác minh.
- `other_scam` chỉ dùng khi đã có căn cứ là scam và không phù hợp với bốn nhóm còn lại.
- Bắt buộc có `consent_to_use_for_training=yes` và `pii_removed=yes`.
- Không nhận OTP, mật khẩu, mã xác thực, số tài khoản/thẻ, số điện thoại, email, địa chỉ, QR hoặc đường dẫn đầy đủ.
- Mẫu mới được tạo ở trạng thái `pending_review`. Người rà soát phải tự xác minh và điền nhãn cuối; không dùng nhãn người gửi tự chọn làm ground truth.
- Chỉ dòng `confirmed` mới được nhập vào dữ liệu huấn luyện. Mẫu trùng nội dung nhưng khác nhãn phải được xử lý thủ công.
- Quy trình chi tiết và file mẫu nằm trong `user_contribution_guidelines.md` và `user_contributed_scam_template.csv`.
