# ScamShield — phản hồi học máy từ người dùng

## Trong ứng dụng

Trong màn hình Theo dõi tin nhắn, mỗi tin nhắn có mục Góp ý kết quả để cải thiện mô hình. Người dùng chọn Lừa đảo, Spam/quảng cáo, Hợp lệ hoặc Chưa chắc; nhãn con của lừa đảo là tùy chọn. Phản hồi được lưu trên thiết bị, tối đa 500 mẫu. Ứng dụng không gửi nội dung tin nhắn đi khi lưu phản hồi và không tự huấn luyện lại tại chỗ.

## Xuất và nhập vào hàng đợi rà soát

1. Mở Tài khoản → Dữ liệu góp ý cho mô hình → Xuất CSV phản hồi mô hình.
2. Sao chép tệp CSV vào thư mục repo.
3. Chạy: python ml/merged/import_user_feedback.py <duong_dan_csv>

Script tạo ml/merged/hierarchical_label_review_user_feedback.csv. Mọi hàng mới đều ở pending_review hoặc uncertain; không được tự động coi là nhãn đúng.

## Xác minh và huấn luyện

Người rà soát phải đối chiếu bằng chứng độc lập, điền final_stage1_label và (nếu là scam) final_stage2_label, rồi mới đặt review_status=confirmed. Chỉ các hàng confirmed mới vào train. Dữ liệu test ngoài vẫn được giữ riêng, không dùng để huấn luyện hay chọn ngưỡng.

Chạy quy trình bằng các lệnh:

    python ml/merged/audit_hierarchical_labels.py
    python ml/merged/train_rule_loop.py
    python ml/merged/train_hierarchical.py
    python ml/merged/export_android_stage1.py --model ml/merged/stage1_logreg.joblib --evaluation ml/merged/hierarchical_evaluation.json --output ml/merged/android_stage1_preview.bin --info ml/merged/android_stage1_preview_info.json

Stage 1 được xuất riêng khi đạt ngưỡng kiểm thử nội bộ. Stage 2 chỉ được đưa vào app khi vượt qua kiểm định chất lượng và có đủ mẫu độc lập cho từng loại lừa đảo. Không tự động ghi đè mô hình đang dùng.
