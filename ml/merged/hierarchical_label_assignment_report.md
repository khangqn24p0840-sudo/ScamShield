# Báo cáo gắn nhãn sơ bộ – ScamShield hai tầng

Nhánh: ml-data-merge-2026-12-05.

## Trạng thái rà soát hiện tại

Nguồn train: hierarchical_label_review_autolabeled.csv (2.275 bản ghi). Chỉ review_status=confirmed được phép tham gia huấn luyện.

| Trạng thái | Số dòng | Cách sử dụng |
|---|---:|---|
| confirmed | **1.221** | Được phép dùng train sau kiểm tra tự động |
| pending_review | **100** | Chưa dùng train; cần bằng chứng/nguồn gốc |
| uncertain | **954** | Chưa dùng train; chưa đủ căn cứ |
| **Tổng** | **2.275** | |

### Tầng 1 – 1.221 dòng confirmed

| Nhãn | Số dòng |
|---|---:|
| legitimate | 901 |
| spam | 175 |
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
- 954 mẫu uncertain: 278 mẫu nguồn ghi phishing nhưng văn bản chưa thể hiện việc lấy OTP/đăng nhập/quyền truy cập; các nhóm còn lại gồm vay/nợ, nhãn nhị phân chưa phân biệt legitimate/spam và thiếu ngữ cảnh.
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


## Rà soát bổ sung ngày 2026-12-05

Đã phát hiện 419 dòng được gán spam chỉ vì nội dung có quảng cáo/khuyến mãi, trong khi dữ liệu không có thông tin người nhận đã đồng ý nhận quảng cáo hay chưa. Vì định nghĩa spam phụ thuộc tính không mong muốn, các mẫu này được chuyển về uncertain (xóa nhãn cuối, không tham gia train). Không tự suy diễn sự đồng ý hoặc không đồng ý từ nội dung. Sau rà soát: confirmed 1.221; pending_review 100; uncertain 954. Stage 1 confirmed: legitimate 901, spam 175, scam 145. Stage 2 confirmed giữ nguyên 93 financial_scam, 33 phishing, 12 job_scam, 7 impersonation_scam.


### Feasibility with the currently confirmed labels

The export gate requires at least 20 independent held-out test samples for each Stage-2 class. With a 20% test split, approximately 100 independent near-duplicate groups per class are needed before that support requirement can be met. The current confirmed totals are only 93 financial_scam, 33 phishing, 12 job_scam and 7 impersonation_scam, before near-duplicate grouping. Therefore, the current data is not sufficient to pass the Stage-2 support gate. The training/evaluation pipeline may still run for research, but TFLite export must remain blocked until additional independently confirmed examples are collected. The code now prints a class-by-class support-readiness estimate; it does not weaken the gate.


## Kết quả kiểm thử pipeline phân cấp sau sửa logic (06/12/2026)

Workflow GitHub Actions `47671392749` hoàn tất thành công cả preflight, rule-guided self-training và huấn luyện/đánh giá hai tầng. Đây là Logistic Regression phân cấp trên đặc trưng hashed unigram/bigram, **không phải PhoBERT**.

- Sau gom nhóm gần trùng, số nhóm confirmed độc lập theo Stage 2: financial_scam **45**, phishing **28**, job_scam **12**, impersonation_scam **7**.
- Tập Stage-1 test có 185 đại diện độc lập; Macro-F1 **0,8817**, scam recall **0,9474**.
- Stage-2 test có 19 scam groups; Macro-F1 **0,6568**. Support/recall lần lượt: financial_scam **9 / 1,00**; phishing **6 / 0,667**; job_scam **3 / 1,00**; impersonation_scam **1 / 0,00**.
- End-to-end exact subtype recall **0,8421**.
- Cổng xuất TFLite vẫn **blocked**: Stage-1 Macro-F1, Stage-2 Macro-F1, recall từng lớp và support độc lập chưa đạt ngưỡng.

Với test split khoảng 20%, mục tiêu 20 mẫu test độc lập/lớp cần khoảng 100 nhóm độc lập cho mỗi lớp. Ước lượng thiếu thêm: financial_scam **55**, phishing **72**, job_scam **88**, impersonation_scam **93** nhóm độc lập. Đây là ước lượng tối thiểu theo tỷ lệ chia, không phải số mẫu được phép tự gán nhãn. Không hạ cổng xuất và không dùng các bản sao gần trùng để giả tăng support.
