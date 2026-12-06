# Nguồn dữ liệu mới và mức độ sẵn sàng cho ScamShield

Ngày rà soát: 2026-12-05.

## Nguồn SMS đang dùng

trannguyenthaituan251209/vietnamese_sms_dataset công bố Vietnamese Quality-Assured SMS Dataset (2026), mô tả SMS đời thực được người đóng góp đồng ý cung cấp và ẩn danh; nhãn gốc là 0 = legitimate và 1 = spam/scam. Nhánh ml/merged đang dùng một phần train.csv cho huấn luyện và giữ 227 mẫu từ test.csv làm external test riêng. Xem supplemental_source_report.md. Nhãn gốc chủ yếu là nhị phân, không đủ để tự suy ra mọi scam subtype.

## Nguồn mới tìm được

| Nguồn | Dữ liệu | Mức xác minh | Cách dùng phù hợp |
|---|---|---|---|
| PhishVN v5 (16-11-2026) | 53.116 URL; lõi gold/silver 18.997 URL gồm 2.587 phishing và 16.410 benign; phần mở rộng 34.119 URL cộng đồng/feed | URL-level; tách gold/silver/bronze | Dùng cho bộ phát hiện danh tiếng/đặc trưng URL riêng, không trộn vào SMS text classifier |
| VNPhish (Hugging Face) | 2.097 tin nhắn tiếng Việt thuộc bank impersonation, task scam, Zalo social engineering và benign | README ghi rõ tin nhắn synthetic, sinh từ cảnh báo công khai | Không tính là dữ liệu thật; chỉ có thể dùng riêng làm augmentation/stress-test |
| Vietnamese SMS Dataset (2026) | SMS thực tế đã ẩn danh, theo mô tả tác giả có consent; nhãn nguồn 0/1 | Nguồn mô tả quy trình người đóng góp; nhãn subtype còn hạn chế | Giữ đúng split gốc; không chuyển nhãn nhị phân thành subtype nếu nội dung không chứng minh |

## Kết luận về yêu cầu dữ liệu thật

Hiện chưa tìm được tập công khai có SMS/chat tiếng Việt đời thực, xác minh độc lập, có nhãn rõ ràng cho cả impersonation_scam và job_scam. Không có căn cứ để tự bổ sung các mẫu “thật” bằng cách tạo văn bản hoặc gán nhãn chỉ từ URL.

Trong dữ liệu ScamShield đã rà soát, hai lớp hiếm hiện có:
- job_scam: 12 confirmed.
- impersonation_scam: 7 confirmed.
- phishing: 33 confirmed.

Muốn tăng hai lớp đầu mà vẫn giữ tiêu chuẩn dữ liệu thật, cần thêm bản ghi có consent, đã ẩn danh và có bằng chứng xác minh độc lập. user_contributed_scam_template.csv và user_contribution_guidelines.md là đường nhập; mẫu mới mặc định pending_review.

## External test

hierarchical_external_test_review.csv giữ 227 mẫu ngoài. Nhãn nguồn 0/1 dùng được cho external binary evaluation (legitimate vs spam/scam), nhưng không chứng minh scam-only recall. 17 mẫu uncertain_spam bị loại khỏi đánh giá ba lớp; vẫn giữ trong binary test.
