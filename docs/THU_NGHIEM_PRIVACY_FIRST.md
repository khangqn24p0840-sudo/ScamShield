# Thu nghiem: ScamShield opt-in protection flow

## Muc tieu

Thu nghiem luong hoi quyen minh bach cho bao ve cuoc goi va chat. Nhanh nay khong thay doi `main`.

## Nguyen tac bat buoc

- Khong co mot nut chap thuan tong the de tu dong cap moi quyen Android. Quyen runtime, vai tro he thong, Accessibility va MediaProjection co man hinh cap rieng cua Android; chi yeu cau khi nguoi dung bat tinh nang lien quan.
- Khong chup man hinh lien tuc va khong doc noi dung cua tat ca ung dung. Khong thu thap noi dung chat trong nen khi nguoi dung chua bat rieng tinh nang.
- Khong thu am cuoc goi ngam. Khong tu dong bat microphone khi cuoc goi bat dau.
- Khong luu anh man hinh, ban ghi am thanh hoac transcript day du mac dinh. Phai co gioi han luu tru, xoa du lieu va thong bao ro rang neu co xu ly tren may chu.

## Luong de xuat

### Cuoc goi

1. Phat hien su kien cuoc goi den/di bang API Android duoc phep.
2. Hien thong bao co hanh dong mo hop thoai nho: "Bat kiem tra dau hieu giong AI cho cuoc goi nay?"
3. Mac dinh la tu choi; chi sau khi nguoi dung bam Dong y moi kiem tra RECORD_AUDIO va bat dau luong phan tich neu Android/ thiet bi cho phep.
4. Neu khong the truy cap am thanh cuoc goi tren thiet bi, hien thong bao gioi han; khong tim cach vuot han che he thong.
5. Dung xu ly ngay khi cuoc goi ket thuc, nguoi dung tat tinh nang, hoac quyen bi thu hoi.

### Tin nhan

1. Bo luong chon tung lien he lam dieu kien bat buoc; thay bang lua chon bat/tat theo tung ung dung duoc ho tro.
2. Khong tu dong bat theo doi sau cai dat. Giai thich ro Accessibility co the doc noi dung dang hien tren man hinh va yeu cau nguoi dung tu mo cai dat he thong.
3. Mac dinh uu tien quet theo yeu cau cua nguoi dung (nut "Quet man hinh nay") va chi lay van ban dang hien thi trong cua so ung dung duoc cho phep.
4. Neu sau nay thu nghiem quet theo su kien khi nguoi dung dang mo ung dung, phai co cong tac bat rieng, danh sach package allowlist, chi doc node van ban dang hien thi, bo qua truong nhap lieu/password, va nut dung ro rang. Khong chup screenshot, khong quet app khac, khong thu thap toan bo lich su chat.
5. Khong gui noi dung len backend neu chua thong bao ro rang va co dong y rieng cho xu ly tren may chu. Uu tien phan tich tren thiet bi; redaction truoc khi gui neu can.

## Hien trang repo da kiem tra tren main

- `ChatAccessibilityService` hien chi hoat dong khi co ca in-app consent va Accessibility approval; gioi han package theo target da chon, doc node van ban hien thi va khong chup screenshot.
- `ConversationAiMonitor` co co che opt-in rieng va gui transcript da redact toi endpoint backend. Khong nen tu dong bat co che nay chi vi nguoi dung cai app.
- `ListenService` hien dung Android SpeechRecognizer tren microphone va can nguoi dung bat; day la nhan dang noi dung loi noi, chua phai phan loai audio deepfake.
- `PhoneStateReceiver` hien xu ly cuoc goi den tren nhanh du phong; chua co luong UI dong y cho tung cuoc goi.

## Dieu kien truoc khi code va phat hanh

- Kiem tra API level, han che background activity launch va chinh sach Google Play cho Accessibility/Call Log/SMS.
- Dung notification action thay vi tu y mo activity tu background neu Android chan.
- Kiem thu tren nhieu OEM; khong tuyen bo voice deepfake hoat dong neu chua co model audio duoc dong goi va danh gia voi am thanh tieng Viet thuc te.
- Them test cho: tu choi, cap quyen, thu hoi quyen, ket thuc cuoc goi, doi app, va xoa du lieu.
