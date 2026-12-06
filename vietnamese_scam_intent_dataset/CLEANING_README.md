# Bộ dữ liệu hội thoại đã làm sạch

Dữ liệu gốc được giữ nguyên. Bản mới nằm trong thư mục `cleaned/`.

- `cleaned/splits/train.jsonl`, `val.jsonl`, `test.jsonl`: hội thoại được chia lại theo nhóm mẫu gần trùng.
- Các tệp CSV tương ứng: cùng dữ liệu ở cấp tin nhắn.
- `cleaned/template_groups.csv`: ánh xạ cuộc hội thoại vào nhóm mẫu và split mới.
- `cleaned/cleaning_report.json`: phương pháp và thống kê sau làm sạch.

## Quy tắc

Chuẩn hóa chữ hoa/thường, bỏ dấu tiếng Việt, chuyển đ thành d, thay URL/tên miền/số bằng placeholder. Hai hội thoại được gom nếu Jaccard trên tập 3-gram trong từng tin nhắn >= 0,90 và có ít nhất 5 shingles chung. Chỉ gom nếu nhãn hội thoại và mức rủi ro khớp nhau.

Không xóa hội thoại, không tự sửa nhãn. Chia theo `conversation_label` ở cấp nhóm, với tỷ lệ mục tiêu 80/10/10. Một nhóm chỉ nằm trong một split.

## Giới hạn

Mã nguồn `scripts/generate_dataset.py` trong repository sinh ra corpus này. Hãy xem đây là dữ liệu tổng hợp theo mẫu, không phải 795 hội thoại thực tế đã được xác minh. Khi báo cáo kết quả phải nêu cả số hội thoại và số nhóm mẫu độc lập.

## Bộ SMS nhị phân riêng

`ml/user_collected_sms/clean_candidates.csv` chứa các dòng không phát hiện dấu hỏi nằm giữa từ. `encoding_review_required.csv` giữ nguyên các dòng có dấu hiệu mất ký tự tiếng Việt. Không tự khôi phục ký tự bị mất. Bộ SMS này là dữ liệu phân loại từng tin nhắn, không phải hội thoại nhiều lượt.

## Lưu ý về mã hóa tệp SMS nguồn

Tệp gốc `ml/du_lieu_mau.csv` không phải UTF-8 hợp lệ nên runner Linux không thể đọc trực tiếp. `ml/user_collected_sms/source_utf8_snapshot.csv` là bản văn bản được đọc từ nội dung GitHub và ghi lại ở UTF-8 để quy trình có thể tái lập. Các dấu `?` nằm giữa từ vẫn được giữ nguyên và đưa vào danh sách rà soát; không đoán lại ký tự đã mất. Tệp gốc không bị thay đổi.
