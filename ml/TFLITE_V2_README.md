# ScamShield TFLite V2 candidate

## Mục tiêu

Tạo một bản phân loại văn bản nhỏ kế thừa trọng số của scam_text.tflite hiện tại, sau đó huấn luyện tiếp với các nhóm ví dụ V2. Bản V1 luôn được giữ nguyên.

## Cách hoạt động

- retrain_tflite_v2.py đọc trọng số và bias từ FlatBuffer TFLite V1.
- Khởi tạo sklearn LogisticRegression bằng đúng các trọng số đó (warm_start=True).
- Dùng dữ liệu V1 làm replay data, kết hợp dữ liệu tổng hợp V2 về yêu cầu mã xác thực, lời kể lại, khuyến cáo an toàn và lừa đảo tour/visa/vé máy bay.
- Chia validation/test theo group_id của template; các biến thể cùng một template không được rơi vào nhiều tập.
- Đánh giá V1 và V2 trên cùng các nhóm V2 được giữ riêng, sau đó mới huấn luyện bản xuất cuối trên toàn bộ dữ liệu đã chọn.
- Xuất scam_text_v2.tflite riêng, không ghi đè scam_text.tflite.

## Giới hạn quan trọng

TFLite chỉ lưu kiến trúc và trọng số; nó không lưu lại đầy đủ câu gốc đã dùng để huấn luyện. Dữ liệu replay V1 được lấy từ seed_data.py, do đó không nhất thiết là toàn bộ corpus lịch sử của V1.

Mọi dữ liệu V2 hiện tại là dữ liệu tổng hợp. Chỉ số holdout dùng để so sánh nội bộ giữa V1 và ứng viên V2 trên các template tổng hợp chưa dùng khi fine-tune. Chúng không chứng minh hiệu quả trên tin nhắn thực tế. Cần bổ sung dữ liệu thật đã ẩn danh, được gắn nhãn độc lập trước khi thay mô hình đang dùng.

**Mô hình này chỉ phân loại nội dung văn bản.** Nó không thể tự biết tin nhắn là SELF hay OTHER. Ứng dụng Android vẫn phải loại tin nhắn gửi đi ở tầng Accessibility/Notification trước khi đưa văn bản vào model.
