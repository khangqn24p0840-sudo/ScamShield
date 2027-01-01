# Mô hình logistic của ScamShield

Bộ phân loại văn bản có một lớp hồi quy logistic, đầu vào là vector n-gram băm 4.096 chiều.
Android chạy phép tính bằng Kotlin thuần; không cần TFLite Interpreter cho phần phân loại văn bản.

## Tham số và học cá nhân

- `app/src/main/assets/scam_text_params_v1.b64`: bản xuất `w[4096]` và `bias` của mô hình nền.
  Định dạng nhị phân little-endian được Base64 hóa, có magic `SSW1` và số chiều để kiểm tra.
- `TextModel.kt`: nạp tham số nền, tính `sigmoid(w·x + bias)` và cộng phần cá nhân hóa.
- `scam_text_delta_w_v1.bin`: tệp riêng trong vùng dữ liệu ứng dụng, chỉ lưu các phần tử khác 0 của
  `delta_w` cùng `delta_bias`. Tệp được ghi nguyên tử bằng Android `AtomicFile`.
- Mỗi phản hồi hợp lệ chạy vài bước SGD logistic thuần Kotlin trên vector thưa đã khử PII.
  Trọng số nền không bị ghi đè; có thể bỏ tệp delta để quay về mô hình nền.

## Huấn luyện và xuất tham số

- `build_starter_model.py`: tạo mô hình khởi động bằng scikit-learn, xuất cả `.tflite` lẫn asset tham số Kotlin.
- `train_tflite.py`: huấn luyện Dense(1, sigmoid) bằng Keras, xuất cả hai định dạng.
- Mỗi khi cập nhật mô hình nền, phải commit đồng thời `scam_text.tflite` và
  `scam_text_params_v1.b64`; không dùng asset tham số từ một phiên bản khác.
- `features.py`: cách biến chữ thành vector; PHẢI khớp `TextModel.kt`.
- `seed_data.py`: dữ liệu TỔNG HỢP để chạy thử, không dùng để báo cáo độ chính xác.

Học cá nhân chỉ tác động trên một thiết bị. Nó không huấn luyện lại PhoBERT, không cập nhật mô hình
dùng chung trên máy chủ và không tự động phát hành một mô hình mới cho người dùng khác.
