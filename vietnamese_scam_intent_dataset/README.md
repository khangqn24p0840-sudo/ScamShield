# Bộ dữ liệu Hội thoại Lừa đảo & Ý định Tiếng Việt (PhoBERT Phân cấp)

Bộ dữ liệu JSONL được xây dựng theo đúng cấu trúc 3 nhóm nhãn dành cho mô hình PhoBERT phân cấp (cấp tin nhắn + cấp hội thoại), bao gồm đầy đủ 5 nhóm dữ liệu bắt buộc (Teencode ~22–25% phân bổ đều, tin nhắn chia nhỏ nhiều lượt, trích dẫn lời kể, ví dụ đối chứng gây nhầm lẫn, và hội thoại thao túng leo thang theo trình tự).

## Cấu trúc thư mục

- `full_dataset.jsonl`: Toàn bộ 760 hội thoại (~5.000+ tin nhắn).
- `splits/train.jsonl`: Tập huấn luyện (80%, phân tầng theo `conversation_label`).
- `splits/val.jsonl`: Tập kiểm định (10%).
- `splits/test.jsonl`: Tập kiểm thử (10%).
- `stats/dataset_stats.json`: Thống kê phân bố nhãn, hành động, dấu hiệu và tỷ lệ teencode.
- `scripts/generate_dataset.py`: Mã nguồn sinh dữ liệu có thể mở rộng lên 2.000–5.000+ hội thoại.
- `scripts/validate_dataset.py`: Script kiểm định schema JSONL, tính liên tục `turn_id` / `time_seconds`, ngưỡng tối thiểu 300 mẫu/nhãn ý định và kiểm tra rò rỉ dữ liệu giữa các tập chia.

## Kiểm định nhanh

```bash
python3 scripts/validate_dataset.py
```
