# Mô hình học máy TFLite của ScamShield

App có mô hình `app/src/main/assets/scam_text.tflite` (hồi quy logistic trên đặc trưng băm n-gram, 4096 chiều).
`TextModel.kt` nạp file này bằng TensorFlow Lite; `ScamDetector.analyze` cộng thêm điểm khi mô hình tin đó là lừa đảo.
Không có file hoặc nạp lỗi thì app tự chạy bằng bộ quy tắc như cũ (không crash).

- `build_starter_model.py` – tạo mô hình khởi động, không cần TensorFlow (đã chạy sẵn, kết quả nằm trong assets).
- `train_tflite.py` – huấn luyện bằng Keras với dữ liệu thật của bạn (CSV: content,label) rồi ghi đè file .tflite.
- `features.py` – cách biến chữ thành vector. PHẢI khớp `TextModel.kt`; sửa một bên thì sửa cả hai.
- `seed_data.py` – dữ liệu TỔNG HỢP để chạy thử, không dùng để báo cáo độ chính xác.
- Dữ liệu TFLite hiện có thêm 8 khuôn lừa đảo và 8 khuôn đối chứng cho tour/khách sạn, visa, fanpage/biên lai và vé máy bay/mã giữ chỗ. Đây là dữ liệu tổng hợp để cải thiện độ phủ mẫu, chưa thay thế đánh giá trên tin nhắn thực tế đã ẩn danh và gắn nhãn.
- Khi cập nhật các khuôn mẫu hoặc đặc trưng, workflow `.github/workflows/rebuild-tflite.yml` sẽ kiểm tra dữ liệu, chạy `build_starter_model.py` và cập nhật `app/src/main/assets/scam_text.tflite` cùng báo cáo holdout.
