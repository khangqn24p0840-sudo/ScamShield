# Thử nghiệm phân loại SMS tiếng Việt thành 4 nhóm bằng PhoBERT

## Mục tiêu

Thử nghiệm riêng ở phía server để phân loại tin nhắn thành:
- \`legitimate\`: tin hợp lệ.
- \`phishing\`: giả mạo nhằm lấy thông tin tài khoản/OTP.
- \`scam_loan\`: lừa đảo liên quan vay tiền, khoản nợ hoặc yêu cầu thanh toán giả.
- \`promotion\`: quảng cáo/khuyến mãi có dấu hiệu rủi ro.

**Không thay đổi APK hoặc \`scam_text.tflite\` hiện tại.** PhoBERT-base-v2 lớn hơn đáng kể mô hình TFLite nhị phân hiện tại; chỉ nên chạy ở server sau khi đánh giá hiệu năng và giấy phép.

## Đã phát hiện khi rà soát nguồn

Nguồn: [tocong282/vietnamese-fraud-detection](https://github.com/tocong282/vietnamese-fraud-detection).

1. README báo cáo Accuracy 96,15% trên tập clean và 89,61% trên tập adversarial. Đây là số liệu do upstream công bố, chưa được ScamShield tái lập.
2. Nhãn 4 lớp được suy ra từ nhãn gốc nhị phân bằng quy tắc từ khóa/URL. Đây không phải nhãn do người gán nhãn độc lập xác nhận.
3. Script upstream sinh thêm dữ liệu cho lớp thiểu số. Tuy nhiên CSV train/validation không lưu cột như \`is_synthetic\` hoặc \`source_type\`, nên không thể xác định chính xác mẫu nào là dữ liệu tổng hợp.
4. Tập kiểm thử nhóm \`scam_loan\` chỉ có 28 mẫu. Recall adversarial được upstream báo cáo cho nhóm này là 39,29%, nên không thể coi mô hình đã xử lý tốt nhóm này.
5. Repository upstream không có tệp LICENSE ở root theo cây mã nguồn đã kiểm tra. README nói dữ liệu SMS gốc có CC BY 4.0, nhưng điều đó không tự động xác nhận quyền tái phân phối phần dữ liệu tổng hợp hoặc checkpoint PhoBERT. Hãy xác minh giấy phép trước khi phát hành mô hình/dữ liệu.

## Kiểm tra tự động

Workflow \`.github/workflows/tocong-fourclass-audit.yml\` tải các CSV upstream trong lúc chạy, không commit dữ liệu thô vào ScamShield. Báo cáo sẽ:
- thống kê số dòng và số mẫu mỗi lớp;
- kiểm tra trùng lặp sau khi chuẩn hóa dấu/khoảng trắng giữa train, validation và test;
- kiểm tra nhãn 4 lớp khi gộp về nhị phân có khớp \`original_label\` không;
- kiểm tra liên kết giữa test clean và test adversarial;
- đánh giá mô hình TFLite nhị phân hiện tại trên cùng test clean/adversarial, đồng thời báo tỷ lệ bắt được từng lớp con.

Mô hình TFLite hiện tại chỉ trả lời \`legitimate\` hay \`spam_or_scam\`; các tỷ lệ theo lớp con trong báo cáo chỉ là tỷ lệ phát hiện nhị phân, không phải khả năng phân biệt 3 kiểu lừa đảo.

## Huấn luyện PhoBERT

Nên chạy trên Kaggle/Colab có GPU; không khuyến nghị fine-tune PhoBERT trên máy Windows 8 GB RAM.

Cài môi trường:
\`\`\`bash
pip install torch transformers datasets pandas numpy scikit-learn
\`\`\`

Tải các file từ thư mục \`data/processed\` của repo upstream:
- \`train_split.csv\`
- \`val_split.csv\`
- \`test.csv\`
- \`test_adversarial.csv\`

Lệnh huấn luyện:
\`\`\`bash
python ml/train_phobert_fourclass.py \\
  --train-csv train_split.csv \\
  --val-csv val_split.csv \\
  --test-csv test.csv \\
  --adversarial-csv test_adversarial.csv \\
  --output-dir phobert-fourclass-server \\
  --acknowledge-unmarked-synthetic
\`\`\`

Cờ \`--acknowledge-unmarked-synthetic\` là bắt buộc vì tập train upstream không đánh dấu riêng từng mẫu tổng hợp. Không được mô tả kết quả là hiệu năng trên dữ liệu hoàn toàn thật.

## Dùng checkpoint ở server

Sau khi huấn luyện, thư mục \`phobert-fourclass-server/model\` chứa checkpoint và tokenizer. Có thể kiểm tra một tin nhắn bằng:

\`\`\`bash
python ml/infer_phobert_fourclass.py phobert-fourclass-server/model "Nội dung tin nhắn cần đánh giá"
\`\`\`

Kết quả gồm nhãn dự đoán, độ tin cậy và điểm của cả bốn lớp. Điểm xác suất không phải bằng chứng xác thực; cần kết hợp quy tắc hiện tại và phân tích ngữ cảnh hội thoại.

## Trạng thái tích hợp

- [x] Tạo công cụ audit dữ liệu và đánh giá baseline TFLite.
- [x] Tạo pipeline fine-tune PhoBERT bốn lớp và hàm suy luận server-side.
- [ ] Chạy workflow audit và xem báo cáo thực tế.
- [ ] Huấn luyện checkpoint trên GPU, kiểm thử độ trễ/tài nguyên server.
- [ ] Tích hợp endpoint vào backend thực tế sau khi kiểm tra mã backend.
- [ ] Chỉ xem xét thay đổi logic cảnh báo sau khi đánh giá false positive/false negative trên tập dữ liệu bổ sung được gán nhãn độc lập.

Không thay thế model trong APK hoặc tuyên bố mô hình mới tốt hơn khi các bước trên chưa hoàn tất.
