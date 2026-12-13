package vn.scamshield
import java.text.Normalizer

data class Result(val score: Int, val reasons: List<String>) {
    /** 0 = an toàn, 1 = đáng ngờ, 2 = nguy hiểm */
    val level get() = when { score >= 60 -> 2; score >= 30 -> 1; else -> 0 }
    /** Ngưỡng báo sớm cho cuộc gọi trực tiếp: vàng từ 15, đỏ từ 40 */
    val live get() = when { score >= 40 -> 2; score >= 15 -> 1; else -> 0 }
}

object ScamDetector {
    private val combiningMarks = Regex("\\p{Mn}+")

    fun norm(s: String) = Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD)
        .replace(combiningMarks, "").replace('đ', 'd')

    // Narrative detection intentionally understands common Vietnamese chat shorthand.
    // A casual opener ("ê mi") alone is never enough; require a past-experience cue
    // and scam-related context, or a reported instruction plus a clear refusal/outcome.
    private val retrospectiveStoryPatterns = listOf(
        Regex("""\b(?:t|tao|toi|minh|em|anh|chi|tui|mik|mk)\b.{0,55}\b(?:xem|suyt|tung|moi|vua|hoi truoc|hom truoc|lan truoc)\b.{0,80}\b(?:bi lua|lua dao|lua tien|mat tien|chuyen tien|bi yeu cau)\b"""),
        Regex("""\b(?:hoi truoc|hom truoc|hom bua|truoc day|luc truoc|lan truoc|hoi do)\b.{0,100}\b(?:t|tao|toi|minh|em|anh|chi|tui|mik|mk)\b.{0,100}\b(?:xem|bi lua|lua dao|mat tien|suyt)\b"""),
        Regex("""\b(?:t|tao|toi|minh|em|anh|chi|tui|mik|mk)\b.{0,35}\b(?:moi|vua|hoi truoc|hom truoc)\b.{0,55}\bbi\b.{0,35}\b(?:cai vu|vu|chuyen|lua dao|lua)\b"""),
        Regex("""\b(?:t|tao|toi|minh|em|anh|chi|tui|mik|mk)\b.{0,45}\b(?:ke lai|ke nghe|noi that|chia se|bao la)\b.{0,100}\b(?:lua dao|bi lua|lua tien|mat tien|nhan ma|otp)\b"""),
        Regex("""\b(?:may|hen|hien|hien la|may la)\b.{0,30}\b(?:t|tao|toi|minh|em|anh|chi|tui|mik|mk)\b.{0,35}\b(?:khong|ko|k|chua)\b.{0,35}\b(?:gui|doc|chuyen|nhap)\b"""),
        Regex("""\b(?:nghe|biet|canh bao|luu y)\b.{0,70}\b(?:ho|nguoi do|ben kia|ke lua dao)\b.{0,80}\b(?:keu|bao|noi|yeu cau|gui)\b"""),
        Regex("""\b(?:toi|minh|em|anh|tui|mik|mk|t)\b.{0,50}\b(?:da|tung|xem|suyt|may la)\b.{0,65}\b(?:bi lua|lua dao|mat tien|khong gui|khong chuyen)\b""")
    )

    // Reported instructions, including colloquial "họ kêu gửi...", are not
    // instructions from the current sender to the reader.
    private val reportedSpeech = Regex(
        """\b(?:ho|nguoi do|ben kia|ke lua dao|doi tuong|nguoi goi|so dien thoai do|nhan vien do)\b.{0,80}\b(?:bao|noi|keu|yeu cau|huong dan|nhan|nhan tin|goi|gui)\b.{0,160}?(?=[.!?;,\n]|$)"""
    )

    // A current reader-directed demand outside a quoted/reported phrase wins; keep separate current requests alertable.
    private val directActionRequest = Regex(
        """(?:\b(?:ban|em|anh|chi|quy khach|m|mi)\s+(?:(?:oi|hay|vui long|can|nho|giup|phai)\s+)?(?:gui|doc|cung cap|nhap|chuyen|tai|cai dat|bam|quet)\b|""" +
            """\b(?:hay|vui long|de nghi|can|nho)\s+(?:ban|em|anh|chi|m|mi)?\s*(?:gui|doc|cung cap|nhap|chuyen|tai|cai dat|bam|quet)\b|""" +
            """\b(?:gui|doc|cung cap|nhap|chuyen)\b.{0,40}\b(?:toi|anh|em|minh|cho toi|cho anh|cho em|cho minh)\b|""" +
            """\b(?:toi|minh|nguoi gui)\s+(?:can|muon|nho|yeu cau)\s+(?:ban|em|anh|chi)\b.{0,50}\b(?:gui|doc|cung cap|nhap|chuyen|tai|cai dat|bam)\b)"""
    )
    // Vietnamese chat shorthand often places the recipient after the verb: "đọc dùm t", "gửi t", "nhờ anh đọc".
    // This only prevents retrospective-story suppression; it does not add risk points by itself.
    private val colloquialReaderDirectedRequest = Regex(
        """\b(?:gui|doc|cung cap|nhap|chuyen|bam|quet)\s+(?:(?:dum|gium|giup|ho|lai)\s+)?(?:t|tao|toi|minh|mik|mk|m|mi|anh|em|chi|ban)\b|\b(?:yeu cau|nho|xin|bao|keu|noi)\s+(?:ban|em|anh|chi|t|tao|toi|minh|mik|mk|m|mi)\s+(?:gui|doc|cung cap|nhap|chuyen|bam|quet)\b"""
    )

    private val negatedAdvice = Regex(
        """\b(?:khong|ko|k|dung|tuyet doi khong|khong duoc|khong bao gio)\b.{0,45}\b(?:gui|doc|cung cap|nhap|chuyen|bam|truy cap|tai|cai dat|chia se)\b"""
    )
    private val scamContextTerms = Regex(
        """\b(?:lua dao|bi lua|lua tien|otp|ma xac thuc|ma xac minh|chuyen tien|chuyen khoan|dat coc|phi nhan viec|viec lam|duong link|link|day so|ma so)\b"""
    )

    private fun hasRetrospectiveStory(normalized: String): Boolean {
        val personalPast = retrospectiveStoryPatterns.any { it.containsMatchIn(normalized) }
        val reportedScamAction = reportedSpeech.containsMatchIn(normalized) &&
            scamContextTerms.containsMatchIn(normalized) &&
            Regex("""\b(?:may|hen|khong gui|ko gui|chua gui|khong chuyen|bo qua|tu choi|suyt|xem)\b""")
                .containsMatchIn(normalized)
        return (personalPast || reportedScamAction) && scamContextTerms.containsMatchIn(normalized)
    }

    private fun hasOfficialSafetyAdvice(normalized: String): Boolean {
        val authority = Regex("""\b(?:bo cong an|cong an|co quan chuc nang|bo thong tin|ngan hang nha nuoc|canh sat|co quan bao ve nguoi tieu dung)\b""")
        val advisory = Regex("""\b(?:khuyen cao|canh bao|luu y|de nghi nguoi dan|thong bao|khuyen nghi|canh giac|khong nen|tuyet doi khong)\b""")
        val protectiveAction = negatedAdvice.containsMatchIn(normalized) ||
            Regex("""\b(?:khong cung cap|khong chia se|khong doc|khong chuyen|khong bam|khong truy cap|khong cai dat|khong lam theo)\b""")
                .containsMatchIn(normalized)
        return protectiveAction && (
            (authority.containsMatchIn(normalized) && advisory.containsMatchIn(normalized)) ||
                advisory.containsMatchIn(normalized)
            )
    }

    private fun hasCurrentActionRequest(normalized: String): Boolean {
        val withoutReportedSpeech = reportedSpeech.replace(normalized, " ")
        val withoutNegativeAdvice = negatedAdvice.replace(withoutReportedSpeech, " ")
        return directActionRequest.containsMatchIn(withoutNegativeAdvice) ||
            colloquialReaderDirectedRequest.containsMatchIn(withoutNegativeAdvice)
    }

    /**
     * Conversation-level analysis. Past scam stories and protective public-safety
     * advice subtract points from keyword/model matches, but never override a
     * separate current demand directed at the reader.
     */
    fun analyzeConversation(text: String): Result {
        val normalized = norm(text)
        val base = analyze(text)
        val currentDemand = hasCurrentActionRequest(normalized)
        val retrospective = hasRetrospectiveStory(normalized)
        val safetyAdvice = hasOfficialSafetyAdvice(normalized)

        if (!currentDemand && (retrospective || safetyAdvice)) {
            val deduction = if (retrospective) 80 else 75
            val adjusted = (base.score - deduction).coerceAtLeast(0)
            val reason = if (retrospective) {
                "Đã trừ điểm: ngữ cảnh là lời kể lại một vụ việc trong quá khứ, không phải yêu cầu hiện tại."
            } else {
                "Đã trừ điểm: ngữ cảnh là cảnh báo/hướng dẫn phòng tránh, không phải lời dụ thực hiện hành động."
            }
            // Do not leave misleading keyword evidence attached to a low-risk
            // narrative/advisory result. Keep residual evidence only if risk remains.
            val remainingReasons = if (adjusted < 30) {
                emptyList()
            } else {
                base.reasons.filterNot {
                    it.contains("Giả danh cơ quan chức năng") ||
                        it.contains("Yêu cầu gửi / cung cấp mã OTP") ||
                        it.contains("Yêu cầu chuyển tiền") ||
                        it.contains("Yêu cầu đọc lại")
                } + reason
            }
            return Result(adjusted, remainingReasons.distinct())
        }

        val trust = Regex("ban la nguoi duy nhat|chi co ban|tin tuong ban|chi tin minh|ban co the tin minh")
            .containsMatchIn(normalized)
        val secrecy = Regex("giu bi mat|dung noi voi ai|khong noi voi ai|khong ke voi ai|dung cho ai biet")
            .containsMatchIn(normalized)
        val urgency = Regex("quyet dinh trong hom nay|trong hom nay|chi con hom nay|mat co hoi|ngay lap tuc|khong con thoi gian")
            .containsMatchIn(normalized)
        val suppressCheck = Regex("dung tu kiem tra|khong can kiem tra|dung hoi ai|cu lam theo|lam theo huong dan|dung can nhac")
            .containsMatchIn(normalized)
        val action = Regex("chuyen tien|gui ma|cung cap otp|nhap ma|dat coc|dong phi")
            .containsMatchIn(normalized)

        val cueCount = listOf(trust, secrecy, urgency, suppressCheck).count { it }
        val manipulationScore = when {
            cueCount == 4 && secrecy && suppressCheck -> 60
            cueCount >= 3 && secrecy && (urgency || suppressCheck) -> 45
            cueCount >= 2 && secrecy && (urgency || suppressCheck || action) -> 30
            else -> 0
        }
        if (manipulationScore == 0) return base

        val reasons = (base.reasons + "Chuỗi hội thoại có dấu hiệu tạo tin tưởng, giữ bí mật, gây áp lực hoặc ngăn kiểm chứng").distinct()
        return Result((base.score + manipulationScore).coerceAtMost(100), reasons)
    }

    private val rules = listOf(
        Triple("tai khoan.*(khoa|dong bang|tam ngung|bi han che)|xac thuc.*tai khoan", 30, "Dọa khóa/đóng băng tài khoản"),
        Triple("ma xac thuc|ma xac minh|mat khau|so the|cvv", 30, "Hỏi thông tin nhạy cảm"),
        Triple("(gui|doc|cung cap|nhap).{0,24}(ma )?otp|otp.{0,24}(gui|doc|cung cap|nhap)", 45, "Yêu cầu gửi / cung cấp mã OTP"),
        // Yêu cầu đọc lại/chuyển tiếp một dãy số có thể là OTP dù người gửi không gọi tên OTP.
        // Chỉ tạo cảnh báo vàng để người dùng xác minh, không kết luận đây là lừa đảo.
        Triple("(doc|doc giup|doc gium|doc dum|doc ho|doc lai|noi lai|gui lai|chuyen lai).{0,60}(day so|chuoi so|ma so|so vua gui|so moi gui|ma vua gui|so moi nhan)|(day so|chuoi so|ma so|so vua gui|so moi gui|ma vua gui|so moi nhan).{0,60}(doc|doc lai|noi lai|gui lai|chuyen lai)|(?:doc|doc lai|noi lai).{0,25}\\d{4,8}", 30, "Yêu cầu đọc lại / chuyển tiếp dãy số có thể là mã xác thực"),
        Triple("trung thuong|trung giai|nhan qua|qua tang|voucher mien phi", 35, "Lừa trúng thưởng"),
        Triple("viec nhe luong cao|lam nhiem vu|cong tac vien|hoa hong|chot don|tang don|tha tim|like video", 40, "Lừa tuyển việc làm online / nhiệm vụ"),
        Triple("ung tien coc|tien coc|phi nhan viec|dat coc nhan viec|dong phi truoc|viec lam.{0,30}(coc|phi)", 40, "Yêu cầu đặt cọc / đóng phí trước khi nhận việc"),
        Triple("dau tu|loi nhuan|sinh loi|tien ao|usdt|crypto|cam ket lai|forex", 30, "Lừa đầu tư sinh lời"),
        Triple("giai ngan|duyet vay|vay nhanh|lai suat 0|phi ho so", 25, "Lừa vay tiền / thu phí trước"),
        Triple("vneid|dich vu cong|bhxh|tien dien|cuoc vien thong|cuc thue|bien ban phat", 20, "Giả mạo dịch vụ công / tiện ích"),
        Triple("khan cap|ngay lap tuc|trong 24 gio|het han|neu khong se", 15, "Tạo áp lực thời gian"),
        Triple("chuyen khoan|chuyen tien|nap tien|dong phi", 15, "Yêu cầu chuyển tiền"),
        Triple("zalo\\.me|t\\.me/|telegram|lien he zalo|them zalo", 15, "Dẫn sang Zalo/Telegram"),
        Triple("bit\\.ly|tinyurl|cutt\\.ly|rebrand\\.ly|\\.xyz|\\.top|\\.vip|\\.club|\\.icu|\\.cc\\b|http://", 30, "Link rút gọn / tên miền đáng ngờ"),
        Triple("tai khoan an toan|chung minh trong sach|phong toa de dieu tra", 25, "Yêu cầu chuyển tiền/xác minh bất thường"),
        Triple("sim.*(bi khoa|het han)|thue bao.*(khoa|ngung)", 30, "Dọa khóa SIM"),
        Triple("anydesk|ultraviewer|teamviewer|chia se man hinh|cai ung dung|tai ung dung|cai dat app", 35, "Yêu cầu cài app / chia sẻ màn hình"),
        Triple("buu dien|buu cuc|giao hang|don hang|hoan tien|hoan phi|shipper", 20, "Giả giao hàng / hoàn tiền"),
        Triple("ngan hang|nhan vien|can bo|hop tac|giu bi mat|khong noi voi ai", 15, "Nhắc ngân hàng / yêu cầu giữ bí mật"),
        Triple("https?://|www\\.", 10, "Chứa đường link"),
    )

    // Compile once at first use; notification analysis may run frequently in the background.
    private val compiledRules: List<Triple<Regex, Int, String>> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        rules.map { Triple(Regex(it.first), it.second, it.third) }
    }

    fun analyze(text: String): Result {
        val t = norm(text)
        var score = 0
        val why = mutableListOf<String>()
        for ((re, pts, label) in compiledRules) if (re.containsMatchIn(t)) { score += pts; why += label }
        val authorityClaim = Regex("""\b(?:toi la|chung toi la|day la|can bo|nhan vien)\b.{0,45}\b(?:cong an|vien kiem sat|toa an|co quan dieu tra|bo cong an)\b""").containsMatchIn(t)
        val coerciveDemand = Regex("""\b(?:otp|ma xac thuc|mat khau|tai khoan an toan|chuyen tien|chuyen khoan|cung cap thong tin|gui ma)\b""").containsMatchIn(t)
        val secrecyOrThreat = Regex("""\b(?:giu bi mat|khong noi voi ai|lenh bat|trieu tap|se bi bat|phong toa|xu ly hinh su)\b""").containsMatchIn(t)
        if (authorityClaim && coerciveDemand && secrecyOrThreat) { score += 40; why += "Giả danh cơ quan chức năng kèm yêu cầu nhạy cảm/đe dọa" }
        // Mô hình học máy TFLite: chỉ CỘNG điểm khi tin chắc là lừa đảo (tối đa +30), không bao giờ trừ điểm của bộ quy tắc
        val p = TextModel.predict(text)
        if (p != null && p >= 0.5f) {
            score += ((p - 0.5f) * 60f).toInt()
            why += "Mô hình học máy (TFLite): ${(p * 100).toInt()}% giống mẫu lừa đảo"
        }
        return Result(score.coerceAtMost(100), why)
    }
}
