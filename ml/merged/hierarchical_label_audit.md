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
