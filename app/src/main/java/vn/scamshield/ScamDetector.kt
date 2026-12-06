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

    private val rules = listOf(
        Triple("cong an|vien kiem sat|toa an|co quan dieu tra|bo cong an|lenh bat|trieu tap", 40, "Giả danh cơ quan chức năng"),
        Triple("tai khoan.*(khoa|dong bang|tam ngung|bi han che)|xac thuc.*tai khoan", 30, "Dọa khóa/đóng băng tài khoản"),
        Triple("ma xac thuc|ma xac minh|mat khau|so the|cvv", 30, "Hỏi thông tin nhạy cảm"),
        Triple("(gui|doc|cung cap|nhap).{0,24}(ma )?otp|otp.{0,24}(gui|doc|cung cap|nhap)", 45, "Yêu cầu gửi / cung cấp mã OTP"),
        Triple("\\botp\\b", 15, "Có nhắc đến mã OTP"),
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
        Triple("tai khoan an toan|phong toa|xac minh danh tinh|rua tien|duong day|vu an|dieu tra|ma so thue|can cuoc|cccd", 35, "Dọa liên quan vụ án / yêu cầu xác minh danh tính"),
        Triple("sim.*(bi khoa|het han)|thue bao.*(khoa|ngung)", 30, "Dọa khóa SIM"),
        Triple("anydesk|ultraviewer|teamviewer|chia se man hinh|cai ung dung|tai ung dung|cai dat app", 35, "Yêu cầu cài app / chia sẻ màn hình"),
        Triple("buu dien|buu cuc|giao hang|don hang|hoan tien|hoan phi|shipper", 20, "Giả giao hàng / hoàn tiền"),
        Triple("ngan hang|nhan vien|can bo|hop tac|giu bi mat|khong noi voi ai", 15, "Nhắc ngân hàng / yêu cầu giữ bí mật"),
        Triple("https?://|www\\.", 10, "Chứa đường link"),
    )

    private val compiledRules: List<Triple<Regex, Int, String>> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        rules.map { Triple(Regex(it.first), it.second, it.third) }
    }

    fun analyze(text: String): Result {
        if (text.isBlank()) return Result(0, emptyList())
        val intent = SentenceIntentAnalyzer.analyze(text)
        val normalized = norm(text)

        if (intent.isNonActionableContext) {
            val suspiciousLinks = compiledRules.filter {
                it.third == "Link rút gọn / tên miền đáng ngờ" && it.first.containsMatchIn(normalized)
            }
            val linkScore = suspiciousLinks.sumOf { it.second }
            val contextReason = when (intent.intent) {
                SentenceIntent.REPORTED_SCAM -> "Ngữ cảnh: đang kể lại/trích dẫn sự việc, không phải yêu cầu hiện tại"
                SentenceIntent.SAFETY_ADVICE -> "Ngữ cảnh: lời cảnh báo hoặc hướng dẫn phòng tránh"
                SentenceIntent.NEGATED_REQUEST -> "Ngữ cảnh: đang phủ định hành động nguy hiểm"
                SentenceIntent.QUESTION -> "Ngữ cảnh: câu hỏi/tìm hiểu, chưa thể hiện yêu cầu thực hiện hành động"
                else -> "Ngữ cảnh không phải yêu cầu hành động"
            }
            return Result(linkScore.coerceAtMost(100), (suspiciousLinks.map { it.third } + contextReason).distinct())
        }

        var score = 0
        val why = mutableListOf<String>()
        for ((re, points, label) in compiledRules) {
            if (re.containsMatchIn(normalized)) {
                score += points
                why += label
            }
        }

        val probability = TextModel.predict(text)
        if (probability != null && probability >= 0.5f) {
            score += ((probability - 0.5f) * 60f).toInt()
            why += "Mô hình học máy (TFLite): ${(probability * 100).toInt()}% giống mẫu lừa đảo"
        }

        if (intent.intent == SentenceIntent.DIRECT_REQUEST && intent.actionTargets.isNotEmpty()) {
            why += "Ngữ cảnh câu: có yêu cầu trực tiếp liên quan đến ${intent.actionTargets.joinToString(", ")}"
        } else if (intent.intent == SentenceIntent.INDIRECT_REQUEST && intent.actionTargets.isNotEmpty()) {
            why += "Ngữ cảnh câu: có dấu hiệu dẫn dắt thực hiện hành động liên quan đến ${intent.actionTargets.joinToString(", ")}"
        }
        return Result(score.coerceAtMost(100), why.distinct())
    }

    fun analyzeConversation(text: String): Result {
        val turns = text.lineSequence().mapIndexedNotNull { index, line ->
            val trimmed = line.trim()
            if (trimmed.isBlank()) return@mapIndexedNotNull null
            val match = Regex("""^\s*(?:\[[^]]+\]\s*)?([^:：]{1,60})[:：]\s*(.*)$""")
                .find(trimmed)
            if (match != null) {
                ConversationTurn(match.groupValues[1].trim(), match.groupValues[2].trim(), index.toLong())
            } else {
                ConversationTurn("Người gửi", trimmed, index.toLong())
            }
        }.toList()
        return analyzeConversation(turns)
    }

    fun analyzeConversation(turns: List<ConversationTurn>): Result {
        val incoming = turns.filterNot {
            it.sender.trim().equals("Bạn", ignoreCase = true) ||
                it.sender.trim().equals("You", ignoreCase = true) ||
                it.sender.trim().equals("Me", ignoreCase = true)
        }
        if (incoming.isEmpty()) return Result(0, emptyList())

        val strongest = incoming.map { analyze(it.text) }.maxByOrNull { it.score }
            ?: Result(0, emptyList())
        val trajectory = ConversationTrajectoryAnalyzer.analyze(incoming)
        val combinedScore = (strongest.score + trajectory.extraRiskScore).coerceAtMost(100)
        return Result(combinedScore, (strongest.reasons + trajectory.reasons).distinct())
    }
}
