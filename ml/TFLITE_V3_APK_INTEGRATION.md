# Tích hợp TFLite V3 hard-negative vào APK

Ngày tích hợp: 2026-12-16  
APK: ScamShield 4.20 (versionCode 25)  
Asset đang được TextModel.kt nạp: app/src/main/assets/scam_text.tflite  
Phiên bản: ScamShield TFLite V3 hard-negative candidate  
SHA-256: 826bc4902b6a438d323d2008cec811b7f0a289ae24d0bcd82cfa3b0d8522f7b9  
Kích thước: 17,028 bytes

## Thay đổi
- Thay nội dung asset scam_text.tflite bằng trọng số V3; giữ nguyên tên file để không phải đổi đường dẫn nạp trong TextModel.kt.
- Giữ bản V1 cũ tại scam_text_v1_backup.tflite để có thể rollback.
- Không đổi pipeline xử lý tin nhắn, công thức đặc trưng hay ngưỡng tích hợp trong ScamDetector.kt.
- TFLite V3 vẫn có kiến trúc 4096 chiều FNV-1a unigram/bigram → logistic regression, tương thích với TextModel.kt hiện tại.
- Build workflow kiểm tra kích thước, magic TFL3 và SHA-256 trước khi build APK.

## Kiểm thử hiện có
- Source test: 255 mẫu; candidate tại ngưỡng 0.50 có precision 0.9437, recall 0.9571, F1 0.9504 và FPR 0.0216.
- Stress test tổng hợp 25 câu: 13 câu hợp lệ, 12 câu có dấu hiệu scam; candidate phân loại đúng 25/25 ở ngưỡng 0.50.
- Năm câu học tập/Google Colab đều được phân loại hợp lệ.
- Câu cuộc gọi ép đọc mã xác thực và ngăn ngắt cuộc gọi được phân loại đúng sau khi bổ sung hard-positive đối chứng.

## Giới hạn cần công khai
- Bộ dữ liệu SMS nguồn có nhãn 1 = spam/scam, không phải toàn bộ đều là lừa đảo chiếm đoạt; vì vậy model report vẫn giữ production_ready=false.
- Hard examples là ví dụ tổng hợp được biên soạn thủ công; stress test 25 câu không đại diện đầy đủ cho tin nhắn ngoài thực tế.
- V3 chỉ cộng điểm khi xác suất từ 0.5 trở lên; không làm giảm điểm từ bộ quy tắc hiện có. Đây là lớp hỗ trợ, không thay thế các quy tắc, VirusTotal hoặc AI server.
- Trước khi phát hành rộng, cần rà soát nhãn scam-specific và kiểm thử thêm trên tin nhắn thực tế đã được phép sử dụng.

## Rollback
Nếu kiểm thử APK thực tế xuất hiện cảnh báo sai tăng lên, có thể khôi phục asset V1 bằng cách sao chép scam_text_v1_backup.tflite thành scam_text.tflite rồi build lại.
