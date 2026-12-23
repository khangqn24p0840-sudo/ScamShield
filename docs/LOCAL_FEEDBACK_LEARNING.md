# Phản hồi người dùng và học logistic trên thiết bị

## Mục tiêu

Nút **Đúng / Không đúng** cập nhật trực tiếp phần trọng số cá nhân của bộ phân loại logistic.
Android thực hiện phép tính và học tăng dần bằng Kotlin thuần; không cần gọi máy chủ và không cần
chạy lại TFLite cho bộ phân loại văn bản.

- **Đúng**: nhãn mục tiêu y=1, người dùng xác nhận cảnh báo có cơ sở.
- **Không đúng**: nhãn mục tiêu y=0, người dùng xác nhận cảnh báo là nhầm.

## Mô hình nền và trọng số cá nhân

Bộ phân loại nền có 4.096 trọng số và một bias. Asset
`scam_text_params_v1.b64` chứa `w` và `bias` được xuất đồng bộ từ cùng phiên bản mô hình.
Với vector đặc trưng x, mô hình nền tính `z0 = dot(w, x) + bias`, sau đó `p = sigmoid(z0)`.

Ứng dụng tính SHA-256 của khối trọng số nền và lưu dấu vân tay đó trong tệp delta cũng như từng mẫu chờ.
Nếu asset nền đổi, delta cũ và các phản hồi chờ từ mô hình trước sẽ bị từ chối thay vì áp nhầm.

Khi người dùng phản hồi, ứng dụng không ghi đè trọng số nền. Nó cập nhật phần chênh riêng
`delta_w` và `delta_bias` bằng vài bước stochastic gradient descent trên binary cross-entropy.
Dự đoán tiếp theo cộng phần logit cá nhân hóa vào logit nền. Vector cá nhân hóa đã được khử PII.

Cập nhật có learning rate nhỏ, L2 regularization, giới hạn từng trọng số delta và giới hạn tổng logit
cá nhân hóa. Một phản hồi cập nhật ngay; không phải đợi đủ 5 mẫu mỗi nhóm.

## Dữ liệu được lưu và quyền riêng tư

Khi cảnh báo văn bản xuất hiện, ứng dụng chỉ lưu tạm:

- mã sự kiện và chữ ký SHA-256 của các bucket đặc trưng;
- phiên bản mô hình và một giá trị logit nền;
- các chỉ số bucket cùng giá trị Float của vector đã khử PII;
- thời điểm tạo.

Email, URL, số điện thoại và dãy số dài được loại khỏi vector cá nhân hóa trước khi lưu.
Nội dung tin nhắn, SMS, lời thoại, danh tính liên hệ, ảnh chụp và URL gốc không được ghi vào
hàng chờ huấn luyện. Mọi dữ liệu nằm trong vùng riêng của ứng dụng.

Sau khi phản hồi hợp lệ, ứng dụng lưu các phần tử khác 0 của `delta_w` và `delta_bias` vào
`scam_text_delta_w_v1.bin` bằng `AtomicFile`. Nếu ghi tệp thất bại, cập nhật trong RAM được
hoàn tác và phản hồi không được báo là đã học.

## Chống học sai và giới hạn

1. Tệp delta và mẫu chờ phải khớp SHA-256 của mô hình nền hiện tại.
2. Một chữ ký đặc trưng đã học chỉ được cập nhật một lần; nhãn mâu thuẫn với mẫu đã học bị từ chối.
2. Mẫu được tạo từ phiên bản mô hình cũ hoặc thiếu giá trị đặc trưng không được dùng để cập nhật.
3. Phần cá nhân hóa bị giới hạn; nó không được hạ điểm của kết quả đã đạt ngưỡng nguy hiểm 60.
4. Phản hồi chỉ cập nhật mô hình trên thiết bị hiện tại. Nó không tự cập nhật PhoBERT, mô hình server
   hoặc mô hình của người dùng khác.
5. Đây là học tăng dần từ nhãn người dùng, không phải bằng chứng các nhãn đều đúng. Cần đánh giá
   false positive/false negative trên tập dữ liệu độc lập trước khi phát hành mô hình nền mới.

## Kiểm thử và khôi phục

Unit test kiểm tra nhãn bình thường làm giảm xác suất của cùng vector, nhãn nghi vấn làm tăng xác suất,
và phần delta lưu/đọc lại cho kết quả nhất quán. Để quay về mô hình nền trên một thiết bị, xóa tệp
`scam_text_delta_w_v1.bin` trong vùng dữ liệu riêng của ứng dụng; không cần sửa asset `w`/`bias`.

Các mẫu lịch sử từ bộ Naive Bayes cũ vẫn được giữ làm lịch sử, nhưng không được tính là đã cập nhật
trọng số logistic vì phiên bản cũ chỉ lưu chỉ số bucket, không lưu giá trị Float cần thiết cho gradient.
