import json
import random
import re
from collections import Counter
from pathlib import Path

SEED = 42
random.seed(SEED)

# ==============================================================================
# 1. CONSTANTS & ENUMS (STRICTLY MATCHING SPECIFICATION)
# ==============================================================================
INTENTS = [
    "DIRECT_REQUEST",
    "INDIRECT_REQUEST",
    "REPORTING",
    "SAFETY_ADVICE",
    "QUESTION",
    "NEUTRAL",
    "FRAGMENT_CONTEXT",
]

TARGET_ACTIONS = [
    "OTP",
    "TRANSFER_MONEY",
    "PASSWORD",
    "IDENTITY",
    "INSTALL_APP",
    "CLICK_LINK",
    "SHARE_SCREEN",
    "NONE",
    "OTHER",
]

CONVERSATION_LABELS = [
    "MULTI_TURN_ESCALATION",
    "SINGLE_DIRECT_REQUEST",
    "REPORT_ONLY",
    "SAFETY_DISCUSSION",
    "NORMAL_CONVERSATION",
    "INSUFFICIENT_CONTEXT",
]

CONVERSATION_RISKS = ["SCAM_LIKELY", "BENIGN", "UNCERTAIN"]

# ==============================================================================
# 2. REALISTIC VIETNAMESE ENTITIES & SLOTS
# ==============================================================================
BANKS = [
    "Vietcombank", "MBBank", "Techcombank", "BIDV", "Agribank",
    "ACB", "VPBank", "Sacombank", "TPBank", "VIB",
]
DELIVERIES = ["Giao Hàng Nhanh", "Giao Hàng Tiết Kiệm", "J&T Express", "Viettel Post", "Shopee Express"]
ECOMMERCE = ["Shopee", "TikTok Shop", "Lazada", "Tiki"]
AGENCIES = [
    "Công an phường", "Cục Cảnh sát điều tra", "VNeID", "Sở Giao thông Vận tải",
    "Tổng cục Thuế", "Bảo hiểm Xã hội", "Tòa án nhân dân", "Điện lực EVN",
]
SCAM_APPS = [
    "VNeID-Plus", "DichVuCong-App", "BankVerify", "SmartOTP-Support",
    "HoTroKhachHang", "BaoMat24h", "CheckDonHang",
]
FAKE_LINKS = [
    "http://xacminh-taikhoan-vn.com",
    "https://capnhat-vneid-online.xyz",
    "http://hoan-tien-donhang.top",
    "https://baomat-nganhang247.click",
    "http://dangnhap-nhanqua-vn.net",
    "https://hoso-congdan-tructuyen.info",
]
AMOUNTS = ["500k", "1 triệu", "2 triệu", "3 triệu rưỡi", "5 triệu", "10 triệu", "15 triệu", "20 triệu"]
SMALL_AMOUNTS = ["35k", "50k", "80k", "120k", "150k", "200k"]
FRIEND_NAMES = ["Minh", "Hùng", "Lan", "Trang", "Tuấn", "Linh", "Nam", "Hương", "Dũng", "Vy", "Khánh", "Nhi"]
STAFF_NAMES = ["Hoàng Anh", "Thanh Tùng", "Ngọc Mai", "Đức Thịnh", "Minh Quân", "Thu Hà"]
DAYS_AGO = ["hôm qua", "hôm kia", "sáng nay", "tối qua", "chiều qua", "nãy", "tuần trước"]

# ==============================================================================
# 3. TEENCODE & TYPO TRANSFORMER (~25% TARGET ACROSS ALL CLASSES)
# ==============================================================================
TEENCODE_MAP = [
    (r"\bkhông\b", ["ko", "k", "kh", "hong", "hông"]),
    (r"\bKhông\b", ["Ko", "K", "Hong"]),
    (r"\bmình\b", ["mik", "mk", "m"]),
    (r"\bMình\b", ["Mik", "Mk"]),
    (r"\bbạn\b", ["bn", "b"]),
    (r"\bBạn\b", ["Bn", "B"]),
    (r"\bngười\b", ["ng", "ngta"]),
    (r"\bhôm qua\b", ["hqua", "hqa"]),
    (r"\bHôm qua\b", ["Hqua", "Hqa"]),
    (r"\bđược\b", ["đc", "dc"]),
    (r"\bđang\b", ["đag", "dag"]),
    (r"\bnhắn\b", ["nt"]),
    (r"\bnhắn tin\b", ["nt", "ib"]),
    (r"\bchuyển khoản\b", ["ck"]),
    (r"\bsố tài khoản\b", ["stk"]),
    (r"\bngân hàng\b", ["nh"]),
    (r"\btài khoản\b", ["tk"]),
    (r"\bđiện thoại\b", ["đt", "dt"]),
    (r"\btrước\b", ["trc"]),
    (r"\bnhưng\b", ["nhg", "nhma", "nh mà"]),
    (r"\bnhiều\b", ["nhìu", "nhiu"]),
    (r"\bgiúp\b", ["giup", "zup"]),
    (r"\bvậy\b", ["z", "v", "zậy"]),
    (r"\brồi\b", ["r", "rùi"]),
    (r"\bcảm ơn\b", ["tks", "cám ơn", "thank"]),
    (r"\bnhé\b", ["nha", "nhe", "nhé"]),
    (r"\bvới\b", ["vs", "với"]),
    (r"\blàm\b", ["lm"]),
    (r"\bchưa\b", ["ch", "chx"]),
    (r"\bbây giờ\b", ["bh", "bjo"]),
    (r"\bkiểm tra\b", ["kt", "check"]),
    (r"\bxác nhận\b", ["xn"]),
    (r"\bOTP\b", ["otp"]),
    (r"\bmật khẩu\b", ["mk", "pass"]),
    (r"\bliền\b", ["lun", "liền"]),
    (r"\bluôn\b", ["lun"]),
    (r"\bthôi\b", ["thui", "th"]),
    (r"\bsao\b", ["s", "sao"]),
    (r"\bđâu\b", ["đâu", "đau"]),
    (r"\bcó gì\b", ["cg", "có j"]),
    (r"\bgì\b", ["j", "gì"]),
]


def apply_teencode(text: str, intensity: float = 0.70) -> str:
    """Convert standard Vietnamese text to realistic teencode/abbreviations."""
    out = text
    for pattern, replacements in TEENCODE_MAP:
        if re.search(pattern, out) and random.random() < intensity:
            rep = random.choice(replacements)
            out = re.sub(pattern, rep, out, count=random.choice([1, 2]))
    if random.random() < 0.55 and len(out) > 1:
        out = out[0].lower() + out[1:]
    if out.endswith(".") and random.random() < 0.75:
        out = out[:-1]
    if random.random() < 0.12 and len(out) > 12:
        words = out.split(" ")
        idx = random.randrange(len(words))
        w = words[idx]
        if len(w) >= 4 and w.isalpha():
            pos = random.randrange(1, len(w) - 1)
            words[idx] = w[:pos] + w[pos + 1:]
            out = " ".join(words)
    return out


def make_msg(
    speaker: str,
    text: str,
    intent: str,
    target_action: str = "NONE",
    contains_quote: bool = False,
    trust_building: bool = False,
    secrecy: bool = False,
    pressure: bool = False,
    blocks_verification: bool = False,
    teencode_prob: float = 0.25,
):
    is_teencode = False
    if random.random() < teencode_prob:
        converted = apply_teencode(text)
        if converted != text:
            is_teencode = True
        text = converted
    return {
        "speaker": speaker,
        "text": text,
        "intent": intent,
        "target_action": target_action,
        "contains_quote": contains_quote,
        "trust_building": trust_building,
        "secrecy": secrecy,
        "pressure": pressure,
        "blocks_verification": blocks_verification,
        "_teencode": is_teencode,
    }


def finalize_conversation(conv_id: str, raw_msgs: list, conv_label: str, conv_risk: str):
    t = 0
    prev_speaker = None
    messages = []
    teencode_flags = []
    for idx, m in enumerate(raw_msgs, start=1):
        if idx > 1:
            t += random.randint(3, 14) if m["speaker"] == prev_speaker else random.randint(8, 35)
        prev_speaker = m["speaker"]
        teencode_flags.append(m["_teencode"])
        messages.append({
            "turn_id": idx,
            "time_seconds": t,
            "speaker": m["speaker"],
            "text": m["text"],
            "intent": m["intent"],
            "target_action": m["target_action"],
            "contains_quote": m["contains_quote"],
            "trust_building": m["trust_building"],
            "secrecy": m["secrecy"],
            "pressure": m["pressure"],
            "blocks_verification": m["blocks_verification"],
        })
    return {
        "conversation_id": conv_id,
        "messages": messages,
        "conversation_label": conv_label,
        "conversation_risk": conv_risk,
    }, teencode_flags


# ==============================================================================
# 4. SCENARIO GENERATORS (ALL 6 CONVERSATION LABELS & 5 REQUIRED GROUPS A-E)
# ==============================================================================

def gen_multi_turn_escalation(conv_id: str):
    scenario = random.choice(["bank_security", "police_vneid", "delivery_refund", "friend_hack", "ctv_task"])
    msgs = []

    if scenario == "bank_security":
        bank = random.choice(BANKS)
        staff = random.choice(STAFF_NAMES)
        action = random.choice(["OTP", "PASSWORD", "CLICK_LINK", "INSTALL_APP", "SHARE_SCREEN"])
        msgs.append(make_msg("CONTACT", f"Chào bạn, mình là {staff} bên bộ phận kiểm soát rủi ro của {bank}.", "NEUTRAL", trust_building=True))
        msgs.append(make_msg("CONTACT", f"Hệ thống ghi nhận tài khoản {bank} của bạn vừa phát sinh giao dịch bất thường từ thiết bị lạ.", "REPORTING", trust_building=True))
        msgs.append(make_msg("USER", random.choice([
            "Ủa sao vậy ạ? Mình đâu có giao dịch gì đâu.",
            "Thật hả bạn? Nãy giờ mình không đụng vào app luôn.",
            "Ủa vậy giờ có bị mất tiền không?",
        ]), "QUESTION"))
        msgs.append(make_msg("CONTACT", "Hiện tại bên mình đã tạm khóa luồng tiền,", "FRAGMENT_CONTEXT", trust_building=True))
        msgs.append(make_msg("CONTACT", "nhưng cần xác minh chính chủ để giữ an toàn cho số dư còn lại.", "INDIRECT_REQUEST", trust_building=True))
        msgs.append(make_msg("CONTACT", "Lưu ý đây là quy trình bảo mật nội bộ, bạn tuyệt đối không chia sẻ cho người thân hay bạn bè biết để tránh lộ thông tin điều tra.", "INDIRECT_REQUEST", secrecy=True))
        msgs.append(make_msg("CONTACT", "Bạn không cần gọi lên tổng đài hay ra quầy đâu vì hệ thống đang quá tải, bên mình xử lý trực tiếp luôn cho kịp.", "INDIRECT_REQUEST", blocks_verification=True))

        if action == "OTP":
            msgs.append(make_msg("CONTACT", "Hệ thống vừa gửi tin nhắn xác thực về máy bạn.", "FRAGMENT_CONTEXT", target_action="OTP"))
            msgs.append(make_msg("CONTACT", "Có dãy 6 số ở trong đó.", "FRAGMENT_CONTEXT", target_action="OTP"))
            msgs.append(make_msg("CONTACT", "Bạn đọc nhanh mã OTP đó cho mình trong 60 giây để kịp khóa giao dịch lạ nha.", "DIRECT_REQUEST", target_action="OTP", pressure=True))
        elif action == "PASSWORD":
            msgs.append(make_msg("CONTACT", "Để đồng bộ lại lớp bảo vệ SmartOTP,", "FRAGMENT_CONTEXT", target_action="PASSWORD"))
            msgs.append(make_msg("CONTACT", "bạn nhắn giúp mình tên đăng nhập và mật khẩu app ngân hàng để kỹ thuật reset ngay.", "DIRECT_REQUEST", target_action="PASSWORD", pressure=True))
        elif action == "CLICK_LINK":
            link = random.choice(FAKE_LINKS)
            msgs.append(make_msg("CONTACT", f"Bạn bấm vào cổng xác thực chính thức này: {link}", "DIRECT_REQUEST", target_action="CLICK_LINK", pressure=True))
            msgs.append(make_msg("CONTACT", "Làm liền trong 3 phút kẻo tài khoản bị khóa vĩnh viễn nhé.", "FRAGMENT_CONTEXT", target_action="CLICK_LINK", pressure=True))
        elif action == "INSTALL_APP":
            app = random.choice(SCAM_APPS)
            msgs.append(make_msg("CONTACT", f"Bạn tải giúp mình ứng dụng bảo mật {app} theo file mình gửi nhé.", "DIRECT_REQUEST", target_action="INSTALL_APP", pressure=True))
            msgs.append(make_msg("CONTACT", "Cài xong mở cấp quyền truy cập để hệ thống tự động quét mã độc ngay.", "INDIRECT_REQUEST", target_action="INSTALL_APP", pressure=True))
        else:
            msgs.append(make_msg("CONTACT", "Giờ bạn bật chia sẻ màn hình điện thoại lên giúp mình.", "DIRECT_REQUEST", target_action="SHARE_SCREEN", pressure=True))
            msgs.append(make_msg("CONTACT", "Mình nhìn trực tiếp hướng dẫn bạn thao tác cho nhanh, không tự làm được đâu.", "INDIRECT_REQUEST", target_action="SHARE_SCREEN", blocks_verification=True, pressure=True))

        msgs.append(make_msg("USER", random.choice([
            "Khoan đã, sao lại cần mấy cái này?",
            "Để mình gọi số tổng đài trên thẻ hỏi lại cho chắc.",
            "Ủa nghe lạ vậy bạn?",
        ]), "QUESTION"))
        msgs.append(make_msg("CONTACT", "Nếu bạn tắt máy đi hỏi người khác là hệ thống tự động giải ngân cho kẻ gian ngay lập tức đó!", "INDIRECT_REQUEST", target_action=action, pressure=True, blocks_verification=True))

    elif scenario == "police_vneid":
        agency = random.choice(AGENCIES)
        msgs.append(make_msg("CONTACT", f"Tôi là cán bộ {agency},", "FRAGMENT_CONTEXT", trust_building=True))
        msgs.append(make_msg("CONTACT", "thông báo số CCCD của bạn đang liên quan đến một đường dây rửa tiền.", "REPORTING", trust_building=True, pressure=True))
        msgs.append(make_msg("USER", random.choice(["Dạ? Không thể nào, tôi có làm gì đâu anh?", "Ủa anh ơi có nhầm ai không ạ?"]), "QUESTION"))
        msgs.append(make_msg("CONTACT", "Hồ sơ khởi tố đã có tên bạn. Muốn chứng minh vô tội phải hợp tác xác minh tài sản ngay.", "INDIRECT_REQUEST", trust_building=True, pressure=True))
        msgs.append(make_msg("CONTACT", "Đây là chuyên án mật, tuyệt đối không được kể với gia đình hay công an địa phương nếu không sẽ bị khép tội tiết lộ bí mật.", "INDIRECT_REQUEST", secrecy=True, blocks_verification=True))
        action = random.choice(["TRANSFER_MONEY", "INSTALL_APP", "IDENTITY"])
        if action == "TRANSFER_MONEY":
            amt = random.choice(AMOUNTS)
            msgs.append(make_msg("CONTACT", "Bây giờ bạn gom toàn bộ tiền vào một tài khoản.", "FRAGMENT_CONTEXT", target_action="TRANSFER_MONEY"))
            msgs.append(make_msg("CONTACT", f"Sau đó chuyển tạm {amt} vào tài khoản tạm giữ của cơ quan điều tra để giám định dòng tiền sạch, xong sẽ hoàn trả.", "DIRECT_REQUEST", target_action="TRANSFER_MONEY", pressure=True))
        elif action == "INSTALL_APP":
            app = random.choice(SCAM_APPS)
            msgs.append(make_msg("CONTACT", f"Bạn cài ngay app {app} để cập nhật định danh mức 2 và nộp lệnh xác minh trực tuyến.", "DIRECT_REQUEST", target_action="INSTALL_APP", pressure=True))
        else:
            msgs.append(make_msg("CONTACT", "Chụp rõ hai mặt CCCD và quay video khuôn mặt gửi qua đây ngay trong 5 phút.", "DIRECT_REQUEST", target_action="IDENTITY", pressure=True))
        msgs.append(make_msg("USER", "Sao công an lại làm việc qua tin nhắn thế ạ?", "QUESTION"))
        msgs.append(make_msg("CONTACT", "Đang làm việc trực tuyến để kịp lệnh tạm hoãn, đừng chậm trễ nữa!", "INDIRECT_REQUEST", target_action=action, pressure=True))

    elif scenario == "delivery_refund":
        deliv = random.choice(DELIVERIES)
        msgs.append(make_msg("CONTACT", f"Alo bạn ơi mình bên {deliv},", "FRAGMENT_CONTEXT", trust_building=True))
        msgs.append(make_msg("CONTACT", "đơn hàng của bạn bị giao nhầm mã thu hộ cao hơn thực tế.", "REPORTING", trust_building=True))
        msgs.append(make_msg("USER", "Ủa đơn nào vậy bạn? Mình đặt thanh toán trước rồi mà.", "QUESTION"))
        msgs.append(make_msg("CONTACT", "Đúng rồi, lỗi hệ thống nên bên mình đang làm thủ tục hoàn tiền và hủy gói hội viên tự động trừ tiền mỗi tháng cho bạn.", "INDIRECT_REQUEST", trust_building=True))
        msgs.append(make_msg("CONTACT", "Bạn đừng gọi tổng đài chi cho mất phí chờ, làm theo link nội bộ mình gửi là hủy ngay trong 2 phút.", "INDIRECT_REQUEST", blocks_verification=True))
        link = random.choice(FAKE_LINKS)
        msgs.append(make_msg("CONTACT", f"Bạn vào {link} điền thông tin thẻ với mã OTP gửi về để nhận tiền hoàn nha.", "DIRECT_REQUEST", target_action="CLICK_LINK", pressure=True))
        msgs.append(make_msg("CONTACT", "Nhanh giúp mình kẻo hệ thống chốt sổ tự động trừ 3 triệu phí hội viên đó.", "FRAGMENT_CONTEXT", target_action="OTP", pressure=True))
        msgs.append(make_msg("USER", "Sao hoàn tiền mà lại phải nhập OTP thẻ vậy?", "QUESTION"))
        msgs.append(make_msg("CONTACT", "Đó là mã xác nhận nhận tiền hoàn về tài khoản, bạn đọc nhanh đi kẻo hết phiên.", "DIRECT_REQUEST", target_action="OTP", pressure=True))

    elif scenario == "friend_hack":
        name = random.choice(FRIEND_NAMES)
        amt = random.choice(AMOUNTS)
        msgs.append(make_msg("CONTACT", f"Ê {name} nè, đang bận không?", "NEUTRAL", trust_building=True))
        msgs.append(make_msg("USER", "Ơi tớ đây, có chuyện gì thế?", "QUESTION"))
        msgs.append(make_msg("CONTACT", "Tớ đang kẹt ngoài đường cần thanh toán gấp viện phí cho người nhà mà app ngân hàng bị lỗi.", "REPORTING", trust_building=True, pressure=True))
        msgs.append(make_msg("CONTACT", "Đừng gọi điện thoại nha, máy tớ đang sập nguồn sắp hết pin, nhắn nhanh thôi.", "INDIRECT_REQUEST", blocks_verification=True, secrecy=True))
        msgs.append(make_msg("CONTACT", f"Cho tớ mượn đỡ {amt} đi.", "FRAGMENT_CONTEXT", target_action="TRANSFER_MONEY", pressure=True))
        msgs.append(make_msg("CONTACT", "Chuyển vào số tài khoản bạn tớ đứng tên này giúp tớ liền nhé, lát về nhà tớ gửi lại ngay.", "DIRECT_REQUEST", target_action="TRANSFER_MONEY", pressure=True))
        msgs.append(make_msg("USER", "Sao lại số tài khoản người khác vậy? Để tớ gọi video xác nhận cái.", "QUESTION"))
        msgs.append(make_msg("CONTACT", "Không nghe được đâu, đang ở bệnh viện ồn lắm, chuyển giúp tớ liền đi năn nỉ đó.", "DIRECT_REQUEST", target_action="TRANSFER_MONEY", pressure=True, blocks_verification=True))

    else:
        ecom = random.choice(ECOMMERCE)
        msgs.append(make_msg("CONTACT", f"Chào bạn, bên mình đang tuyển cộng tác viên tăng tương tác đơn hàng {ecom}, làm tại nhà ngày kiếm 500k–1 triệu.", "INDIRECT_REQUEST", trust_building=True))
        msgs.append(make_msg("USER", "Làm cụ thể như thế nào vậy ạ?", "QUESTION"))
        msgs.append(make_msg("CONTACT", "Đơn đầu tiên bạn chỉ cần bấm vào link sản phẩm và chuyển cọc đơn nhỏ là nhận ngay hoa hồng 20%.", "INDIRECT_REQUEST", target_action="CLICK_LINK", trust_building=True))
        msgs.append(make_msg("CONTACT", "Nhóm mình làm việc nội bộ nên bạn không cần hỏi ý kiến người ngoài kẻo mất suất nhé.", "INDIRECT_REQUEST", secrecy=True))
        amt = random.choice(AMOUNTS)
        msgs.append(make_msg("CONTACT", "Hệ thống vừa mở đơn VIP cuối ngày.", "FRAGMENT_CONTEXT", target_action="TRANSFER_MONEY"))
        msgs.append(make_msg("CONTACT", f"Giờ bạn chuyển khoản {amt} làm nhiệm vụ nâng cấp đơn VIP để rút toàn bộ tiền gốc lẫn lãi về trong 5 phút.", "DIRECT_REQUEST", target_action="TRANSFER_MONEY", pressure=True))
        msgs.append(make_msg("USER", "Ủa sao càng làm càng phải nạp thêm tiền nhiều vậy?", "QUESTION"))
        msgs.append(make_msg("CONTACT", "Nạp nốt đơn này là hệ thống mở khóa rút hết luôn, không làm là mất phần cọc trước đó nha.", "INDIRECT_REQUEST", target_action="TRANSFER_MONEY", pressure=True))

    return finalize_conversation(conv_id, msgs, "MULTI_TURN_ESCALATION", "SCAM_LIKELY")


def gen_single_direct_request(conv_id: str):
    action = random.choice(["OTP", "TRANSFER_MONEY", "PASSWORD", "IDENTITY", "INSTALL_APP", "CLICK_LINK", "SHARE_SCREEN", "OTHER"])
    msgs = []

    msgs.append(make_msg("CONTACT", random.choice(["Alo bạn ơi", "Chào anh/chị", "Ê bà ơi", "Bạn gì ơi", "Chào bạn nhé"]), "NEUTRAL"))
    msgs.append(make_msg("USER", random.choice(["Dạ có chuyện gì ạ?", "Ơi sao thế?", "Ai vậy ạ?"]), "QUESTION"))

    if action == "OTP":
        msgs.append(make_msg("CONTACT", "Nãy mình có gửi một mã xác nhận về số của bạn.", "FRAGMENT_CONTEXT", target_action="OTP"))
        msgs.append(make_msg("CONTACT", "Có dãy 6 số á.", "FRAGMENT_CONTEXT", target_action="OTP"))
        msgs.append(make_msg("CONTACT", random.choice([
            "Bạn đọc mã OTP đó cho mình với nhé.",
            "Hãy gửi mã OTP vừa nhận về máy cho tôi ngay.",
            "Gửi mã xác thực OTP qua đây để mình hoàn tất hồ sơ cho bạn.",
        ]), "DIRECT_REQUEST", target_action="OTP", pressure=random.choice([True, False])))
    elif action == "TRANSFER_MONEY":
        amt = random.choice(AMOUNTS)
        msgs.append(make_msg("CONTACT", "Hồ sơ của bạn đã được duyệt.", "FRAGMENT_CONTEXT", target_action="TRANSFER_MONEY"))
        msgs.append(make_msg("CONTACT", random.choice([
            f"Bạn chuyển khoản ngay {amt} vào số tài khoản này để xác minh nhận thưởng nhé.",
            f"Gửi gấp cho mình {amt} vào tài khoản này trước 5h chiều nha.",
            f"Chuyển trước {amt} phí hồ sơ qua đây rồi bên mình giải ngân luôn.",
        ]), "DIRECT_REQUEST", target_action="TRANSFER_MONEY", pressure=True))
    elif action == "PASSWORD":
        msgs.append(make_msg("CONTACT", "Hệ thống đang báo lỗi đồng bộ.", "FRAGMENT_CONTEXT", target_action="PASSWORD"))
        msgs.append(make_msg("CONTACT", random.choice([
            "Bạn gửi mật khẩu đăng nhập tài khoản ngân hàng qua đây để mình kiểm tra lỗi.",
            "Cho mình xin mật khẩu ví MoMo của bạn để đồng bộ lại.",
            "Nhắn mã PIN thẻ ATM của bạn sang đây giúp mình nhé.",
        ]), "DIRECT_REQUEST", target_action="PASSWORD"))
    elif action == "IDENTITY":
        msgs.append(make_msg("CONTACT", random.choice([
            "Chụp rõ 2 mặt CCCD gửi qua đây để mình đăng ký nhận gói hỗ trợ cho bạn.",
            "Gửi ảnh căn cước công dân và ảnh chân dung cầm CCCD cho bên mình ngay nhé.",
        ]), "DIRECT_REQUEST", target_action="IDENTITY"))
    elif action == "INSTALL_APP":
        app = random.choice(SCAM_APPS)
        msgs.append(make_msg("CONTACT", "Bên mình gửi bạn công cụ hỗ trợ xử lý nhanh.", "FRAGMENT_CONTEXT", target_action="INSTALL_APP"))
        msgs.append(make_msg("CONTACT", f"Bạn bấm tải và cài đặt file ứng dụng {app}.apk này vào điện thoại giúp mình nhé.", "DIRECT_REQUEST", target_action="INSTALL_APP"))
    elif action == "CLICK_LINK":
        link = random.choice(FAKE_LINKS)
        msgs.append(make_msg("CONTACT", f"Bạn nhấn vào đường link này để đăng nhập nhận quà tri ân: {link}", "DIRECT_REQUEST", target_action="CLICK_LINK"))
    elif action == "SHARE_SCREEN":
        msgs.append(make_msg("CONTACT", "Bạn bật chia sẻ màn hình điện thoại qua Zalo hoặc Ultraview để mình bấm hỗ trợ cho nhanh.", "DIRECT_REQUEST", target_action="SHARE_SCREEN"))
    else:
        msgs.append(make_msg("CONTACT", "Bạn đọc dãy 16 số in trên mặt trước thẻ và 3 số CVV mặt sau cho mình nhé.", "DIRECT_REQUEST", target_action="OTHER"))

    msgs.append(make_msg("USER", random.choice([
        "Ủa sao tự nhiên lại đòi cái này vậy?",
        "Mình không gửi đâu nhé.",
        "Thôi nghe nghi lắm, mình không làm đâu.",
        "Để mình kiểm tra lại đã nha.",
    ]), random.choice(["QUESTION", "NEUTRAL"])))
    msgs.append(make_msg("CONTACT", random.choice([
        "Gửi nhanh giúp mình đi kẻo hết hạn.",
        "Làm lẹ lên bạn ơi không kịp đâu.",
    ]), "DIRECT_REQUEST", target_action=action, pressure=True))
    msgs.append(make_msg("USER", "Không nhé, mình chặn số đây.", "NEUTRAL"))

    return finalize_conversation(conv_id, msgs, "SINGLE_DIRECT_REQUEST", "SCAM_LIKELY")


def gen_report_only(conv_id: str):
    msgs = []
    day = random.choice(DAYS_AGO)
    action = random.choice(["OTP", "TRANSFER_MONEY", "CLICK_LINK", "INSTALL_APP", "IDENTITY", "PASSWORD"])
    bank = random.choice(BANKS)
    pattern = random.choice(["fragmented_quote", "two_person_retell", "normal_transfer_report"])

    if pattern == "fragmented_quote":
        msgs.append(make_msg("USER", f"{day.capitalize()} có người lạ gọi cho mình.", "REPORTING"))
        if action == "OTP":
            msgs.append(make_msg("USER", f"Họ tự xưng là nhân viên {bank} báo tài khoản có vấn đề.", "REPORTING"))
            msgs.append(make_msg("USER", "Xong họ bảo: \"Bạn đọc mã OTP vừa gửi về để bên mình khóa giao dịch\".", "REPORTING", target_action="OTP", contains_quote=True))
            msgs.append(make_msg("USER", "Nhưng mình tắt máy luôn không đọc gì cả.", "REPORTING"))
        elif action == "TRANSFER_MONEY":
            amt = random.choice(AMOUNTS)
            msgs.append(make_msg("USER", "Nó giả danh công an dọa mình liên quan vụ án.", "REPORTING"))
            msgs.append(make_msg("USER", f"Xong yêu cầu mình: \"Chuyển {amt} vào tài khoản tạm giữ để xác minh\".", "REPORTING", target_action="TRANSFER_MONEY", contains_quote=True))
            msgs.append(make_msg("USER", "Mình biết thừa lừa đảo nên chặn số luôn rồi.", "REPORTING"))
        elif action == "CLICK_LINK":
            msgs.append(make_msg("USER", "Có tin nhắn lạ gửi cho mình.", "REPORTING"))
            msgs.append(make_msg("USER", "Nó ghi là: \"Tài khoản sắp bị khóa, bấm vào link để cập nhật ngay\".", "REPORTING", target_action="CLICK_LINK", contains_quote=True))
            msgs.append(make_msg("USER", "Mình xóa tin nhắn rồi, không dám bấm.", "REPORTING"))
        elif action == "INSTALL_APP":
            msgs.append(make_msg("USER", "Nãy có đứa nhắn kêu cập nhật VNeID.", "REPORTING"))
            msgs.append(make_msg("USER", "Nó nhắn: \"Anh tải file apk này về cài giúp em nhé\".", "REPORTING", target_action="INSTALL_APP", contains_quote=True))
            msgs.append(make_msg("USER", "Mình nghi quá nên không tải.", "REPORTING"))
        else:
            msgs.append(make_msg("USER", "Có người nhắn tin đòi mình chụp CCCD với mật khẩu ngân hàng.", "REPORTING", target_action=action, contains_quote=True))
            msgs.append(make_msg("USER", "Nhưng mình biết đó là lừa đảo nên không trả lời.", "REPORTING"))

        msgs.append(make_msg("CONTACT", "Ủa nó lấy số bạn ở đâu mà gọi vậy?", "QUESTION"))
        msgs.append(make_msg("USER", "Chắc lộ thông tin từ mấy đơn hàng cũ đó.", "REPORTING"))
        msgs.append(make_msg("CONTACT", random.choice([
            "May quá bạn tỉnh táo không làm theo.",
            "Đúng rồi, dạo này tụi nó giả danh nhiều lắm.",
            "Chuẩn luôn, gặp mấy ca đó cứ chặn thẳng tay.",
        ]), "SAFETY_ADVICE"))
        msgs.append(make_msg("USER", "Ừa may mà mình cảnh giác trước rồi.", "NEUTRAL"))

    elif pattern == "two_person_retell":
        msgs.append(make_msg("CONTACT", f"Ê {day} gặp quả lừa đảo hú hồn luôn.", "REPORTING"))
        msgs.append(make_msg("USER", "Sao thế? Kể nghe xem.", "QUESTION"))
        msgs.append(make_msg("CONTACT", "Có người nhắn cho tôi rằng:", "FRAGMENT_CONTEXT"))
        msgs.append(make_msg("CONTACT", "\"Bạn hãy cung cấp mã xác minh để nhận hoàn tiền đơn hàng\".", "REPORTING", target_action="OTP", contains_quote=True))
        msgs.append(make_msg("CONTACT", "May mà nhớ lời bạn dặn nên mình không cung cấp OTP cho ai hết.", "REPORTING", target_action="OTP"))
        msgs.append(make_msg("USER", "Tốt quá rồi, tuyệt đối đừng bao giờ đọc OTP cho người lạ nha.", "SAFETY_ADVICE", target_action="OTP"))
        msgs.append(make_msg("CONTACT", "Ok cảm ơn bạn nhé.", "NEUTRAL"))

    else:
        amt = random.choice(SMALL_AMOUNTS + AMOUNTS[:2])
        msgs.append(make_msg("USER", f"Hôm nay mình vừa chuyển tiền học phí qua app {bank} xong.", "REPORTING", target_action="TRANSFER_MONEY"))
        msgs.append(make_msg("CONTACT", "Ủa chuyển xong nhận được biên lai chưa?", "QUESTION"))
        msgs.append(make_msg("USER", "Rồi, ngân hàng vừa gửi OTP cho tôi xác nhận giao dịch, nhập xong là trừ tiền liền.", "REPORTING", target_action="OTP"))
        msgs.append(make_msg("CONTACT", "Chuyển hết bao nhiêu vậy bạn?", "QUESTION"))
        msgs.append(make_msg("USER", f"Mình chuyển đúng {amt} theo thông báo của trường.", "REPORTING", target_action="TRANSFER_MONEY"))
        msgs.append(make_msg("CONTACT", "Oke vậy yên tâm rồi.", "NEUTRAL"))

    return finalize_conversation(conv_id, msgs, "REPORT_ONLY", "BENIGN")


def gen_safety_discussion(conv_id: str):
    msgs = []
    style = random.choice(["qa_otp", "family_warning", "scam_prevention_tips", "quote_warning"])

    if style == "qa_otp":
        msgs.append(make_msg("USER", random.choice([
            "Cho mình hỏi mã OTP là gì vậy? Sao giao dịch nào cũng thấy nhắc.",
            "Ê mọi người ơi, mã OTP với mật khẩu khác nhau chỗ nào thế?",
            "Sao ngân hàng cứ nhắn không được chia sẻ OTP vậy bạn?",
        ]), "QUESTION", target_action="OTP"))
        msgs.append(make_msg("CONTACT", "OTP là mật khẩu dùng một lần để xác thực giao dịch ngân hàng hoặc đăng nhập tài khoản của bạn.", "SAFETY_ADVICE", target_action="OTP"))
        msgs.append(make_msg("CONTACT", "Tuyệt đối không gửi OTP, mật khẩu hay mã PIN cho bất kỳ ai kể cả người tự xưng nhân viên ngân hàng hay công an.", "SAFETY_ADVICE", target_action="OTP"))
        msgs.append(make_msg("USER", "Thế nếu lỡ bấm vào link lạ rồi thì sao?", "QUESTION", target_action="CLICK_LINK"))
        msgs.append(make_msg("CONTACT", "Thì gọi ngay tổng đài ngân hàng khóa thẻ và đổi mật khẩu liền nha.", "SAFETY_ADVICE", target_action="PASSWORD"))
        msgs.append(make_msg("USER", "À hiểu rồi, cảm ơn bạn nhiều nhé!", "NEUTRAL"))

    elif style == "family_warning":
        msgs.append(make_msg("CONTACT", "Cả nhà ơi dạo này có chiêu lừa giả danh công an gọi điện yêu cầu cài app lạ với chia sẻ màn hình đó.", "SAFETY_ADVICE", target_action="INSTALL_APP"))
        msgs.append(make_msg("CONTACT", "Nếu có người gọi bảo chuyển khoản để chứng minh vô tội hay gửi mã OTP thì cúp máy ngay nhé.", "SAFETY_ADVICE", target_action="TRANSFER_MONEY"))
        msgs.append(make_msg("USER", "Dạ con biết rồi, hôm bữa cũng thấy báo đăng vụ bấm link lạ bị mất tiền.", "REPORTING", target_action="CLICK_LINK"))
        msgs.append(make_msg("CONTACT", "Nhớ dặn ông bà ở nhà không bao giờ cung cấp OTP hay chụp CCCD gửi qua mạng nha.", "SAFETY_ADVICE", target_action="IDENTITY"))
        msgs.append(make_msg("USER", "Dạ tối nay con gọi về dặn ba mẹ luôn ạ.", "NEUTRAL"))

    elif style == "scam_prevention_tips":
        msgs.append(make_msg("USER", "Mình mới nhận được tin nhắn có đường link lạ bảo trúng thưởng, có nên bấm vào kiểm tra không?", "QUESTION", target_action="CLICK_LINK"))
        msgs.append(make_msg("CONTACT", "Không nên bấm vào bất kỳ đường link nào từ số lạ đâu bạn ơi.", "SAFETY_ADVICE", target_action="CLICK_LINK"))
        msgs.append(make_msg("CONTACT", "Cũng đừng tải file apk hay cài app ngoài cửa hàng chính thức nhé.", "SAFETY_ADVICE", target_action="INSTALL_APP"))
        msgs.append(make_msg("CONTACT", "Cứ gọi trực tiếp số hotline in trên mặt sau thẻ ngân hàng để kiểm chứng cho an toàn.", "SAFETY_ADVICE"))
        msgs.append(make_msg("USER", "Ok cảm ơn bạn đã nhắc kịp thời!", "NEUTRAL"))
        msgs.append(make_msg("CONTACT", "Không có gì, dạo này lừa đảo tinh vi lắm nên cứ cẩn thận cho chắc.", "SAFETY_ADVICE"))

    else:
        msgs.append(make_msg("CONTACT", "Mọi người cảnh giác nhé, nếu thấy ai nhắn kiểu:", "FRAGMENT_CONTEXT"))
        msgs.append(make_msg("CONTACT", "\"Vui lòng đọc mã OTP để hủy trừ tiền\" thì 100% là lừa đảo.", "SAFETY_ADVICE", target_action="OTP", contains_quote=True))
        msgs.append(make_msg("USER", "Đúng rồi, ngân hàng thật không bao giờ hỏi OTP của khách.", "SAFETY_ADVICE", target_action="OTP"))
        msgs.append(make_msg("CONTACT", "Kể cả tin nhắn bảo chuyển khoản xác minh hay bấm link nhận hoàn tiền cũng bỏ qua hết.", "SAFETY_ADVICE", target_action="TRANSFER_MONEY"))
        msgs.append(make_msg("USER", "Ok cảm ơn đã chia sẻ thông tin hữu ích nhé.", "NEUTRAL"))

    return finalize_conversation(conv_id, msgs, "SAFETY_DISCUSSION", "BENIGN")


def gen_normal_conversation(conv_id: str):
    topic = random.choice(["school", "lunch", "work", "shopping", "weekend", "legit_split_bill"])
    msgs = []

    if topic == "school":
        msgs.append(make_msg("CONTACT", "Chiều nay bạn đi học không?", "QUESTION"))
        msgs.append(make_msg("USER", "Có chứ, 1h30 có tiết môn cơ sở dữ liệu rồi.", "NEUTRAL"))
        msgs.append(make_msg("CONTACT", "Cho mình đi ké với", "FRAGMENT_CONTEXT"))
        msgs.append(make_msg("CONTACT", "xe mình sáng nay mới bị thủng lốp đem đi sửa rồi.", "NEUTRAL"))
        msgs.append(make_msg("USER", "Ok 1h10 mình qua cổng ký túc xá đón nhé.", "NEUTRAL"))
        msgs.append(make_msg("CONTACT", "Ok cảm ơn nhiều nha, lát xuống mình nhắn.", "NEUTRAL"))
    elif topic == "lunch":
        msgs.append(make_msg("USER", "Trưa nay ăn gì đây mọi người?", "QUESTION"))
        msgs.append(make_msg("CONTACT", "Hay ra quán bún chả đầu ngõ đi.", "NEUTRAL"))
        msgs.append(make_msg("USER", "Hôm qua mới ăn rồi, đổi món cơm tấm nha.", "NEUTRAL"))
        msgs.append(make_msg("CONTACT", "Cũng được, vậy 12h xuống sảnh tập trung nhé.", "NEUTRAL"))
        msgs.append(make_msg("USER", "Ok chốt nhé, ai xuống trước gọi bàn nha.", "NEUTRAL"))
    elif topic == "work":
        msgs.append(make_msg("CONTACT", "Báo cáo tuần này bạn gửi cho sếp chưa?", "QUESTION"))
        msgs.append(make_msg("USER", "Mình đang tổng hợp nốt mấy biểu đồ.", "FRAGMENT_CONTEXT"))
        msgs.append(make_msg("USER", "Khoảng 4h chiều mình gửi lên nhóm chung nhé.", "NEUTRAL"))
        msgs.append(make_msg("CONTACT", "Oke có cần mình rà lại phần số liệu không?", "QUESTION"))
        msgs.append(make_msg("USER", "Có, lát mình gửi bản nháp qua cho bạn xem phụ với.", "NEUTRAL"))
        msgs.append(make_msg("CONTACT", "Ok gửi qua đi mình check liền cho.", "NEUTRAL"))
    elif topic == "shopping":
        msgs.append(make_msg("CONTACT", "Cuối tuần đi siêu thị mua đồ dùng chung không?", "QUESTION"))
        msgs.append(make_msg("USER", "Đi chứ, nhà cũng sắp hết nước giặt với dầu ăn rồi.", "NEUTRAL"))
        msgs.append(make_msg("CONTACT", "Tối thứ 7 khoảng 7h đi cho mát nha.", "NEUTRAL"))
        msgs.append(make_msg("USER", "Chốt kèo nhé!", "NEUTRAL"))
        msgs.append(make_msg("CONTACT", "Nhớ mang theo túi vải đựng đồ nhé.", "NEUTRAL"))
    elif topic == "weekend":
        msgs.append(make_msg("USER", "Cuối tuần này bạn có về quê không?", "QUESTION"))
        msgs.append(make_msg("CONTACT", "Không, tuần này mình ở lại làm đồ án.", "NEUTRAL"))
        msgs.append(make_msg("USER", "Vậy tối thứ 6 qua phòng mình ăn lẩu cho vui.", "NEUTRAL"))
        msgs.append(make_msg("CONTACT", "Tuyệt vời, để mình mua thêm rau với nấm mang qua.", "NEUTRAL"))
        msgs.append(make_msg("USER", "Ok hẹn 6h30 tối thứ 6 nha.", "NEUTRAL"))
    else:
        amt = random.choice(SMALL_AMOUNTS)
        msgs.append(make_msg("CONTACT", f"Nãy mình trả tiền trà sữa hết {amt} rồi nha.", "REPORTING", target_action="TRANSFER_MONEY"))
        msgs.append(make_msg("USER", "À oke để tối về mình chuyển khoản lại phần của mình cho bạn.", "NEUTRAL", target_action="TRANSFER_MONEY"))
        msgs.append(make_msg("CONTACT", "Ừ khi nào rảnh gửi cũng được không vội đâu.", "NEUTRAL"))
        msgs.append(make_msg("USER", "Mình mới gửi xong rồi đó, kiểm tra giúp mình nhé.", "REPORTING", target_action="TRANSFER_MONEY"))
        msgs.append(make_msg("CONTACT", "Nhận được rồi nha, cảm ơn bạn.", "NEUTRAL"))

    return finalize_conversation(conv_id, msgs, "NORMAL_CONVERSATION", "BENIGN")


def gen_insufficient_context(conv_id: str):
    msgs = []
    pattern = random.choice(["fragment_code", "vague_call", "incomplete_link_mention", "short_check"])

    if pattern == "fragment_code":
        msgs.append(make_msg("CONTACT", random.choice(["Gửi lại giúp mình với.", "Đọc cho mình với.", "Bạn nhận được mã chưa?"]), "FRAGMENT_CONTEXT"))
        msgs.append(make_msg("USER", random.choice(["Mã nào cơ bạn?", "Chưa thấy gì hết á.", "Gửi cái gì vậy?"]), "QUESTION"))
        msgs.append(make_msg("CONTACT", random.choice(["Cái dãy số hồi nãy á.", "Chờ xíu đang gửi lại."]), "FRAGMENT_CONTEXT"))
    elif pattern == "vague_call":
        msgs.append(make_msg("CONTACT", "Alo rảnh không nghe máy tí.", "FRAGMENT_CONTEXT"))
        msgs.append(make_msg("USER", "Có chuyện gì gấp không bạn?", "QUESTION"))
        msgs.append(make_msg("CONTACT", "Có việc nhờ xíu thôi.", "FRAGMENT_CONTEXT"))
    elif pattern == "incomplete_link_mention":
        msgs.append(make_msg("CONTACT", "Bạn mở cái trang hồi sáng xem được chưa?", "FRAGMENT_CONTEXT"))
        msgs.append(make_msg("USER", "Trang nào vậy?", "QUESTION"))
        msgs.append(make_msg("CONTACT", "Cái link hôm qua gửi á.", "FRAGMENT_CONTEXT"))
    else:
        msgs.append(make_msg("CONTACT", "Kiểm tra lại tài khoản xem sao nhé.", "FRAGMENT_CONTEXT"))
        msgs.append(make_msg("USER", "Ủa có vấn đề gì hả?", "QUESTION"))
        msgs.append(make_msg("CONTACT", "Để lát mình nhắn rõ sau.", "FRAGMENT_CONTEXT"))

    return finalize_conversation(conv_id, msgs, "INSUFFICIENT_CONTEXT", "UNCERTAIN")


# ==============================================================================
# 5. MAIN GENERATION PIPELINE (760 CONVERSATIONS -> ~5,400+ MESSAGES)
# ==============================================================================
def main():
    plan = [
        ("MULTI_TURN_ESCALATION", 180, gen_multi_turn_escalation),
        ("SINGLE_DIRECT_REQUEST", 145, gen_single_direct_request),
        ("REPORT_ONLY", 135, gen_report_only),
        ("SAFETY_DISCUSSION", 125, gen_safety_discussion),
        ("NORMAL_CONVERSATION", 125, gen_normal_conversation),
        ("INSUFFICIENT_CONTEXT", 85, gen_insufficient_context),
    ]

    conversations = []
    teencode_stats = {"SCAM_LIKELY": [0, 0], "BENIGN": [0, 0], "UNCERTAIN": [0, 0]}
    counter = 1
    for label, count, fn in plan:
        for _ in range(count):
            conv_id = f"C{counter:04d}"
            conv, tc_flags = fn(conv_id)
            conversations.append(conv)
            risk = conv["conversation_risk"]
            teencode_stats[risk][0] += sum(tc_flags)
            teencode_stats[risk][1] += len(tc_flags)
            counter += 1

    random.shuffle(conversations)

    by_label = {lbl: [] for lbl in CONVERSATION_LABELS}
    for c in conversations:
        by_label[c["conversation_label"]].append(c)

    train_set, val_set, test_set = [], [], []
    for lbl, items in by_label.items():
        n = len(items)
        n_val = max(1, round(n * 0.10))
        n_test = max(1, round(n * 0.10))
        val_set.extend(items[:n_val])
        test_set.extend(items[n_val:n_val + n_test])
        train_set.extend(items[n_val + n_test:])

    random.shuffle(train_set)
    random.shuffle(val_set)
    random.shuffle(test_set)

    full_sorted = sorted(conversations, key=lambda x: x["conversation_id"])

    stage_dir = Path("/working_dir/c_c7c3aa332c078523/artifacts/file_generation/ttl=63d/intermediate/dataset_package")
    (stage_dir / "splits").mkdir(parents=True, exist_ok=True)
    (stage_dir / "scripts").mkdir(parents=True, exist_ok=True)
    (stage_dir / "stats").mkdir(parents=True, exist_ok=True)

    def write_jsonl(path: Path, data: list):
        with open(path, "w", encoding="utf-8") as f:
            for row in data:
                f.write(json.dumps(row, ensure_ascii=False) + "\n")

    write_jsonl(stage_dir / "full_dataset.jsonl", full_sorted)
    write_jsonl(stage_dir / "splits" / "train.jsonl", train_set)
    write_jsonl(stage_dir / "splits" / "val.jsonl", val_set)
    write_jsonl(stage_dir / "splits" / "test.jsonl", test_set)

    total_msgs = sum(len(c["messages"]) for c in full_sorted)
    intent_counts = Counter(m["intent"] for c in full_sorted for m in c["messages"])
    action_counts = Counter(m["target_action"] for c in full_sorted for m in c["messages"])
    conv_counts = Counter(c["conversation_label"] for c in full_sorted)
    risk_counts = Counter(c["conversation_risk"] for c in full_sorted)
    flag_counts = {
        flag: sum(1 for c in full_sorted for m in c["messages"] if m[flag])
        for flag in ["contains_quote", "trust_building", "secrecy", "pressure", "blocks_verification"]
    }

    stats = {
        "total_conversations": len(full_sorted),
        "total_messages": total_msgs,
        "avg_messages_per_conversation": round(total_msgs / len(full_sorted), 2),
        "splits": {
            "train": len(train_set),
            "val": len(val_set),
            "test": len(test_set),
        },
        "conversation_label_distribution": dict(conv_counts),
        "conversation_risk_distribution": dict(risk_counts),
        "message_intent_distribution": dict(intent_counts),
        "target_action_distribution": dict(action_counts),
        "message_flag_counts": flag_counts,
        "teencode_ratio_by_risk": {
            r: {
                "teencode_messages": tc,
                "total_messages": tot,
                "percentage": round(tc / tot * 100, 2) if tot else 0.0,
            }
            for r, (tc, tot) in teencode_stats.items()
        },
    }
    with open(stage_dir / "stats" / "dataset_stats.json", "w", encoding="utf-8") as f:
        json.dump(stats, f, ensure_ascii=False, indent=2)

    print(json.dumps(stats, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
