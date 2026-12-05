# Kiểm toán ban đầu dữ liệu cho mô hình hai tầng

Nguồn: ml/merged/train_binary.csv trên nhánh ml-data-merge-2026-12-05.
Đây là thống kê theo nhãn và source_category hiện có, không phải nhãn mới đã xác minh.

## Tổng quan
- Tổng số dòng: **2275**
- Nhãn nhị phân cũ: 0 = **1374**, 1 = **901**
- Nhóm nguồn:
  - legitimate: 797
  - normal: 517
  - phishing: 425
  - scam_loan: 405
  - binary_only: 119
  - other_scam: 12

## Phát hiện cần rà soát
- scam_loan: 405 dòng. Dò từ khóa sơ bộ tìm thấy 257 dòng có cụm liên quan vay/nợ; 65 dòng có cụm liên quan tài khoản/OTP/đăng nhập và 25 dòng có cụm cơ quan/pháp lý. Các nhóm từ khóa có thể chồng lấp. Đây không phải xác nhận đúng/sai.
- other_scam: 12 dòng. Có 6 dòng chứa từ khóa tuyển dụng/công việc theo phép dò sơ bộ; cần cân nhắc job_scam.
- binary_only: 119 dòng, trong đó nhãn cũ 1 là 59 và nhãn cũ 0 là 60; thiếu thông tin để gán lớp tầng 2.
- phishing: 425 dòng. Không được kết luận phishing chỉ vì có URL; kiểm tra mục tiêu đánh cắp thông tin hoặc quyền truy cập.
- normal/legitimate: đang gộp thông báo dịch vụ, OTP, ưu đãi và quảng cáo. Khi chuyển thành ba lớp, cần phân biệt legitimate với spam.

## Cách dùng
hierarchical_label_review.csv chứa toàn bộ 2275 dòng. Cột proposed_* chỉ là gợi ý; hai cột final_* để trống. Mọi dòng đều đang chờ xác minh.
Xem hierarchical_label_policy.md để áp dụng quy tắc gán nhãn.


## Những lớp hiện chưa có đủ trong bộ huấn luyện

- Bộ train hiện tại có 1.374 dòng nhãn 0 và 901 dòng nhãn 1. Nhãn cũ không tách riêng spam khỏi legitimate. Vì vậy, mô hình Stage 1 chưa thể học lớp spam cho tới khi người rà soát phân biệt được các tin quảng cáo không mong muốn với tin hợp pháp hoặc có thêm mẫu spam phù hợp từ nguồn huấn luyện riêng.
- Tập external test có 8 mẫu thuộc promotion_spam và 17 mẫu uncertain_spam. Chúng được giữ trong hierarchical_external_test_review.csv để rà soát đánh giá; không được chuyển sang train.
- other_scam chỉ có 12 dòng trong train ban đầu; một phép dò từ khóa đơn giản tìm thấy 6 dòng có dấu hiệu liên quan tuyển dụng/công việc. Đây là gợi ý để rà soát, không phải nhãn job_scam đã xác nhận.
- Chưa có source_category riêng cho impersonation_scam. Một số nội dung giả danh có thể đang nằm trong scam_loan hoặc binary_only, cần phân loại lại thủ công và bổ sung thêm ví dụ.
- Script huấn luyện hiện yêu cầu đủ cả 3 lớp tầng 1 và 5 lớp tầng 2, tối thiểu 5 nhóm nội dung độc lập cho mỗi lớp lá ở bước chia dữ liệu. Đây chỉ là ngưỡng kỹ thuật để tạo split, không có nghĩa 5 mẫu là đủ để chứng minh mô hình đáng tin cậy; cần nhiều mẫu đa dạng hơn, đặc biệt ở các lớp hiếm.



## Bổ sung dữ liệu từ người dùng

Có thể nhận thêm mẫu cộng đồng, đặc biệt để tìm các kiểu scam mới chưa thuộc taxonomy hiện tại. Các báo cáo người dùng không tự động được gắn `other_scam`: mẫu phải được ẩn danh, có sự đồng ý dùng cho huấn luyện, được kiểm duyệt và chỉ sau đó mới có thể chuyển thành `confirmed`.

Hiện bộ huấn luyện có 0 mẫu `other_scam` confirmed. Chưa có dữ liệu đóng góp người dùng nào được nhập. Xem `user_contribution_guidelines.md` và `user_contributed_scam_template.csv` để bắt đầu.
