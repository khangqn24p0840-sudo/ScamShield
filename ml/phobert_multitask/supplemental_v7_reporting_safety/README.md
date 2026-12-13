# PhoBERT V7 — lời kể lại và cảnh báo an toàn

V7 là một tập dữ liệu thử nghiệm tách riêng để giúp PhoBERT phân biệt:

- `REPORT_ONLY`: người nhắn kể lại một vụ lừa đảo đã xảy ra, kể cả cách viết khẩu ngữ/teencode như “ê mi, hồi trước t xém bị lừa”, “họ kêu gửi mã”, “may t không gửi”.
- `SAFETY_DISCUSSION`: lời khuyến cáo/phòng tránh, bao gồm nội dung được dẫn từ cơ quan chức năng.
- `SINGLE_DIRECT_REQUEST`: yêu cầu trực tiếp đang diễn ra; có cả ví dụ yêu cầu thông thường, hợp lệ và ví dụ có rủi ro.
- `MULTI_TURN_ESCALATION`: chuỗi tin nhắn mới thúc ép, mạo danh, giữ bí mật hoặc ngăn người nhận xác minh.

## Nội dung và phạm vi

| Thành phần | Số lượng |
|---|---:|
| Hội thoại nháp | 64 |
| Tin nhắn | 272 |
| Miền tình huống | 8 |
| Train | 48 hội thoại / 6 miền |
| Validation | 16 hội thoại / 2 miền |
| Test mới | 0 |

Tám miền được thiết kế gồm tuyển dụng, giả danh công an, ngân hàng/OTP, giao hàng, tài khoản, hỗ trợ điều khiển từ xa, đầu tư và giấy tờ định danh.

Đây là **dữ liệu tổng hợp do trợ lý tạo bản nháp**, không phải dữ liệu hội thoại thực tế đã được xác minh. Toàn bộ 64 dòng trong `human_review.csv` đang ở trạng thái `pending`. Không đưa các dòng này vào huấn luyện cho đến khi được người duyệt độc lập kiểm tra cả nhãn hội thoại, nhãn rủi ro, ý định/hành động từng tin nhắn và ba cờ `pressure`, `secrecy`, `blocks_verification`.

## Duyệt dữ liệu

Với mỗi dòng, người duyệt cần đọc toàn bộ chuỗi hội thoại, không gán nhãn chỉ dựa trên vài từ khóa. Kiểm tra đặc biệt:

1. Người nhắn đang thuật lại điều người khác từng nói hay đang yêu cầu người nhận làm ngay bây giờ?
2. Yêu cầu nhạy cảm có thật sự hướng từ `CONTACT` tới `USER` không?
3. Câu cảnh báo là lời khuyên phòng tránh hay một tài khoản đang mạo danh cơ quan?
4. Có hành động mới xuất hiện sau lời kể không? Nếu có, đánh giá riêng hành động mới đó.
5. Mỗi cờ ở từng tin nhắn có lý do cụ thể hay không?

Chỉ khi đã kiểm tra, người duyệt mới được cập nhật các cột `review_status=approved`, `reviewer`, `reviewed_at` (định dạng YYYY-MM-DD) và `review_notes`. Không tự động duyệt dữ liệu chỉ để cho phép chạy train.

## Kiểm tra và xây dựng corpus

Chạy tại thư mục gốc repository:

~~~bash
python -m ml.phobert_multitask.validate_supplemental_v7 --repo-root .
~~~

Lệnh kiểm tra cấu trúc, nhãn, manifest, phân chia theo miền, trùng lặp gần đúng và ghi nhận trạng thái review. Để mở cổng build sau khi đủ 64 dòng đã được duyệt:

~~~bash
python -m ml.phobert_multitask.validate_supplemental_v7 --repo-root . --require-approved
python -m ml.phobert_multitask.build_merged_dataset_v7 --repo-root .
python -m ml.phobert_multitask.build_merged_dataset_v7 --repo-root . --check
~~~

Corpus mới được tạo riêng tại `ml/phobert_multitask/merged_v1v2v3v4v5v7/`. Nó không ghi đè dữ liệu V5 hoặc checkpoint cũ. Kích thước dự kiến sau khi review: train 944, validation 240, test 187.

Không thêm V7 vào test. Hai bộ so sánh cũ 75 và 187 hội thoại đã được sử dụng trong các lần đánh giá trước đó; chúng là bộ kiểm tra chẩn đoán lặp lại, không phải benchmark mới hoàn toàn độc lập.

## Huấn luyện trên Colab

Dùng GPU và một thư mục output mới trong Drive. Không ghi đè checkpoint NEW_1307 V5:

~~~bash
python -m ml.phobert_multitask.train \
  --repo-root . \
  --data-dir ml/phobert_multitask/merged_v1v2v3v4v5v7/splits \
  --groups-file ml/phobert_multitask/merged_v1v2v3v4v5v7/template_groups.csv \
  --model-id vinai/phobert-base-v2 \
  --output-dir /content/drive/MyDrive/ScamShield/PhoBERT_Merged_1371_V7_ReportingSafety_Run1 \
  --segmenter-dir /content/drive/MyDrive/ScamShield/VnCoreNLP \
  --epochs 6 --batch-size 2 --gradient-accumulation 8 \
  --max-length 128 --max-messages 16 --seed 42
~~~

Chưa có checkpoint V7 mới cho đến khi có log huấn luyện và kết quả đánh giá thật. Không dùng dữ liệu tổng hợp hoặc con số dự đoán để tuyên bố độ chính xác ngoài thực tế.
