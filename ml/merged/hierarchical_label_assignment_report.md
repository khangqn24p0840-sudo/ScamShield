# Báo cáo gắn nhãn sơ bộ – ScamShield hai tầng

Nhánh: `ml-data-merge-2026-12-05`

Nguồn rà soát: `ml/merged/hierarchical_label_review.csv` (2.275 bản ghi).
Bảng có nhãn cuối sơ bộ: `ml/merged/hierarchical_label_review_autolabeled.csv`.

## Kết quả hiện tại

| Trạng thái | Số dòng | Cách sử dụng |
|---|---:|---|
| `confirmed` | 1.645 | Được phép dùng cho lần huấn luyện thử, nhưng vẫn cần kiểm tra chất lượng |
| `pending_review` | 100 | Có nhãn đề xuất nhưng phải rà soát thêm; script không dùng |
| `uncertain` | 530 | Chưa đủ căn cứ; script không dùng |
| **Tổng** | **2.275** | |

### Tầng 1 – Trong 1.645 dòng confirmed

| Nhãn | Số dòng |
|---|---:|
| `legitimate` | 903 |
| `spam` | 597 |
| `scam` | 145 |

### Tầng 2 – Trong 145 dòng scam confirmed

| Nhãn | Số dòng | Nhóm nội dung độc lập ước tính (Jaccard 0,90) |
|---|---:|---:|
| `phishing` | 33 | 28 |
| `financial_scam` | 93 | 46 |
| `job_scam` | 12 | 12 |
| `impersonation_scam` | 7 | 7 |
| `other_scam` | 0 | 0 |

Số nhóm độc lập là kiểm tra sơ bộ theo độ tương đồng văn bản, không phải xác nhận chất lượng nhãn.

## Các giới hạn cần hiểu

1. Đây là đợt gắn nhãn có hỗ trợ bằng quy tắc nội dung và nhãn nguồn hiện có, không phải xác minh pháp chứng người gửi, tên miền hoặc giao dịch thực tế.
2. Với các mẫu âm tính thuộc nguồn `normal`/`legitimate`, giữ phân biệt không-lừa-đảo từ nhãn nguồn; các mẫu quảng cáo có dấu hiệu quảng bá rõ được chuyển sang `spam`. Mức độ người nhận có đồng ý nhận quảng cáo vẫn không có trong dữ liệu.
3. Mẫu đòi nợ, quảng cáo vay không rõ mục đích, tin nhắn chỉ có URL hoặc thiếu ngữ cảnh được để `uncertain` hoặc `pending_review`.
4. Tập external test 227 dòng vẫn được giữ riêng tại `hierarchical_external_test_review.csv`; không được dùng để huấn luyện.
5. Không có mẫu nào được gán `other_scam` với đủ độ tin cậy trong tập huấn luyện hiện tại.

## Trạng thái sẵn sàng huấn luyện

**Chưa sẵn sàng huấn luyện mô hình hai tầng 5 nhóm scam.**

Lý do chính: lớp `other_scam` hiện có 0 mẫu confirmed. Script `train_hierarchical.py` được cấu hình kiểm tra đủ 3 lớp tầng 1 và 5 lớp tầng 2, đồng thời giữ các nhóm văn bản gần trùng nhau trong cùng split. Script sẽ dừng với thông báo lớp còn thiếu, thay vì huấn luyện một mô hình thiếu lớp.

Cần bổ sung và xác minh dữ liệu thật sự thuộc `other_scam` (và thêm ví dụ đa dạng hơn cho các lớp ít mẫu) trước khi chạy huấn luyện. Không nên tự gán một mẫu vào `other_scam` chỉ để làm đủ lớp.

## Lệnh sau khi bổ sung và rà soát xong

```powershell
python ml\merged\train_hierarchical.py --check-only
python ml\merged\train_hierarchical.py
```

Chỉ xuất hai file TFLite sau khi kết quả validation/test đạt tiêu chí. Lệnh export khi sẵn sàng:

```powershell
python ml\merged\train_hierarchical.py --export-tflite
```

File huấn luyện hiện đọc `hierarchical_label_review_autolabeled.csv` và chỉ dùng các dòng có `review_status=confirmed`.


## Nguồn bổ sung từ người dùng

Có thể bổ sung dữ liệu cộng đồng cho `other_scam` và các lớp scam còn lại. Bản báo cáo người dùng chỉ là ứng viên; phải ẩn danh, có consent, được người rà soát xác minh rồi mới nhập vào tập huấn luyện. File mẫu và script nằm trong:
- `user_contributed_scam_template.csv`
- `user_contribution_guidelines.md`
- `prepare_user_contributions.py`

Hiện chưa có mẫu cộng đồng nào được xác nhận hoặc nhập vào tập huấn luyện.
