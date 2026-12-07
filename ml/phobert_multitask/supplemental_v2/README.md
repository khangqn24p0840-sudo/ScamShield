# ScamShield supplemental conversation dataset v2

Bản v2 mở rộng riêng dữ liệu tổng hợp để giảm sự lệ thuộc giữa `conversation_label` và `conversation_risk`. Bộ dữ liệu tuân theo quy chuẩn gắn nhãn 1.0.

## Quy mô và cách chia

- 256 hội thoại tổng hợp, 16 hội thoại cho mỗi tổ hợp nhãn-rủi ro được quy chuẩn cho phép.
- 128 train, 64 validation và 64 test.
- Mỗi tổ hợp có 8 train, 4 validation và 4 test; mỗi hội thoại có một template group riêng.
- Các tổ hợp không được tạo: `REPORT_ONLY + SCAM_LIKELY` và `NORMAL_CONVERSATION + SCAM_LIKELY`, vì sẽ trái với định nghĩa quy chuẩn trong phạm vi dữ liệu được viết ở đây.

## Nội dung

Có tiến trình nhiều lượt hợp pháp/đáng ngờ/thiếu dữ kiện; yêu cầu trực tiếp an toàn/đáng ngờ/mơ hồ; kể lại lời lừa đảo; trao đổi phòng tránh; trò chuyện đời thường; đoạn trích thiếu ngữ cảnh. Các ví dụ có nhắc OTP, chuyển tiền, mật khẩu, giấy tờ, liên kết, cài ứng dụng, chia sẻ màn hình; một số mẫu dùng teencode và xuống dòng.

## Nguồn gốc và giới hạn

Tất cả là `synthetic_assistant_draft`, do trợ lý soạn để kiểm thử quy chuẩn, không phải tin nhắn người dùng thật. Mỗi hội thoại có giải thích nhãn và trạng thái `draft_requires_human_review`. Cần người có chuyên môn rà soát trước khi xem đây là gold labels. Không dùng số liệu audit trên dữ liệu tổng hợp để tuyên bố hiệu quả ngoài thực tế.

Dữ liệu v2 được lưu độc lập. Nó không ghi đè 795 hội thoại ban đầu, không sửa v1, không thay checkpoint epoch 5, và chưa được ghép vào đầu vào của trainer.

## Kiểm định

Từ thư mục gốc:

```bash
python -m ml.phobert_multitask.validate_supplemental_v2 --repo-root .
```

Validator kiểm tra schema, nhãn, phân bố 16 tổ hợp, ID, manifest, split isolation, gần trùng lặp với dữ liệu v1 và corpus gốc; sau đó chạy audit baseline trên v2 riêng và trên dữ liệu gốc + v1 + v2.
