# Báo cáo gắn nhãn sơ bộ – ScamShield hai tầng

Nhánh: `ml-data-merge-2026-12-05`

Nguồn rà soát: `ml/merged/hierarchical_label_review.csv` (2.275 bản ghi).
Bảng có nhãn cuối sơ bộ: `ml/merged/hierarchical_label_review_autolabeled.csv`.

## Kết quả hiện tại

| Trạng thái | Số dòng | Cách sử dụng |
|---|---:|---|
| `confirmed` | 1.645 | Có thể dùng cho huấn luyện thử sau khi kiểm tra điều kiện dữ liệu |
| `pending_review` | 100 | Cần rà soát thêm; script không dùng |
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

Không còn lớp `other_scam`. Mười hai dòng thuộc source_category cũ `other_scam` đã được xét theo nội dung; không tạo một lớp tầng 2 riêng.

Số nhóm độc lập là kiểm tra sơ bộ theo độ tương đồng văn bản, không phải xác nhận chất lượng nhãn.

## Các giới hạn cần hiểu

1. Đây là đợt gắn nhãn có hỗ trợ bằng quy tắc nội dung và nhãn nguồn hiện có, không phải xác minh pháp chứng người gửi, tên miền hoặc giao dịch thực tế.
2. Với các mẫu âm tính thuộc nguồn `normal`/`legitimate`, giữ phân biệt không-lừa-đảo từ nhãn nguồn; các mẫu quảng cáo có dấu hiệu quảng bá rõ được chuyển sang `spam`. Mức độ người nhận có đồng ý nhận quảng cáo không có trong dữ liệu.
3. Mẫu đòi nợ, quảng cáo vay không rõ mục đích, tin nhắn chỉ có URL hoặc thiếu ngữ cảnh được để `uncertain` hoặc `pending_review`.
4. Tập external test 227 dòng vẫn được giữ riêng tại `hierarchical_external_test_review.csv`; không được dùng để huấn luyện.
5. Nếu một mẫu scam không phù hợp rõ với bốn nhóm tầng 2 hiện tại, để `uncertain` thay vì ép vào một lớp.

## Trạng thái sẵn sàng huấn luyện

**Chưa sẵn sàng huấn luyện mô hình hai tầng.**

Các lớp tầng 2 hiện có số lượng còn thấp, đặc biệt `impersonation_scam` (7 nhóm độc lập ước tính). Script vẫn kiểm tra đủ ba lớp tầng 1, đủ bốn lớp tầng 2 và tối thiểu 5 nhóm văn bản gần-trùng độc lập cho mỗi lớp lá. Đạt ngưỡng kỹ thuật này không đồng nghĩa dữ liệu đã đủ đa dạng hoặc mô hình đáng tin cậy.

## Lệnh kiểm tra

```powershell
python ml\merged\train_hierarchical.py --check-only
python ml\merged\train_hierarchical.py
```

Chỉ xuất hai file TFLite sau khi kết quả validation/test đạt tiêu chí:

```powershell
python ml\merged\train_hierarchical.py --export-tflite
```

File huấn luyện đọc `hierarchical_label_review_autolabeled.csv` và chỉ dùng các dòng có `review_status=confirmed`. Tập external test vẫn độc lập.
