# ScamShield – Đóng góp mẫu lừa đảo từ người dùng

Người dùng có thể đóng góp tin nhắn đáng ngờ để giúp ScamShield nhận biết những biến thể và tình huống lừa đảo mới. Mẫu do người dùng báo cáo **không tự động trở thành mẫu lừa đảo đã xác minh**.

## 1. Nhóm nghi ngờ

Chọn một nhóm nếu nội dung có căn cứ phù hợp:
- `phishing`: dụ lấy OTP, mật khẩu, thông tin tài khoản hoặc quyền truy cập.
- `financial_scam`: dụ chuyển tiền, nộp phí, đầu tư giả hoặc chiếm đoạt tài sản.
- `job_scam`: tuyển dụng/nhiệm vụ giả để lấy tiền hoặc dữ liệu.
- `impersonation_scam`: mạo danh cơ quan, tổ chức, thương hiệu hoặc người quen.
- `unsure`: chưa biết thuộc nhóm nào hoặc chưa đủ căn cứ.

ScamShield hiện **không có lớp `other_scam`**. Nếu gặp một tình huống đáng ngờ không phù hợp rõ với bốn nhóm trên, chọn `unsure`. Người rà soát sẽ kiểm tra và giữ mẫu ở trạng thái chưa xác định nếu không đủ căn cứ; không ép mẫu vào nhóm gần giống.

## 2. Bảo vệ riêng tư trước khi gửi

**Không gửi dữ liệu nguyên bản có thông tin cá nhân hoặc bí mật.** Trước khi điền mẫu:
- Xóa tên thật, số điện thoại, email, địa chỉ, số CCCD, số tài khoản/thẻ và mã giao dịch.
- Xóa OTP, mật khẩu, mã xác thực, mã QR, nội dung thông báo ngân hàng có số dư/giao dịch cá nhân.
- Thay đường dẫn đầy đủ bằng `[URL]`; không cần mở hoặc truy cập liên kết đáng ngờ.
- Có thể thay người nhận/người gửi bằng `[PERSON_A]`, `[PERSON_B]`; thay số tiền cụ thể bằng `[MONEY]` nếu nó có thể nhận diện giao dịch.
- Chỉ gửi phần văn bản cần thiết để hiểu hành vi; không gửi toàn bộ lịch sử trò chuyện nếu không cần thiết.

Nếu không thể xóa các thông tin trên an toàn, **không gửi mẫu đó**.

## 3. Cách điền template

Mở `user_contributed_scam_template.csv` bằng Excel và điền:

| Cột | Nội dung |
|---|---|
| submission_id | Mã tự đặt, duy nhất, ví dụ USER-0001 |
| content_redacted | Nội dung đã xóa thông tin nhận diện |
| suspected_category | `phishing`, `financial_scam`, `job_scam`, `impersonation_scam` hoặc `unsure` |
| why_suspicious | Vì sao bạn nghĩ tin nhắn đáng ngờ |
| context_without_personal_data | Ngữ cảnh không chứa thông tin cá nhân, nếu cần |
| consent_to_use_for_training | Điền `yes` chỉ khi đồng ý cho dùng bản đã ẩn danh để huấn luyện |
| pii_removed | Điền `yes` sau khi đã kiểm tra và xóa thông tin cá nhân/bí mật |

Chỉ gửi nội dung mà bạn có quyền chia sẻ. Không gửi thông tin của người khác nếu chưa được phép.

## 4. Quy trình kiểm duyệt

1. Script kiểm tra consent và các trường bắt buộc, sau đó thay thế một số mẫu PII phổ biến bằng placeholder.
2. Mẫu được đưa vào hàng đợi `pending_review`, không được tự động đánh dấu `confirmed`.
3. Người rà soát đọc nội dung đã ẩn danh, xác minh có đủ căn cứ là scam hay không và chọn một trong bốn lớp hiện có.
4. Chỉ mẫu đã được xác minh, có consent và đã loại PII mới được nhập vào tập huấn luyện.
5. Mẫu chưa đủ căn cứ hoặc không thuộc rõ bốn lớp phải để `uncertain`, không ép nhãn.
6. Mẫu trùng lặp hoặc gần trùng lặp được giữ cùng một nhóm khi chia train/validation/test.

## 5. Chạy công cụ

Đặt file người dùng điền tên `user_contributed_scam_submissions.csv` trong thư mục `ml/merged/`.

Tạo hàng đợi kiểm duyệt:

```powershell
python ml\merged\prepare_user_contributions.py
```

Sau khi người rà soát điền nhãn cuối trong `user_contribution_review_queue.csv`:
- `final_stage1_label`: legitimate / spam / scam
- `final_stage2_label`: một trong bốn lớp scam nếu tầng 1 là scam; để trống nếu không
- `review_status`: confirmed chỉ khi đã xác minh

Chỉ khi đã kiểm tra kỹ mới nhập các mẫu confirmed:

```powershell
python ml\merged\prepare_user_contributions.py --merge-confirmed
```

Lệnh merge kiểm tra consent, pii_removed, cấu trúc nhãn và trùng lặp chính xác trước khi cập nhật `hierarchical_label_review_autolabeled.csv`.
