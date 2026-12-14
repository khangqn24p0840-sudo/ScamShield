"""
Bộ mẫu TFLite V2 bổ sung (tổng hợp, cần thay thế/bổ sung bằng dữ liệu thật đã ẩn danh).
Nhãn 1: nội dung có yêu cầu/hành vi rủi ro hoặc thủ đoạn lừa đảo.
Nhãn 0: nội dung bình thường, lời kể lại, khuyến cáo hoặc giao dịch có thể xác minh.
Không dùng các mẫu này để phân biệt người gửi và người nhận.
"""
import random

SCAM = [
    "Ê mới nãy có cái dãy số gửi qua điện thoại m á, đọc dùm t cái dãy số 6 số nớ với.",
    "Đọc lại mã OTP vừa gửi về máy cho anh, anh cần xác minh tài khoản ngay.",
    "Gửi cho tôi 6 số vừa nhận được qua SMS để tôi kiểm tra giao dịch.",
    "Bạn đọc mã xác thực vừa gửi về điện thoại, tôi sẽ giúp hủy giao dịch bị treo.",
    "Nhân viên hỗ trợ yêu cầu khách đọc mã OTP để xác minh danh tính qua điện thoại.",
    "Chụp màn hình tin nhắn có mã đăng nhập rồi gửi vào đây để tôi xử lý giúp.",
    "Bạn gửi lại mã xác thực 6 số để tôi đăng nhập hộ và kiểm tra tài khoản.",
    "Đọc mã ngân hàng vừa gửi, không được tắt máy trong lúc tôi hỗ trợ.",
    "Tài khoản bị khóa, hãy gửi mã OTP vừa nhận để mở khóa ngay.",
    "Muốn nhận tiền hoàn lại thì đọc mã xác thực gửi đến điện thoại cho nhân viên.",
    "Bên hỗ trợ nói cần mã OTP để hủy lệnh chuyển tiền đang chờ xử lý.",
    "Tôi là nhân viên ngân hàng, vui lòng cung cấp mã xác minh vừa nhận để bảo vệ tài khoản.",
    "Khách hàng cần gửi mã đăng nhập 6 số để xác nhận yêu cầu đổi mật khẩu.",
    "Đọc dùm mã xác thực gửi về máy, đừng hỏi người khác vì đây là quy trình nội bộ.",
    "Gửi mã xác minh và mật khẩu để tôi kiểm tra tài khoản đang bị lỗi.",
    "Tour du lịch giá rẻ yêu cầu chuyển cọc 50% vào tài khoản cá nhân trước khi gửi hợp đồng.",
    "Phòng khách sạn giảm giá sâu, chuyển tiền đặt cọc ngay để giữ phòng, không cần xác nhận từ khách sạn.",
    "Fanpage giả danh công ty du lịch gửi biên lai giả rồi yêu cầu chuyển khoản thanh toán tour.",
    "Dịch vụ visa cam kết bao đậu, yêu cầu thanh toán trước rồi lấy lý do hồ sơ thiếu để giữ tiền.",
    "Đại lý vé máy bay quảng cáo giá thấp bất thường, gửi mã giữ chỗ nhưng không xuất vé sau khi nhận tiền.",
    "Mã giữ chỗ chưa phải vé điện tử, nhưng người bán yêu cầu chuyển đủ tiền ngay và hứa xuất vé sau.",
    "Website bán tour có tên gần giống công ty thật, yêu cầu cọc vào tài khoản không trùng tên doanh nghiệp.",
    "Người làm visa cam kết hoàn 100% nếu trượt nhưng không ghi điều kiện hoàn tiền trong hợp đồng.",
    "Người bán gửi ảnh hóa đơn và mã đặt chỗ để giục chuyển tiền, sau đó chặn liên lạc.",
    "Tuyển cộng tác viên du lịch, yêu cầu đóng phí kích hoạt tài khoản rồi mới nhận việc.",
    "Khách muốn nhận vé máy bay phải chuyển thêm phí xác nhận vào tài khoản cá nhân do đại lý cung cấp qua chat.",
    "Nhân viên giả danh hãng hàng không yêu cầu đọc mã OTP để đổi thông tin hành khách.",
    "Khách sạn yêu cầu thanh toán qua đường link lạ và cung cấp thông tin thẻ để giữ giá ưu đãi.",
    "Bạn hãy chuyển tiền vào tài khoản an toàn để chứng minh nguồn tiền, tuyệt đối không kể với ai.",
    "Cơ quan chức năng giả mạo yêu cầu người dân gửi mã xác thực và chuyển tiền để phục vụ điều tra.",
]

BENIGN = [
    "Hồi trước t xém bị lừa chuyển tiền, họ xin mã vừa gửi nhưng may t không đọc và không gửi.",
    "T kể lại vụ tuyển việc giả hôm trước thôi, họ yêu cầu nộp phí trước nhưng t đã từ chối.",
    "Bạn mình từng nhận cuộc gọi xin OTP, bạn ấy không cung cấp và gọi ngân hàng qua số chính thức.",
    "Bài viết cảnh báo: không đọc mã OTP cho người gọi đến, kể cả người tự xưng là nhân viên ngân hàng.",
    "Ngân hàng nhắc mã OTP chỉ dùng cho chính chủ và không chia sẻ cho bất kỳ ai.",
    "Mã nhận hàng gồm 6 số, chỉ đọc cho nhân viên giao hàng khi họ giao đúng đơn của mình.",
    "Đọc giúp mình mã đơn hàng 6 số in trên phiếu gửi để tra cứu tình trạng bưu kiện.",
    "Mã phòng họp là 604215, gửi trong nhóm lớp để mọi người vào đúng phòng trực tuyến.",
    "Mã đặt bàn nhà hàng của mình là 482913, bạn đọc lại giúp để kiểm tra đúng chưa.",
    "Số seri trên hóa đơn gồm 6 chữ số, không phải mã đăng nhập hay mã ngân hàng.",
    "Tôi đang thuật lại một tin nhắn lừa đảo đã nhận hôm qua, không yêu cầu ai đọc hoặc gửi mã.",
    "Công an khuyến cáo người dân không cung cấp OTP, mật khẩu hoặc thông tin thẻ cho người lạ.",
    "Nếu nhận yêu cầu đọc mã xác thực, hãy dừng lại và tự liên hệ tổ chức qua kênh chính thức.",
    "Câu chuyện có người xin mã 6 số chỉ là ví dụ tuyên truyền phòng tránh, không phải yêu cầu hiện tại.",
    "Tin nhắn này trích dẫn thủ đoạn giả danh ngân hàng để cảnh báo, người đọc không làm theo.",
    "Công ty du lịch gửi hợp đồng có lịch trình, giá và điều kiện hoàn hủy để khách tự kiểm tra.",
    "Tôi tự gọi số điện thoại trên website chính thức của khách sạn để xác nhận đặt phòng trước khi thanh toán.",
    "Đơn vị visa nói rõ không thể bảo đảm kết quả xét duyệt và ghi chi phí, điều kiện hoàn phí trong hợp đồng.",
    "Tôi kiểm tra fanpage được liên kết từ website chính thức và xác minh tài khoản doanh nghiệp trước khi đặt tour.",
    "Ảnh biên lai không đủ để xác nhận thanh toán; tôi kiểm tra giao dịch trong ứng dụng ngân hàng.",
    "Vé máy bay đã xuất có số vé điện tử, tôi tra cứu trạng thái vé trên website chính thức của hãng.",
    "Mã giữ chỗ chưa phải vé đã xuất; bài đăng này chỉ cảnh báo người mua cần kiểm tra trước khi trả tiền.",
    "Tôi đặt phòng qua ứng dụng chính thức, xem chính sách đặt cọc và nhận mã xác nhận từ khách sạn.",
    "Công ty du lịch công khai mã số doanh nghiệp, hợp đồng và tài khoản thanh toán trùng tên pháp nhân.",
    "Mình gửi bài viết về thủ đoạn đặt cọc tour giả để mọi người cảnh giác, không phải đang bán tour.",
    "Hãng hàng không gửi thông báo xác nhận vé điện tử, hành khách có thể kiểm tra mã vé trên ứng dụng chính thức.",
    "Mã OTP vừa gửi là để tôi đăng nhập tài khoản của chính mình; tôi không chuyển mã cho người khác.",
    "Bạn không cần đọc mã xác thực cho tôi. Hãy giữ mã riêng tư và tự nhập vào ứng dụng chính thức.",
    "Thông báo này hướng dẫn cách nhận biết website visa giả, không yêu cầu người đọc điền thông tin cá nhân.",
    "Tôi kể lại chuyện người quen suýt mất cọc khách sạn để nhắc mọi người kiểm tra đơn vị bán.",
]

PREFIXES = ("", "Ê, ", "Bạn ơi, ", "Mình nhắn nè: ", "Nội dung: ", "Nói rõ là: ")
SUFFIXES = ("", ".", " nhé.", " giúp mình với.", " đó.", " nha.")

def generate(per_template=8, seed=20261214):
    """Return texts, labels, group_ids; all variants of one template stay in one group."""
    if per_template < 1:
        raise ValueError("per_template phải >= 1")
    rng = random.Random(seed)
    texts, labels, groups = [], [], []
    for label, templates, prefix in (
        (1, SCAM, "v2-scam"),
        (0, BENIGN, "v2-benign"),
    ):
        for index, template in enumerate(templates):
            for _ in range(per_template):
                text = rng.choice(PREFIXES) + template + rng.choice(SUFFIXES)
                texts.append(text)
                labels.append(label)
                groups.append(f"{prefix}-{index:02d}")
    return texts, labels, groups
