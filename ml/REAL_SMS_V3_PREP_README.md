# Chuẩn bị dữ liệu SMS thực tế cho ScamShield TFLite V3

## Nguồn dữ liệu

- Tên: Vietnamese Quality-Assured SMS Scam Dataset.
- Nguồn: https://github.com/trannguyenthaituan251209/vietnamese_sms_dataset
- Tệp đầu vào: full_dataset.csv.
- Giấy phép bên phát hành công bố: CC BY 4.0. Giữ thông tin ghi công khi phân phối bản đã xử lý.

## Các bước pipeline

1. Không dùng nguyên train.csv/test.csv upstream vì đã phát hiện 27 nội dung trùng chính xác giữa hai tập.
2. Gộp các bản ghi trùng sau chuẩn hóa dấu, chữ hoa/thường và khoảng trắng.
3. Gom các tin gần trùng với Jaccard token >= 0.85 vào cùng group_id.
4. Ẩn danh bổ sung email, số điện thoại Việt Nam và dãy số dài.
5. Chia lại train/validation/test theo nhóm, tỷ lệ mục tiêu 80/10/10.
6. Tạo positive_and_conflict_review_queue.csv để xem lại nhãn dương và nhóm có nhãn xung đột; tạo negative_spotcheck.csv để kiểm tra một phần nhãn âm.

## Cảnh báo nhãn

Nhãn nguồn:
- 0 = legitimate.
- 1 = spam/scam.

Nhãn 1 có thể bao gồm quảng cáo hoặc spam, không đảm bảo mọi mẫu đều là lừa đảo. Không tự động đổi tất cả nhãn 1 thành scam. Cần rà soát và duyệt nhãn theo mục tiêu ScamShield trước khi triển khai.

## Chạy chuẩn bị dữ liệu trong Colab

    pip install numpy scikit-learn flatbuffers
    wget -O full_dataset.csv https://raw.githubusercontent.com/trannguyenthaituan251209/vietnamese_sms_dataset/main/full_dataset.csv
    python ml/prepare_real_sms_dataset.py --input full_dataset.csv --output-dir processed_real_sms_v3

Kết quả gồm train.csv, validation.csv, test.csv, dataset_audit.json, positive_and_conflict_review_queue.csv, negative_spotcheck.csv và SOURCE_ATTRIBUTION.txt.

## Huấn luyện ứng viên TFLite V3

train_tflite_v3.py warm-start từ scam_text.tflite hiện tại và sử dụng đúng ml/features.py (4096 chiều, FNV-1a unigram + bigram). Asset xuất ra là scam_text_v3_candidate.tflite riêng, không ghi đè asset V1.

Mặc định script chỉ chấp nhận các hàng đã được con người duyệt với review_status=approved. Cờ --allow-source-labels chỉ cho phép tạo baseline chẩn đoán theo nhãn rộng spam/scam; báo cáo sẽ ghi production_ready=false.

Sau khi đã rà soát và cập nhật label/review_status trong ba CSV:

    python ml/train_tflite_v3.py --train-csv processed_real_sms_v3/train.csv --validation-csv processed_real_sms_v3/validation.csv --test-csv processed_real_sms_v3/test.csv

Test được giữ riêng, không dùng để fit hoặc chọn threshold. TextModel.kt và asset đang dùng không bị sửa.


## Baseline chẩn đoán trong GitHub Actions

Workflow tạo thêm một baseline warm-start từ nhãn gốc của nhà phát hành bằng cờ --allow-source-labels. Đây chỉ là bài kiểm tra kỹ thuật cho bài toán rộng spam/scam; report luôn đánh dấu production_ready=false. Không dùng file TFLite này trong APK hoặc làm kết quả chính thức cho bài toán phát hiện lừa đảo.


## Sửa lỗi cảnh báo nhầm với tin nhắn học tập / chia sẻ tài liệu

Các kết quả thử tay cho thấy V3 Diagnostic từng gán điểm cao cho:
- "Em vào link này để làm bài nhé."
- "Em mở tài liệu này để làm bài nhé."
- "Bạn truy cập Google Drive để xem tài liệu học tập nhé."

Đây là lỗi false positive. Không sửa bằng cách hạ/ngẩng ngưỡng đơn thuần, cũng không thêm luật kiểu bỏ qua mọi câu có "link" hoặc "Google Drive".

Pipeline mới bổ sung:

- `hard_examples_v3.py`: cặp ví dụ đối chứng có nội dung tương tự nhưng hành vi khác nhau. Ví dụ chia sẻ tài liệu lớp học được gán 0; giả danh ngân hàng đòi OTP/chuyển tiền/cài ứng dụng qua link được gán 1. Các ví dụ này được đánh dấu synthetic/manual, không gọi là SMS thu thập thực tế.
- `train_tflite_v3_hardneg.py`: A/B baseline chỉ dùng dữ liệu gốc vs ứng viên có bổ sung hard examples; cùng kiến trúc 4096 chiều hiện tại và warm-start riêng từ asset V1. Hard examples có trọng số giới hạn, và được giữ ngoài source test.
- `STRESS_EXAMPLES`: bốn câu false positive người dùng đã thử được giữ làm test hồi quy, không đưa vào train.
- Báo cáo nêu điểm đầu ra, ngưỡng, FPR/F1 trên source test và stress test; có trích xuất top hashed n-gram đóng góp vào logit để hỗ trợ điều tra.
- Candidate xuất ra `scam_text_v3_hardneg_candidate.tflite`, không ghi đè `scam_text.tflite` hay `scam_text_v3_candidate.tflite`.

Chỉ số trên stress set là kiểm thử tổng hợp có kiểm soát, không phải benchmark thực tế. Không merge vào APK trước khi xem báo cáo A/B và kiểm tra trên tin nhắn thực tế được phép sử dụng.


## Kết quả hard-negative candidate mới nhất

Workflow CI bổ sung 159 hard examples có trọng số 5.0, gồm 92 ví dụ hợp lệ và 67 ví dụ spam/lừa đảo, bên cạnh 2.035 mẫu train từ nguồn. Các câu trong STRESS_EXAMPLES (25 trường hợp) không được đưa vào train.

Ở ngưỡng so sánh 0.45:
- Source test: baseline F1 0.9051 / FPR 0.027; candidate F1 0.9437 / FPR 0.027.
- Stress test: baseline FP 11/13 mẫu hợp lệ; candidate FP 0/13, FN 1/12.
- Năm probe học tập do người dùng cung cấp/đề xuất đều được dự đoán hợp lệ; trường hợp có URL colab.research.google.com có điểm spam/scam 0.298353.

Ngưỡng candidate được chọn trên validation là 0.50. Ở ngưỡng này source test: precision 0.9429, recall 0.9429, F1 0.9429, FPR 0.0216.

Đây là kết quả trên tập SMS nguồn có nhãn gộp và stress suite thủ công, không phải benchmark thực tế đã xác minh cho bài toán lừa đảo thuần. Candidate không được dùng trong APK trước khi có human-reviewed scam-specific labels và đánh giá độc lập.
