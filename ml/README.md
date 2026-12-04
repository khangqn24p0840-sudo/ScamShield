# Mô hình học máy TFLite của ScamShield

App dùng mô hình `app/src/main/assets/scam_text.tflite`: hồi quy logistic trên vector đặc trưng băm n-gram 4.096 chiều. `TextModel.kt` và `ml/features.py` phải giữ cùng cách chuẩn hóa và trích xuất đặc trưng.

## Huấn luyện với bộ SMS tiếng Việt 2.991 mẫu

Bộ dữ liệu nguồn: [Vietnamese Quality-Assured SMS Scam Dataset](https://github.com/trannguyenthaituan251209/vietnamese_sms_dataset), giấy phép **CC BY 4.0**. Khi công bố hoặc phân phối sản phẩm có sử dụng dữ liệu, hãy ghi nguồn và tuân thủ điều khoản ghi công của giấy phép.

Quy ước nhãn:
- `0`: tin nhắn hợp lệ.
- `1`: tin rác/lừa đảo.

Bộ dữ liệu đã được chia sẵn:
- `train.csv`: 2.394 mẫu, chỉ dùng để huấn luyện.
- `test.csv`: 597 mẫu, chỉ dùng để đánh giá cuối cùng.

### 1. Cài thư viện (không cần TensorFlow)

Mở CMD tại thư mục gốc repo ScamShield:

```cmd
py -m pip install numpy scikit-learn flatbuffers
```

### 2. Chạy huấn luyện

Ví dụ, thay đường dẫn dưới đây bằng đúng thư mục dữ liệu trên máy:

```cmd
py ml\build_starter_model.py --train-csv "C:\Users\YOUR_USER\Downloads\ScamShield_Dataset_Preparation_Kit\ScamShield_Dataset_Kit\output\sms_2991\train.csv" --test-csv "C:\Users\YOUR_USER\Downloads\ScamShield_Dataset_Preparation_Kit\ScamShield_Dataset_Kit\output\sms_2991\test.csv"
```

Script chấp nhận cột văn bản tên `content` hoặc `message`, cùng cột `label`. Script sẽ:
1. Fit Logistic Regression trên 2.394 mẫu train.
2. Đánh giá đúng một lần trên 597 mẫu test độc lập.
3. Tạo file TFLite tương thích với `TextModel.kt`.
4. Ghi báo cáo vào `ml/dataset_metrics.json` (Accuracy, Precision, Recall, F1, FPR và confusion matrix).

**Quan trọng:** Không dùng `full_dataset.csv` để fit mô hình trong lần đánh giá này; không đưa `test.csv` vào huấn luyện. Báo cáo test là kết quả đánh giá của đúng mô hình được fit trên train.

### 3. Kiểm tra thay đổi trước khi đưa vào ứng dụng

File mô hình mặc định được ghi vào:

`app/src/main/assets/scam_text.tflite`

Chạy build Android và thử các tin nhắn hợp lệ/lừa đảo đã ẩn danh. Không coi một chỉ số đơn lẻ là bảo đảm phát hiện chính xác mọi tin nhắn ngoài thực tế; cần theo dõi false positive và false negative.

## Các script khác

- `build_starter_model.py`: quy trình khuyến nghị cho máy cấu hình thấp, không cần TensorFlow.
- `train_tflite.py`: quy trình Keras cũ, cần TensorFlow; không dùng để đánh giá chính thức trên test độc lập nếu chưa tách train/test.
- `features.py`: cách biến văn bản thành vector; phải khớp `TextModel.kt`.
- `seed_data.py`: dữ liệu tổng hợp để kiểm tra kỹ thuật, không dùng làm số liệu thực tế.
