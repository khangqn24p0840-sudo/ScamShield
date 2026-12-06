# Kiểm toán dữ liệu cho mô hình hai tầng

Nguồn: `ml/merged/train_binary.csv` trên nhánh `ml-data-merge-2026-12-05`.
Đây là thống kê theo nhãn và source_category hiện có, không phải nhãn mới đã xác minh.

## Tổng quan
- Tổng số dòng: **2.275**
- Nhãn nhị phân cũ: 0 = **1.374**, 1 = **901**
- Nhóm nguồn: legitimate 797, normal 517, phishing 425, scam_loan 405, binary_only 119, other_scam 12.

## Phát hiện cần rà soát
- `scam_loan`: 405 dòng; có thể chứa cả quảng cáo vay, tin đòi nợ và lừa đảo tài chính. Không tự động gán scam.
- `other_scam`: 12 dòng nguồn cũ; được phân loại lại theo nội dung vào các nhóm hiện có nếu đủ bằng chứng. Không giữ một lớp `other_scam` riêng.
- `binary_only`: 119 dòng, thiếu thông tin để gán lớp tầng 2.
- `phishing`: 425 dòng. Không kết luận phishing chỉ vì có URL; cần căn cứ về mục tiêu đánh cắp thông tin hoặc quyền truy cập.
- `normal`/`legitimate`: có cả thông báo dịch vụ, OTP, ưu đãi và quảng cáo; cần phân biệt legitimate với spam.

## Taxonomy hiện tại
- Tầng 1: `legitimate`, `spam`, `scam`.
- Tầng 2: `phishing`, `financial_scam`, `job_scam`, `impersonation_scam`.
- Nếu một mẫu scam không đủ căn cứ để xếp vào một trong bốn nhóm tầng 2, giữ `uncertain`; không ép nhãn.

## Trạng thái dữ liệu đã gắn nhãn sơ bộ
Xem `hierarchical_label_assignment_report.md` để biết số lượng confirmed/pending/uncertain và giới hạn của đợt gắn nhãn.
