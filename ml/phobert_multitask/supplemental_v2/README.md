# ScamShield supplemental conversation dataset v2

Bản v2 là **dữ liệu tổng hợp dạng nháp** theo quy chuẩn gắn nhãn 1.0; tất cả mẫu đều cần người rà soát trước khi trở thành gold labels.

## Quy mô sau rà soát

- 256 hội thoại, 688 tin nhắn, 16 tổ hợp kiểu hội thoại–rủi ro được quy chuẩn cho phép.
- 128 train, 64 validation và 64 test.
- Mỗi tổ hợp có 8 train, 4 validation và 4 test.
- Có 16 nhóm chủ đề/ngữ cảnh (`scenario_domain_id`); mỗi nhóm chỉ xuất hiện trong một split: 8 nhóm train, 4 validation, 4 test.

## Nội dung đã rà soát

- `REPORT_ONLY`: người kể trích dẫn/chuyển tiếp nội dung; không coi lời trích dẫn là yêu cầu do người kể đưa ra.
- `SAFETY_DISCUSSION`: phân biệt lời khuyên phòng tránh thật với lời khuyên giả dạng an toàn nhưng yêu cầu hành động nguy hiểm.
- `SINGLE_DIRECT_REQUEST + BENIGN`: bổ sung tình huống OTP nhập trong ứng dụng chính thức do người dùng tự mở và giấy tờ học sinh/sinh viên nộp qua cổng học bổng chính thức.
- Sửa cờ trích dẫn sai, câu hướng dẫn xác minh không tự nhiên và câu xác nhận không phù hợp với hành động thực tế.
- Chi tiết: `quality_review_report.json`.

## Nguồn gốc và giới hạn

Tất cả mẫu vẫn có nguồn `synthetic_assistant_draft` và trạng thái `draft_requires_human_review`. Đây không phải tin nhắn người dùng thật, chưa phải gold labels. Rà soát hiện tại là kiểm tra tự động kết hợp đánh giá của trợ lý, chưa có người gắn nhãn độc lập thứ hai.

V2 được lưu riêng; 795 hội thoại gốc và v1 không bị thay đổi. Trainer chưa tự động sử dụng v2.

## Kiểm định

```bash
python -m ml.phobert_multitask.validate_supplemental_v2 --repo-root .
```


## Kết quả kiểm định sau rà soát chất lượng

GitHub Actions run [47816145505](https://github.com/khangqn24p0840-sudo/ScamShield/actions/runs/47816145505) hoàn thành thành công tất cả bước:

- 256 hội thoại / 688 tin nhắn; 16 nhóm chủ đề được chia riêng: 8 train, 4 validation, 4 test.
- 0 nhóm chủ đề xuyên split; 0 cặp gần trùng v2 với dữ liệu gốc/v1 theo ngưỡng Jaccard của validator.
- 32 mẫu REPORT_ONLY và 48 mẫu SAFETY_DISCUSSION qua kiểm tra riêng.
- Không còn cờ quote sai trong lời khuyên an toàn; ví dụ OTP hợp pháp và nộp giấy tờ qua cổng chính thức đều được kiểm tra.
- Unit tests và py_compile: PASS.

Baseline chỉ dùng conversation_label trên dữ liệu gốc + v1 + v2:

| Train | Validation | Test |
|---:|---:|---:|
| 87.50% | 68.75% | 67.74% |

Đây là phép đoán theo nhãn đa số, không phải điểm PhoBERT. V2 vẫn là synthetic draft cần người duyệt; trainer chưa lấy bộ này làm đầu vào.
