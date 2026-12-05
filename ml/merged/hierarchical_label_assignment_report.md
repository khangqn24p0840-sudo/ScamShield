# Báo cáo gắn nhãn sơ bộ – ScamShield hai tầng

Nhánh: ml-data-merge-2026-12-05.

## Trạng thái rà soát hiện tại

Nguồn train: hierarchical_label_review_autolabeled.csv (2.275 bản ghi). Chỉ review_status=confirmed được phép tham gia huấn luyện.

| Trạng thái | Số dòng | Cách sử dụng |
|---|---:|---|
| confirmed | **1.640** | Được phép dùng train sau kiểm tra tự động |
| pending_review | **100** | Chưa dùng train; cần bằng chứng/nguồn gốc |
| uncertain | **535** | Chưa dùng train; chưa đủ căn cứ |
| **Tổng** | **2.275** | |

### Tầng 1 – 1.640 dòng confirmed

| Nhãn | Số dòng |
|---|---:|
| legitimate | 901 |
| spam | 594 |
| scam | 145 |

### Tầng 2 – 145 dòng scam confirmed

| Nhãn | Số dòng |
|---|---:|
| financial_scam | 93 |
| phishing | 33 |
| job_scam | 12 |
| impersonation_scam | 7 |

Không còn lớp other_scam. Giá trị nguồn source_category=other_scam chỉ là thông tin xuất xứ, không phải nhãn mô hình.

## Kiểm tra các mẫu chưa xác định

- 100 mẫu pending: 78 mẫu là đòi nợ cần xác minh khoản nợ/người gửi; 22 mẫu là chào mời đầu tư chưa đủ bằng chứng.
- 535 mẫu uncertain: 278 mẫu nguồn ghi phishing nhưng văn bản chưa thể hiện việc lấy OTP/đăng nhập/quyền truy cập; các nhóm còn lại gồm vay/nợ, nhãn nhị phân chưa phân biệt legitimate/spam và thiếu ngữ cảnh.
- Không tự đổi những mẫu này thành confirmed. audit_hierarchical_labels.py sinh hàng đợi rà soát có cột required_evidence; không sửa nhãn.

## External test – giữ riêng hoàn toàn

External test có **227** dòng, lấy từ split test.csv và không nhập vào train:
- 191 nhãn gốc 0 (legitimate).
- 36 nhãn gốc 1 (spam/scam): 8 promotion_spam, 3 scam_loan, 5 other_scam, 3 phishing, 17 uncertain_spam.

Tập này hỗ trợ đánh giá nhị phân độc lập (spam hoặc scam được tính là positive). Đây là recall của nhóm spam/scam gộp, không phải scam-only recall. Đánh giá ba lớp chi tiết dùng 210 mẫu có category ánh xạ được; 17 uncertain_spam chỉ nằm trong đánh giá nhị phân. Không có external rows nào dùng train hoặc chọn threshold.

## Giới hạn dữ liệu thật

Nguồn SMS hiện có được tác giả mô tả là tin nhắn thực tế đã ẩn danh và đóng góp có consent, nhưng nhãn nguồn chủ yếu là binary. Chưa tìm thấy tập công khai đủ căn cứ cho SMS tiếng Việt đời thực có nhãn chi tiết job_scam và impersonation_scam. Không dùng dữ liệu synthetic để tuyên bố đã bổ sung dữ liệu thật.

## Tiêu chí trước khi xuất TFLite

Pipeline áp dụng cổng cứng:
- Stage 1 test Macro-F1 ≥ 0,90 và scam recall ≥ 0,90.
- Stage 2 test Macro-F1 ≥ 0,80.
- Recall từng lớp Stage 2 ≥ 0,70.
- Mỗi lớp Stage 2 có ít nhất 20 mẫu độc lập trong hold-out test.
- End-to-end exact subtype recall ≥ 0,80.

Nếu bất kỳ điều kiện nào không đạt, --export-tflite bị chặn. Đây là chủ ý để không đưa mô hình có lớp hiếm thiếu kiểm chứng lên điện thoại. Android chưa được thay đổi cho đến khi cổng này đạt và có bài test thiết bị thực tế.
