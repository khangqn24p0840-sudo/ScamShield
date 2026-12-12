package vn.scamshield

import java.text.Normalizer

/**
 * Rule-only detector for live call transcripts.
 *
 * This class is intentionally called only by ListenService.feed(). It is not used
 * by SMS, notification, or Accessibility message monitoring.
 */
data class CallRiskResult(val score: Int, val reasons: List<String>) {
    /** 0 = no strong call-risk cue, 1 = caution, 2 = urgent warning. */
    val live: Int
        get() = when {
            score >= 40 -> 2
            score >= 15 -> 1
            else -> 0
        }
}

object CallRiskRules {
    private val marks = Regex("""\p{Mn}+""")

    private fun normalize(value: String): String =
        Normalizer.normalize(value.lowercase(), Normalizer.Form.NFD)
            .replace(marks, "")
            .replace('đ', 'd')
            .replace(Regex("""[^a-z0-9]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()

    private val codeTokens = Regex(
        """\b(?:otp|smart otp|ma xac thuc|ma xac minh|ma xac nhan|ma sms|ma giao dich)\b"""
    )
    private val credentialTokens = Regex(
        """\b(?:mat khau|password|passcode|ma pin|pin|cvv|cvc|so the|ma bao mat)\b"""
    )
    private val numberCodeTokens = Regex(
        """\b(?:day so|chuoi so|ma so|so vua gui|so moi gui|ma vua gui|ma vua nhan)\b"""
    )
    private val requestActions = Regex(
        """\b(?:doc(?: lai)?|gui(?: lai)?|cung cap|noi|nhap|xac nhan|xac minh|chuyen(?: tiep)?|dua|xin|lay|biet)\b"""
    )
    private val moneyActions = Regex(
        """\b(?:chuyen(?: khoan)?|gui|nap|nop|dong|thanh toan|dat coc|ung tien|xac nhan chuyen)\b"""
    )
    private val remoteActions = Regex(
        """\b(?:cai(?: dat)?|tai(?: ve)?|mo ung dung|chia se|bat chia se|cap quyen|cho phep truy cap|ket noi tu xa|dieu khien)\b"""
    )
    private val negationBeforeAction = Regex(
        """\b(?:khong|dung|chua)\b(?:\s+\w+){0,2}\s*$"""
    )

    /**
     * Checks for a positive request verb close to a sensitive object.
     * A nearby "không/đừng/chưa" before the verb suppresses that match, so a
     * sentence such as "đừng đọc mã OTP" does not itself trigger a warning.
     */
    private fun hasPositiveActionNear(
        text: String,
        target: Regex,
        actions: Regex,
        radius: Int = 72
    ): Boolean {
        for (targetMatch in target.findAll(text)) {
            val start = (targetMatch.range.first - radius).coerceAtLeast(0)
            val end = (targetMatch.range.last + radius + 1).coerceAtMost(text.length)
            val context = text.substring(start, end)
            for (actionMatch in actions.findAll(context)) {
                val beforeAction = context.substring(0, actionMatch.range.first)
                if (!negationBeforeAction.containsMatchIn(beforeAction)) return true
            }
        }
        return false
    }

    private fun hasCodeQuestion(text: String): Boolean {
        val question = Regex(
            """\b(?:la gi|bao nhieu|may so|so nao|cua ban la gi|cua em la gi)\b"""
        )
        return hasPositiveActionNear(text, codeTokens, question, 55)
    }

    /**
     * The legacy general detector is broader and can match protective phrases such as
     * "đừng đọc mã OTP". Suppress only those legacy-only matches when the dedicated
     * call rules found no unsafe request in the same transcript.
     */
    fun shouldSuppressLegacyWarning(rawText: String, callResult: CallRiskResult): Boolean {
        if (callResult.live > 0) return false
        val text = normalize(rawText)
        val protectiveInstruction = Regex(
            """\\b(?:khong|dung|tuyet doi khong|khong duoc)\\b.{0,40}\\b(?:doc(?: lai)?|gui|cung cap|nhap|chuyen(?: tien| khoan)?|dong phi|cai(?: dat)?|tai(?: ve)?|chia se|cap quyen)\\b.{0,60}\\b(?:otp|ma xac thuc|ma xac minh|ma xac nhan|mat khau|password|pin|cvv|tien|phi|anydesk|teamviewer|ultraviewer|rustdesk|supremo|man hinh)\\b"""
        )
        return protectiveInstruction.containsMatchIn(text)
    }

    fun analyze(rawText: String): CallRiskResult {
        val text = normalize(rawText)
        if (text.isBlank()) return CallRiskResult(0, emptyList())

        val reasons = linkedSetOf<String>()
        var score = 0

        val asksForOtp = hasPositiveActionNear(text, codeTokens, requestActions) ||
            hasCodeQuestion(text)
        if (asksForOtp) {
            score = maxOf(score, 85)
            reasons += "Người gọi yêu cầu đọc, gửi hoặc cung cấp mã OTP/mã xác thực"
        }

        val asksForCredentials = hasPositiveActionNear(text, credentialTokens, requestActions)
        if (asksForCredentials) {
            score = maxOf(score, 75)
            reasons += "Người gọi yêu cầu mật khẩu, mã PIN hoặc thông tin thẻ"
        }

        val asksForMoney = hasPositiveActionNear(
            text,
            Regex("""\b(?:tien|khoan|phi|dat coc|tai khoan an toan|so tai khoan)\b"""),
            moneyActions,
            60
        )
        if (asksForMoney) {
            score = maxOf(score, 65)
            reasons += "Người gọi thúc giục chuyển tiền, nộp phí hoặc đặt cọc"
        }

        val remoteToolMentioned = Regex(
            """\b(?:anydesk|teamviewer|ultraviewer|rustdesk|supremo|ung dung dieu khien tu xa|man hinh)\b"""
        ).containsMatchIn(text)
        if (remoteToolMentioned && hasPositiveActionNear(
                text,
                Regex("""\b(?:anydesk|teamviewer|ultraviewer|rustdesk|supremo|man hinh|truy cap tu xa)\b"""),
                remoteActions,
                85
            )
        ) {
            score = maxOf(score, 85)
            reasons += "Người gọi yêu cầu cài ứng dụng hoặc chia sẻ quyền điều khiển màn hình"
        }

        val asksToReadNumber = hasPositiveActionNear(
            text,
            numberCodeTokens,
            Regex("""\b(?:doc(?: lai)?|noi lai|gui lai|chuyen tiep|bao lai)\b"""),
            60
        )
        if (asksToReadNumber && !asksForOtp) {
            score = maxOf(score, 35)
            reasons += "Người gọi yêu cầu đọc lại hoặc chuyển tiếp một dãy số có thể là mã xác thực"
        }

        val impersonation = Regex(
            """\b(?:cong an|bo cong an|vien kiem sat|toa an|co quan dieu tra|nhan vien ngan hang|ngan hang|co quan thue)\b"""
        ).containsMatchIn(text)
        val coercion = Regex(
            """\b(?:tai khoan an toan|phong toa|dong bang tai khoan|vu an|lenh bat|xu ly hinh su|xac minh danh tinh|giu bi mat|khong noi voi ai|khong duoc tat may|ngay lap tuc|trong hom nay)\b"""
        ).containsMatchIn(text)
        if (impersonation && coercion) {
            score = maxOf(score, 55)
            reasons += "Có dấu hiệu giả danh cơ quan/ngân hàng kết hợp đe dọa hoặc gây áp lực"
        }

        // Confidentiality and urgency are supporting signals, not standalone proof.
        val secrecyOrUrgency = Regex(
            """\b(?:giu bi mat|khong noi voi ai|dung ke voi ai|ngay lap tuc|khong con thoi gian|trong hom nay)\b"""
        ).containsMatchIn(text)
        if (secrecyOrUrgency && (asksForOtp || asksForCredentials || asksForMoney)) {
            score = maxOf(score, 90)
            reasons += "Kết hợp yêu cầu nhạy cảm với việc giữ bí mật hoặc thúc ép làm ngay"
        }

        return CallRiskResult(score.coerceAtMost(100), reasons.toList())
    }
}