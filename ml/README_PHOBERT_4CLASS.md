# Thử nghiệm phân loại SMS tiếng Việt thành 4 nhóm bằng PhoBERT

## Mục tiêu

Thử nghiệm riêng ở phía server để phân loại tin nhắn thành:
- \`legitimate\`: tin hợp lệ.
- \`phishing\`: giả mạo nhằm lấy thông tin tài khoản/OTP.
- \`scam_loan\`: lừa đảo liên quan vay tiền, khoản nợ hoặc yêu cầu thanh toán giả.
- \`promotion\`: quảng cáo/khuyến mãi có dấu hiệu rủi ro.

**Không thay đổi APK hoặc \`scam_text.tflite\` hiện tại.** PhoBERT-base-v2 lớn hơn đáng kể mô hình TFLite nhị phân hiện tại; chỉ nên chạy ở server sau khi đánh giá hiệu năng và giấy phép.

## Kết quả audit thực tế ngày 05/12/2026

Workflow của ScamShield đã tải trực tiếp các CSV upstream, kiểm tra bằng chuẩn hóa văn bản (không phân biệt hoa/thường, bỏ dấu tiếng Việt, bỏ dấu câu và chuẩn hóa khoảng trắng), và hoàn thành thành công.

| Kiểm tra | Kết quả |
|---|---:|
| Train | 2.990 |
| Validation | 528 |
| Test clean | 597 |
| Test adversarial | 597 |
| Trùng train ↔ test | **376** |
| Trùng validation ↔ test | **61** |
| Trùng train ↔ validation | **85** |
| Bản ghi trùng nội bộ train | 392 |
| Bản ghi trùng nội bộ validation | 15 |
| Bản ghi trùng nội bộ test | 34 |
| Nhãn gộp 4 lớp ↔ original_label không khớp | 0 |
| Adversarial không khớp nhãn clean | 2 |

Đây là dấu hiệu rò rỉ dữ liệu nghiêm trọng. Vì vậy, các chỉ số 96,15% Accuracy clean và 89,61% adversarial do upstream công bố **không được xem là đánh giá độc lập đáng tin cậy** nếu không dựng lại split. Tập test cũng có nội bộ trùng lặp.

Mô hình TFLite nhị phân hiện tại đạt trên các CSV upstream:
- Clean: Accuracy 92,80%, Precision 82,49%, Recall 92,41%, F1 87,16%, FPR 7,06%.
- Adversarial: Accuracy 92,63%, Precision 82,02%, Recall 92,41%, F1 86,90%, FPR 7,29%.

Đây chỉ là phép đo trên bộ dữ liệu có vấn đề trùng lặp nêu trên, không phải kết quả tổng quát hóa độc lập. TFLite hiện tại chỉ phân loại hợp lệ/đáng ngờ, không dự đoán riêng ba lớp lừa đảo.

## Đã phát hiện khi rà soát nguồn

Nguồn: [tocong282/vietnamese-fraud-detection](https://github.com/tocong282/vietnamese-fraud-detection).

1. Nhãn 4 lớp được suy ra từ nhãn gốc nhị phân bằng quy tắc từ khóa/URL. Đây không phải nhãn do người gán nhãn độc lập xác nhận.
2. Script upstream sinh thêm dữ liệu cho lớp thiểu số. Tuy nhiên CSV train/validation không lưu cột như \`is_synthetic\` hoặc \`source_type\`, nên không thể xác định chính xác mẫu nào là dữ liệu tổng hợp.
3. Tập kiểm thử nhóm \`scam_loan\` chỉ có 28 mẫu. Recall adversarial được upstream báo cáo cho nhóm này là 39,29%.
4. Repository upstream không có tệp LICENSE ở root theo cây mã nguồn đã kiểm tra. README nói dữ liệu SMS gốc có CC BY 4.0, nhưng điều đó không tự động xác nhận quyền tái phân phối phần dữ liệu tổng hợp hoặc checkpoint PhoBERT. Hãy xác minh giấy phép trước khi phát hành mô hình/dữ liệu.

## Làm sạch dữ liệu trước khi huấn luyện

Không dùng trực tiếp \`train_split.csv\`, \`val_split.csv\`, \`test.csv\` upstream để báo cáo kết quả. Trước tiên chạy:

\`\`\`bash
pip install pandas scikit-learn
python ml/prepare_tocong_fourclass_data.py \\
  --train-csv train_split.csv \\
  --val-csv val_split.csv \\
  --test-csv test.csv \\
  --adversarial-csv test_adversarial.csv \\
  --output-dir clean-fourclass-data \\
  --report clean-fourclass-data/cleaning_report.json
\`\`\`

Script sẽ:
- gộp train và validation gốc;
- giữ test clean làm holdout;
- loại tất cả bản ghi train/validation trùng chính xác hoặc gần trùng với test sau chuẩn hóa (token-set Jaccard ≥ 0,90);
- gom các mẫu gần trùng vào cùng nhóm, không cho nhóm gần trùng đi qua train/validation/test;
- loại cả nhóm có nhãn xung đột;
- giữ một đại diện cho mỗi nhóm gần trùng để tránh nhân trọng số template;
- chia lại train/validation từ các nhóm còn lại;
- chỉ giữ adversarial rows có thể ghép với test clean và có nhãn khớp;
- xác nhận không còn trùng train-validation, train-test hoặc validation-test.

Script kiểm tra lại exact/near-duplicate overlap sau khi chia; nếu còn nhóm gần trùng đi qua các tập, chương trình dừng. Script không thể xác định mẫu tổng hợp vì upstream không lưu provenance theo từng dòng.

## Huấn luyện PhoBERT

Nên chạy trên Kaggle/Colab có GPU; không khuyến nghị fine-tune PhoBERT trên máy Windows 8 GB RAM.

Cài môi trường:
\`\`\`bash
pip install torch transformers datasets pandas numpy scikit-learn sentencepiece
\`\`\`

Dùng bốn file đã làm sạch:
- \`train_clean.csv\`
- \`val_clean.csv\`
- \`test_clean.csv\`
- \`test_adversarial_clean.csv\`

Lệnh huấn luyện:
\`\`\`bash
python ml/train_phobert_fourclass.py \\
  --train-csv clean-fourclass-data/train_clean.csv \\
  --val-csv clean-fourclass-data/val_clean.csv \\
  --test-csv clean-fourclass-data/test_clean.csv \\
  --adversarial-csv clean-fourclass-data/test_adversarial_clean.csv \\
  --output-dir phobert-fourclass-server \\
  --acknowledge-unmarked-synthetic
\`\`\`

Cờ \`--acknowledge-unmarked-synthetic\` là bắt buộc vì dữ liệu train upstream không đánh dấu riêng từng mẫu tổng hợp. Không được mô tả kết quả là hiệu năng trên dữ liệu hoàn toàn thật.

## Dùng checkpoint ở server

Sau khi huấn luyện, thư mục \`phobert-fourclass-server/model\` chứa checkpoint và tokenizer. Có thể kiểm tra một tin nhắn bằng:

\`\`\`bash
python ml/infer_phobert_fourclass.py phobert-fourclass-server/model "Nội dung tin nhắn cần đánh giá"
\`\`\`

Kết quả gồm nhãn dự đoán, độ tin cậy và điểm của cả bốn lớp. Điểm xác suất không phải bằng chứng xác thực; cần kết hợp quy tắc hiện tại và phân tích ngữ cảnh hội thoại.

## Trạng thái tích hợp

- [x] Tạo công cụ audit dữ liệu và đánh giá baseline TFLite.
- [x] Phát hiện trùng lặp/rò rỉ giữa các split upstream.
- [x] Tạo công cụ loại trùng và dựng lại train/validation/test.
- [x] Tạo pipeline fine-tune PhoBERT bốn lớp và hàm suy luận server-side.
- [ ] Chạy làm sạch và xem báo cáo số lượng sau khi loại rò rỉ.
- [ ] Huấn luyện checkpoint trên GPU, kiểm thử độ trễ/tài nguyên server.
- [ ] Tích hợp endpoint vào backend thực tế sau khi kiểm tra mã backend.
- [ ] Chỉ xem xét thay đổi logic cảnh báo sau khi đánh giá false positive/false negative trên tập dữ liệu được gán nhãn độc lập.

Không thay thế model trong APK hoặc tuyên bố mô hình mới tốt hơn khi các bước trên chưa hoàn tất.
