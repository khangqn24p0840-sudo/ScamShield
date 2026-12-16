# Tích hợp TFLite V3 hard-negative vào nhánh main

- Phiên bản Android: 4.20 (versionCode 25).
- Asset hoạt động: `app/src/main/assets/scam_text.tflite`.
- SHA-256 V3: `826bc4902b6a438d323d2008cec811b7f0a289ae24d0bcd82cfa3b0d8522f7b9` (17,028 bytes).
- Backup model cũ: `app/src/main/assets/scam_text_v1_backup.tflite`.
- Bộ nạp `TextModel.kt` trên main đã được đối chiếu và trùng khớp với bộ nạp của bản APK 4.20 đã build thành công: 4,096 chiều, FNV-1a unigram/bigram, log1p và L2 normalization. Không cần thay logic Kotlin.
- `ScamDetector.kt` tiếp tục dùng mô hình như lớp bổ trợ: chỉ cộng điểm khi xác suất >= 0.50; không trừ điểm từ bộ quy tắc hiện có.

## Kết quả kiểm thử đã ghi nhận trên candidate

- Source test: 255 mẫu; precision 0.9437, recall 0.9571, F1 0.9504, FPR 0.0216 ở ngưỡng 0.50.
- Stress test thủ công: 25/25 câu đúng trên bộ ví dụ đối chứng (13 hợp lệ, 12 có dấu hiệu scam).
- 5 probe liên quan tin nhắn học tập/Google Colab đều được phân loại hợp lệ.
- Tình huống cuộc gọi ép đọc mã xác thực được bổ sung hard-positive và vượt qua stress test cập nhật.

## Giới hạn

- Nhãn nguồn phân biệt legitimate với spam/scam; nhãn dương vẫn có thể bao gồm spam/quảng cáo, chưa đồng nghĩa mọi mẫu đều là lừa đảo chiếm đoạt đã xác minh.
- Hard examples do nhóm biên soạn thủ công; bộ stress nhỏ không đại diện đầy đủ tin nhắn ngoài thực tế.
- Báo cáo huấn luyện vẫn đánh dấu `production_ready=false`. Model cần được xem là lớp hỗ trợ thử nghiệm có kiểm soát; không thay thế quy tắc, VirusTotal hoặc AI server.
- Cần kiểm thử trên thiết bị thật với tin nhắn đã được phép sử dụng, theo dõi false positive/false negative và giữ file backup để rollback.

## Rollback

Sao chép `scam_text_v1_backup.tflite` thành `scam_text.tflite`, sau đó build lại APK.
