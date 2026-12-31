package vn.scamshield
import java.text.Normalizer
import kotlin.math.roundToInt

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

    // Retrospective reports are not the same as a scammer's active request.
    // These patterns are intentionally explicit: merely mentioning "OTP" or "lừa đảo"
    // must not switch a conversation into story mode.
    private val retrospectiveStoryPatterns = listOf(
        Regex("""\b(?:toi|minh|em|anh)\s+(?:da\s+|tung\s+)?bi\s+lua(?:\s+dao)?\b"""),
        Regex("""\btoi\b.{0,40}\b(?:ke lai|muon ke lai|muon chia se|chia se)\b.{0,100}\b(?:truong hop|cau chuyen|lua dao|bi lua)\b"""),
        Regex("""\b(?:ke\s+lai|cau\s+chuyen|truong\s+hop|tinh\s+huong)\b.{0,100}\b(?:toi|minh|em|anh|nguoi than)\b.{0,40}\b(?:bi\s+lua|lua\s+dao|mat tien|bi yeu cau)\b"""),
        Regex("""\b(?:hom qua|hoi truoc|truoc day|luc do|khi do|lan truoc|hoi do)\b.{0,120}\b(?:nguoi do|ho|ke lua dao|doi tuong|yeu cau toi|bao toi|nhan tin toi|goi toi|cung cap otp)\b"""),
        Regex("""\b(?:nguoi do|ho|ke lua dao|doi tuong|nguoi goi)\b.{0,50}\b(?:da\s+)?(?:bao|noi|yeu cau|huong dan|nhan tin|goi)\b.{0,60}\btoi\b"""),
        Regex("""\btoi\s+(?:da\s+)?(?:chuyen|gui|cung cap|nhap)\s+(?:tien|ma|otp|thong tin)\b"""),
        // Colloquial retelling: "họ kêu t/tui truy cập link rồi chuyển mã OTP".
        // A third-party instruction reported by the speaker is not an instruction to the reader.
        Regex("""\b(?:ho|nguoi do|nguoi ay|nguoi ta|ben kia|ben do|no|doi tuong)\b.{0,80}\b(?:keu|bao|noi|yeu cau|huong dan|dan|nhan|nhan tin|goi)\b.{0,80}\b(?:toi|minh|em|anh|chi|tui|t|m)\b.{0,220}\b(?:truy cap|vao link|bam link|duong dan|otp|xac thuc|chuyen|nhap|gui)\b""")
    )

    // Ignore commands contained in a clearly reported past statement such as
    // "người đó nhắn: em hãy gửi mã OTP"; a separate later request is still checked.
    private val reportedSpeech = Regex(
        """\b(?:ho|nguoi do|nguoi ay|nguoi ta|ben kia|ben do|no|ke lua dao|doi tuong|nguoi goi|so dien thoai do)\b.{0,100}\b(?:keu|bao|noi|yeu cau|huong dan|dan|nhan|nhan tin|goi)\b.{0,180}\b(?:toi|minh|em|anh|chi|tui|t|m)\b.{0,220}(?=[.!?;,\n]|$)"""
    )
    private val reportedPastCause = Regex(
        """(?:\b(?:toi|minh|em|anh)\b.{0,60}\b(?:bi lua|lua dao)\b.{0,40}\b(?:khi|vi|do|sau khi)\b.{0,120}|\btoi\s+da\s+(?:chuyen|gui|cung cap|nhap)\b.{0,100})(?=[.!?;,\n]|$)"""
    )

    // A current, reader-directed request takes precedence over the retrospective-story
    // filter, so a story followed by "hãy gửi mã cho tôi" remains alertable.
    private val directActionRequest = Regex(
        """(?:\b(?:ban|em|anh|chi|quy khach)\s+(?:(?:oi|hay|vui long|can|nho|giup)\s+)?(?:gui|doc|cung cap|nhap|chuyen|tai|cai dat|bam|quet)\b|""" +
            """\b(?:hay|vui long|de nghi|can)\s+(?:ban\s+)?(?:gui|doc|cung cap|nhap|chuyen|tai|cai dat|bam|quet)\b|""" +
            """\b(?:gui|doc|cung cap|nhap|chuyen)\b.{0,35}\b(?:toi|anh|em|minh|cho toi|cho anh|cho em|cho minh)\b|""" +
            """\b(?:toi|minh|nguoi gui)\s+(?:can|muon|nho|yeu cau)\s+(?:ban|em|anh|chi)\b.{0,50}\b(?:gui|doc|cung cap|nhap|chuyen|tai|cai dat|bam)\b)"""
    )

    // Split clauses so a safety reminder does not suppress a separate, active request.
    private val clauseSeparators = Regex("""(?<=[.!?;,\n])""")
    private val negatedSensitiveAdvice = Regex(
        """\b(?:dung|khong|khong duoc|khong nen|tuyet doi khong|khong bao gio)\b.{0,80}\b(?:gui|doc|cung cap|nhap|chuyen|chia se)\b.{0,50}\b(?:ma\s*)?(?:otp|o\s*t\s*p|o\s+te\s+pe|xac thuc|xac minh|mat khau|so the|cvv)\b"""
    )
    private val externalLinkPattern = Regex("""https?://|www\.""")
    private val rewardBenefitPattern = Regex(
        """\b(?:nhan thuong|tien thuong|nhan qua|qua tang|voucher|uu dai|hoan tien|hoan phi|nhan them|duoc chuyen|nhan duoc tien|tang them|data mien phi)\b|\b\d+\s*k\b"""
    )
    private val rewardActionPattern = Regex(
        """\b(?:khao sat|dien thong tin|dang ky|vao link|truy cap|bam link|lam thu|lam khao sat|xac nhan thong tin)\b"""
    )

    private fun credentialAnalysisText(normalized: String): String {
        // Remove only clearly attributed past instructions and first-person past actions.
        // Later clauses addressed to the current recipient remain available for analysis.
        val withoutReportedSpeech = reportedSpeech.replace(normalized, " ")
        return reportedPastCause.replace(withoutReportedSpeech, " ")
    }

    private fun hasUnnegatedMatch(text: String, pattern: Regex): Boolean =
        text.split(clauseSeparators).any { clause ->
            pattern.containsMatchIn(clause) && !negatedSensitiveAdvice.containsMatchIn(clause)
        }

    private fun hasRewardLinkInvitation(normalized: String): Boolean =
        externalLinkPattern.containsMatchIn(normalized) &&
            rewardBenefitPattern.containsMatchIn(normalized) &&
            rewardActionPattern.containsMatchIn(normalized)

    private fun hasCurrentSensitiveRequest(normalized: String): Boolean {
        val currentText = credentialAnalysisText(normalized)
        val explicitRequest = directActionRequest.containsMatchIn(currentText)
        val activeCredentialAction = Regex(
            """\b(?:gui|doc|cung cap|nhap|chuyen|chia se)\b.{0,50}\b(?:ma\s*)?(?:otp|o\s*t\s*p|o\s+te\s+pe|xac thuc|xac minh|mat khau|so the|cvv)\b"""
        ).let { hasUnnegatedMatch(currentText, it) }
        return explicitRequest || activeCredentialAction
    }

    private val retrospectiveLeadSpan = Regex(
        """\b(?:hom qua|hoi truoc|truoc day|luc do|khi do|lan truoc|hoi do)\b.{0,240}?(?=\b(?:nhung|bay gio|hom nay|hien tai|luc nay)\b|$)"""
    )
    private val historyClauseSeparators = Regex(
        """(?<=[.!?;,\n])|(?=\b(?:nhung|bay gio|hien tai|luc nay)\b)"""
    )
    // A reported instruction can continue after a comma without repeating who said it:
    // "Bên kia kêu mình truy cập link, sau đó gửi mã xác thực".
    private val reportedInstructionContinuation = Regex(
        """^\s*(?:va\s+)?(?:sau do|roi|tiep theo|xong roi)\s+(?:(?:thi|la)\s+)?(?:vao link|truy cap|bam|gui|doc|cung cap|nhap|chuyen|dang nhap|xac minh)\b"""
    )
    // Do not absorb a new, reader-directed action such as "sau đó em gửi mã cho anh".
    private val explicitSubjectAtReportedContinuation = Regex(
        """^\s*(?:va\s+)?(?:sau do|roi|tiep theo|xong roi)\s+(?:toi|minh|tao|tui|em|anh|chi|ban|quy khach)\b"""
    )

    private fun hasRetrospectiveNarrative(normalized: String): Boolean =
        retrospectiveStoryPatterns.any { it.containsMatchIn(normalized) }

    /**
     * Keep historical/quoted evidence out of the rule and context layers, but preserve
     * a separate current request in the same message. ML still receives the untouched text.
     * Follow-up clauses that continue an attributed instruction remain part of that quote.
     */
    private fun removeRetrospectiveContent(normalized: String): String {
        var followsReportedInstruction = false
        return normalized.split(historyClauseSeparators).joinToString(" ") { rawClause ->
            val isReportedContinuation = followsReportedInstruction &&
                reportedInstructionContinuation.containsMatchIn(rawClause) &&
                !explicitSubjectAtReportedContinuation.containsMatchIn(rawClause)

            if (isReportedContinuation) {
                // The omitted subject is inherited from the preceding reported speech.
                followsReportedInstruction = true
                ""
            } else {
                var clause = retrospectiveLeadSpan.replace(rawClause, " ")
                val containsReportedInstruction = reportedSpeech.containsMatchIn(clause)
                clause = reportedSpeech.replace(clause, " ")
                clause = reportedPastCause.replace(clause, " ")
                retrospectiveStoryPatterns.forEach { pattern ->
                    clause = pattern.replace(clause, " ")
                }
                followsReportedInstruction = containsReportedInstruction
                clause
            }
        }.replace(Regex("\\s+"), " ").trim()
    }

    /**
     * Conversation-level heuristics for gradual coercion/manipulation.
     * Individual messages may be ordinary; only combinations raise the extra score.
     */
    fun analyzeConversation(text: String): Result =
        analyzeConversationInternal(text) { fullText -> TextModel.predictDetailed(fullText) }

    /**
     * Test seam for verifying the complete Hybrid path without an Android Context/asset.
     * The supplied predictor must receive the original, unmodified message.
     */
    internal fun analyzeConversationWithPredictor(
        text: String,
        predictor: (String) -> TextModel.Prediction?
    ): Result = analyzeConversationInternal(text, predictor)

    private fun analyzeConversationInternal(
        text: String,
        predictor: (String) -> TextModel.Prediction?
    ): Result {
        val normalized = norm(text)
        val hasPastStory = hasRetrospectiveNarrative(normalized)
        // Only historical content is filtered for Rules/Context. The full original
        // message is always passed to ML so it can still contribute to the final score.
        val contextText = if (hasPastStory) removeRetrospectiveContent(normalized) else normalized
        val normalizedFlat = contextText.replace(Regex("\\s+"), " ").trim()
        val hasCurrentCredentialRequest = hasCurrentSensitiveRequest(contextText)
        val hasCurrentRewardInvitation = hasRewardLinkInvitation(contextText)
        val hasCurrentLink = externalLinkPattern.containsMatchIn(contextText)
        val mlWeight = when {
            !hasPastStory -> 1f
            hasCurrentCredentialRequest -> 1f
            hasCurrentRewardInvitation || hasCurrentLink -> 0.6f
            else -> 0.25f
        }

        // Rule Engine and ML are fused first; conversation context adjusts that same score.
        // This path returns one shared verdict and never short-circuits model inference.
        val ruleEvidence = analyzeRules(contextText)
        val base = applyLocalLogisticModel(ruleEvidence, text, mlWeight, predictor)
        val trust = Regex("ban la nguoi duy nhat|chi co ban|tin tuong ban|chi tin minh|ban co the tin minh")
            .containsMatchIn(contextText)
        val secrecy = Regex("giu bi mat|dung noi voi ai|khong noi voi ai|khong ke voi ai|dung cho ai biet")
            .containsMatchIn(contextText)
        val urgency = Regex("quyet dinh trong hom nay|trong hom nay|chi con hom nay|mat co hoi|ngay lap tuc|khong con thoi gian")
            .containsMatchIn(contextText)
        val suppressCheck = Regex("dung tu kiem tra|khong can kiem tra|dung hoi ai|cu lam theo|lam theo huong dan|dung can nhac")
            .containsMatchIn(contextText)
        val action = Regex("chuyen tien|gui ma|cung cap otp|nhap ma|dat coc|dong phi")
            .containsMatchIn(contextText)

        val cueCount = listOf(trust, secrecy, urgency, suppressCheck).count { it }
        val manipulationScore = when {
            cueCount == 4 && secrecy && suppressCheck -> 60
            cueCount >= 3 && secrecy && (urgency || suppressCheck) -> 45
            cueCount >= 2 && secrecy && (urgency || suppressCheck || action) -> 30
            else -> 0
        }
        var contextualScore = base.score
        val reasons = base.reasons.toMutableList()
        if (manipulationScore > 0) {
            contextualScore = maxOf(contextualScore, (base.score + manipulationScore).coerceAtMost(100))
            reasons += "Chuỗi hội thoại có dấu hiệu tạo tin tưởng, giữ bí mật, gây áp lực hoặc ngăn kiểm chứng"
        }

        // Booking/deposit funnel: evaluate the combination, not the isolated word "đặt cọc".
        // A legitimate booking or a deposit alone is not enough to trigger this rule.
        val travelBooking = Regex(
            """\b(?:tour|du lich|combo|ve may bay|ve xe|khach san|resort|dat phong|dat cho|giu ma dat cho|lich trinh|3n2d|nghi duong)\b"""
        ).containsMatchIn(normalizedFlat)
        val scarcityPressure = Regex(
            """(?:chi\s+)?con.{0,60}(?:suat|cho|ve|phong)|\b(?:\d+|mot|hai|ba|bon|nam|sau|bay|tam|chin|muoi)\s+(?:suat|ve|phong|cho)\b.{0,40}(?:cuoi|cuoi cung)|suat.{0,35}cuoi|chot nhanh|giu (?:suat|cho|ve)|trong ngay hom nay"""
        ).containsMatchIn(normalizedFlat)
        val advancePayment = Regex(
            """dat coc|coc truoc|chuyen khoan.{0,80}(?:coc|giu suat|dat cho|50\s*%)|50\s*%.{0,35}(?:coc|chuyen khoan)|thanh toan truoc|phi giu cho"""
        ).containsMatchIn(normalizedFlat)
        val bankAccount = Regex(
            """\bstk\s*:?\s*\d{6,}|so tai khoan|mb\s*bank|vietcombank|techcombank|bidv|vietinbank|agribank"""
        ).containsMatchIn(normalizedFlat)
        val hasLink = Regex("""https?://|www\.""").containsMatchIn(normalizedFlat)
        val paymentConfirmation = Regex(
            """xac nhan.{0,90}(?:thanh toan|chuyen khoan|thong tin)|(?:thanh toan|chuyen khoan).{0,90}xac nhan"""
        ).containsMatchIn(normalizedFlat)

        val bookingFunnelScore = when {
            travelBooking && scarcityPressure && advancePayment && bankAccount && hasLink && paymentConfirmation -> 82
            travelBooking && scarcityPressure && advancePayment && (bankAccount || hasLink) -> 72
            scarcityPressure && advancePayment && bankAccount && hasLink -> 68
            travelBooking && scarcityPressure && advancePayment -> 55
            else -> 0
        }
        if (bookingFunnelScore > 0) {
            contextualScore = maxOf(contextualScore, bookingFunnelScore)
            reasons += "Mời chào dịch vụ du lịch kèm khan hiếm chỗ và yêu cầu đặt cọc/chuyển khoản trước"
            if (bankAccount) reasons += "Đưa số tài khoản ngân hàng trong chuỗi yêu cầu đặt cọc"
            if (hasLink && paymentConfirmation) reasons += "Gửi liên kết để xác nhận thông tin/thanh toán sau khi yêu cầu chuyển tiền"
        }

        // Debt-recovery/transfer funnel: assess the complete conversation, not a single
        // generic mention of money. Require a debt/loan context, repeated transfer actions,
        // multiple stated amounts, and an explicit third-party recipient. A bank account alone
        // is insufficient because legitimate debts are often repaid in several instalments.
        val debtContext = Regex(
            """\b(?:no\s+(?:tien|em|anh|chi|ban|minh|\d+)|hen\s+no|doi\s+no|tra\s+no|khoan\s+no|cho\s+muon|muon\s+tien|vay\s+tien)\b"""
        ).containsMatchIn(normalizedFlat)
        val transferActionCount = Regex(
            """\b(?:chuyen(?:\s+tiep)?|gui\s+tien|chuyen\s+khoan|chuyen\s+tien)\b"""
        ).findAll(normalizedFlat).count()
        val moneyAmountCount = Regex(
            """\b\d+(?:[.,]\d+)?\s*(?:trieu|tr|nghin|ngan|dong|k)\b"""
        ).findAll(normalizedFlat).count()
        val hasNumberedBankDestination = Regex(
            """\bstk\b.{0,45}\b\d{6,}\b|\b\d{6,}\b.{0,35}\b(?:mb\s*bank|vietcombank|techcombank|bidv|agribank)\b"""
        ).containsMatchIn(normalizedFlat)
        val hasThirdPartyRecipient = Regex(
            """\bchuyen\s+ho\b|\b(?:chuyen|gui\s+tien|chuyen\s+khoan)\b.{0,45}\b(?:cho|vao|qua)\s+(?:han|no|ho|nguoi\s+do|ben\s+kia)\b|\btai\s+khoan\b.{0,35}\b(?:cua\s+(?:no|ho|nguoi\s+khac)|ben\s+thu\s+ba)\b"""
        ).containsMatchIn(normalizedFlat)
        val debtTransferFunnelScore = if (
            debtContext &&
            transferActionCount >= 2 &&
            moneyAmountCount >= 2 &&
            hasThirdPartyRecipient
        ) 55 else 0

        if (debtTransferFunnelScore > 0) {
            contextualScore = maxOf(contextualScore, debtTransferFunnelScore)
            reasons += "Chuỗi đòi nợ kèm nhiều lần chuyển tiền cho người thứ ba/tài khoản trung gian cần xác minh"
            if (hasNumberedBankDestination) {
                reasons += "Có số tài khoản ngân hàng trong chuỗi yêu cầu chuyển tiền"
            }
        }

        return Result(contextualScore.coerceAtMost(100), reasons.distinct())
    }

    private val rules = listOf(
        Triple("""(?s)(?:cong an|vien kiem sat|toa an|co quan dieu tra|bo cong an).{0,160}(?:yeu cau|de nghi|buoc|vui long|phai|hay).{0,100}(?:truy cap|dang nhap|cung cap|chuyen tien|nop tien|dong phi|xac minh danh tinh|cai dat|tai ung dung)""", 40, "Giả danh cơ quan chức năng kèm yêu cầu hành động đáng ngờ"),
        // Fake bank alerts that combine an unusual-transaction claim, verification language, and an external link.
        // Require all signals together so ordinary bank names/OTP safety reminders do not trigger this rule.
        Triple("""(?s)\b(?:mb\s*bank|mbbank|vietcombank|vcb|techcombank|tcb|bidv|vietinbank|agribank|sacombank|acb|vpbank|tpbank|hdbank|ocb|shb|msb|seabank|eximbank|ngan hang)\b.{0,220}\b(?:giao dich bat thuong|giao dich la|hoat dong bat thuong|phat sinh giao dich la)\b.{0,160}\b(?:xac minh|xac thuc|kiem tra)\b.{0,120}(?:https?://|www\.)""", 55, "Giả mạo cảnh báo ngân hàng kèm liên kết xác minh"),
        Triple("tai khoan.*(khoa|dong bang|tam ngung|bi han che)|xac thuc.*tai khoan", 30, "Dọa khóa/đóng băng tài khoản"),
        Triple("ma xac thuc|ma xac minh|mat khau|so the|cvv", 30, "Hỏi thông tin nhạy cảm"),
        // Vosk may spell "OTP" as "o te pe" or "o t p".
         Triple("(gui|doc|cung cap|nhap).{0,30}(ma )?(otp|o\\s*t\\s*p|o\\s+te\\s+pe)|(otp|o\\s*t\\s*p|o\\s+te\\s+pe).{0,30}(gui|doc|cung cap|nhap)", 45, "Yêu cầu gửi / cung cấp mã OTP"),
        // Yêu cầu đọc lại/chuyển tiếp một dãy số có thể là OTP dù người gửi không gọi tên OTP.
        // Chỉ tạo cảnh báo vàng để người dùng xác minh, không kết luận đây là lừa đảo.
        Triple("(gui|gui dum|gui gium|gui giup|gui ho|doc|doc giup|doc gium|doc dum|doc ho|doc lai|noi lai|chuyen|chuyen dum|chuyen gium|chuyen giup|gui lai|chuyen lai).{0,80}(day so|chuoi so|ma so|so vua gui|so moi gui|so moi gui qua|so vua gui qua|ma vua gui|so moi nhan)|(day so|chuoi so|ma so|so vua gui|so moi gui|so moi gui qua|so vua gui qua|ma vua gui|so moi nhan).{0,80}(doc|doc lai|noi lai|gui|gui dum|gui gium|gui giup|gui ho|gui qua|chuyen|chuyen dum|chuyen gium|chuyen giup|gui lai|chuyen lai)|(?:doc|doc lai|noi lai).{0,25}\\d{4,8}", 30, "Yêu cầu đọc lại / chuyển tiếp dãy số có thể là mã xác thực"),
        Triple("(?:phat nguoi|vi pham giao thong).{0,160}(?:truy cap|tra cuu|nop phat|thanh toan|xac minh).{0,160}(?:https?://|www\\.)", 55, "Thông báo phạt nguội kèm liên kết tra cứu / thanh toán cần xác minh"),
        Triple("trung thuong|trung giai", 35, "Thông báo trúng thưởng cần xác minh"),
        Triple("viec nhe luong cao|lam nhiem vu|cong tac vien|hoa hong|chot don|tang don|tha tim|like video", 40, "Lừa tuyển việc làm online / nhiệm vụ"),
        Triple("ung tien coc|tien coc|phi nhan viec|dat coc nhan viec|dong phi truoc|viec lam.{0,30}(coc|phi)", 40, "Yêu cầu đặt cọc / đóng phí trước khi nhận việc"),
        Triple("dau tu|loi nhuan|sinh loi|tien ao|usdt|crypto|cam ket lai|forex", 30, "Lừa đầu tư sinh lời"),
        Triple("giai ngan|duyet vay|vay nhanh|lai suat 0|phi ho so", 25, "Lừa vay tiền / thu phí trước"),
        Triple("""(?s)(?:vneid|dich vu cong|bhxh|tien dien|cuoc vien thong|cuc thue|bien ban phat).{0,100}(?:otp|ma xac thuc|mat khau|cccd|can cuoc|xac minh danh tinh).{0,100}(?:https?://|www.)""", 35, "Yêu cầu xác minh thông tin nhạy cảm qua liên kết giả danh dịch vụ công"),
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

    // Compile once at first use; notification analysis may run frequently in the background.
    private val compiledRules: List<Triple<Regex, Int, String>> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        rules.map { Triple(Regex(it.first), it.second, it.third) }
    }

    /** Quy tắc + logistic regression thuần Kotlin; không cần TFLite/AI cloud. */
    /** Pure Rule Engine diagnostics; ML is fused only in analyze()/analyzeConversation(). */
    fun analyzeRulesOnly(text: String): Result {
        val normalized = norm(text)
        val ruleText = if (hasRetrospectiveNarrative(normalized)) {
            removeRetrospectiveContent(normalized)
        } else {
            normalized
        }
        return analyzeRules(ruleText)
    }

    /**
     * Strong evidence is protected from personal down-ranking. Generic/soft rules are not:
     * the user's reviewed feedback and the base model may reduce those scores.
     *
     * Keep this list intentionally narrow. A single mention of investment, money transfer,
     * urgency, a URL, a bank name, or a delivery service is not sufficient protection.
     */
    private val protectedEvidenceLabels = setOf(
        "Giả danh cơ quan chức năng kèm yêu cầu hành động đáng ngờ",
        "Giả mạo cảnh báo ngân hàng kèm liên kết xác minh",
        "Yêu cầu gửi / cung cấp mã OTP",
        "Thông báo phạt nguội kèm liên kết tra cứu / thanh toán cần xác minh",
        "Yêu cầu xác minh thông tin nhạy cảm qua liên kết giả danh dịch vụ công"
    )

    private fun hasProtectedRuleEvidence(base: Result): Boolean {
        val reasons = base.reasons.toSet()
        if (reasons.any { it in protectedEvidenceLabels }) return true

        // Protect only combinations, never either generic rule by itself.
        val jobRequiresAdvancePayment =
            "Lừa tuyển việc làm online / nhiệm vụ" in reasons &&
            "Yêu cầu đặt cọc / đóng phí trước khi nhận việc" in reasons

        val accountThreatRequestsSecretsThroughLink =
            "Dọa khóa/đóng băng tài khoản" in reasons &&
            "Hỏi thông tin nhạy cảm" in reasons &&
            "Chứa đường link" in reasons

        return jobRequiresAdvancePayment || accountThreatRequestsSecretsThroughLink
    }

    private fun applyLocalLogisticModel(
        base: Result,
        text: String,
        contextWeight: Float,
        predictor: (String) -> TextModel.Prediction?
    ): Result {
        // Always ask ML to score the untouched source text, never the context-filtered text.
        val prediction = predictor(text) ?: return base
        val probability = prediction.baseProbability
            .takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: return base
        val personalizedProbability = prediction.personalizedProbability
            .takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: probability

        val protectedEvidence = hasProtectedRuleEvidence(base)
        val safeContextWeight = contextWeight.coerceIn(0f, 1f)

        // ML contributes above or below 50%. A negative contribution may reduce a soft
        // Rule Engine warning; only explicit high-confidence evidence blocks that reduction.
        val rawMlContribution = if (probability >= 0.5f) {
            ((probability - 0.5f) * 60f).roundToInt().coerceIn(0, 30)
        } else {
            ((probability - 0.5f) * 16f).roundToInt().coerceIn(-8, 0)
        }
        val weightedMlContribution = (rawMlContribution * safeContextWeight).roundToInt()
        val mlContribution = if (protectedEvidence && weightedMlContribution < 0) {
            0
        } else {
            weightedMlContribution
        }

        // Personal deltas are also weighted for retrospective/quoted content so a quoted
        // scam story cannot dominate the score. The feedback effect is no longer blocked
        // merely because the unadjusted Rule Engine score reached 30.
        val rawPersonalDelta = (
            (personalizedProbability - probability) * 60f
        ).roundToInt().coerceIn(-8, 8)
        val weightedPersonalDelta = (rawPersonalDelta * safeContextWeight).roundToInt()
        val personalDelta = if (protectedEvidence && weightedPersonalDelta < 0) {
            0
        } else {
            weightedPersonalDelta
        }

        var score = (base.score + mlContribution).coerceIn(0, 100)
        val reasons = base.reasons.toMutableList()
        val probabilityPercent = (probability * 100f).roundToInt()
        val mlEffect = when {
            mlContribution > 0 -> "+$mlContribution điểm"
            protectedEvidence && weightedMlContribution < 0 ->
                "0 điểm (bằng chứng mạnh được bảo vệ)"
            else -> "$mlContribution điểm"
        }
        reasons += "Mô hình logistic Kotlin: $probabilityPercent% giống mẫu lừa đảo (đóng góp $mlEffect)"

        if (personalDelta != 0) {
            score = (score + personalDelta).coerceIn(0, 100)
            val note = if (personalDelta > 0) {
                "Phản hồi cá nhân tăng điểm +$personalDelta"
            } else {
                "Phản hồi cá nhân giảm điểm $personalDelta"
            }
            reasons += note
        } else if (protectedEvidence && weightedPersonalDelta < 0) {
            reasons += "Không áp dụng giảm điểm cá nhân vì có bằng chứng lừa đảo mạnh"
        }

        return Result(score, reasons.distinct())
    }
    private fun analyzeRules(text: String): Result {
        val t = norm(text)
        val credentialText = credentialAnalysisText(t)
        val credentialLabels = setOf(
            "Hỏi thông tin nhạy cảm",
            "Yêu cầu gửi / cung cấp mã OTP",
            "Yêu cầu đọc lại / chuyển tiếp dãy số có thể là mã xác thực"
        )
        var score = 0
        val why = mutableListOf<String>()
        for ((re, pts, label) in compiledRules) {
            val matched = if (label in credentialLabels) {
                hasUnnegatedMatch(credentialText, re)
            } else {
                re.containsMatchIn(t)
            }
            if (matched) {
                score += pts
                why += label
            }
        }

        // Reward + survey/action + external link is a verification warning, not proof of fraud.
        if (hasRewardLinkInvitation(t)) {
            score += 30
            why += "Mời nhận thưởng/ưu đãi qua khảo sát kèm liên kết cần xác minh"
        }
        return Result(score.coerceAtMost(100), why.distinct())
    }

    fun analyze(text: String): Result =
        applyLocalLogisticModel(analyzeRules(text), text, 1f) { fullText ->
            TextModel.predictDetailed(fullText)
        }
}
