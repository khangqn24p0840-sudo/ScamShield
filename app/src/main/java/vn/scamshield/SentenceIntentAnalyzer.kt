package vn.scamshield

import java.text.Normalizer
import java.util.Locale

/**
 * Lightweight, explainable Vietnamese intent cues used before keyword scoring.
 *
 * This is a conservative rules layer, not a trained NLP model. It deliberately
 * distinguishes discussion/advice from an instruction addressed to the recipient.
 */
enum class SentenceIntent {
    DIRECT_REQUEST,
    INDIRECT_REQUEST,
    REPORTED_SCAM,
    SAFETY_ADVICE,
    NEGATED_REQUEST,
    PRESSURE,
    QUESTION,
    NEUTRAL
}

data class SentenceIntentAssessment(
    val intent: SentenceIntent,
    val actionTargets: Set<String>,
    val evidence: List<String>,
    val hasPressure: Boolean,
    val hasSecrecy: Boolean,
    val suppressesVerification: Boolean,
    val buildsTrustOrAuthority: Boolean
) {
    val isNonActionableContext: Boolean
        get() = intent in setOf(
            SentenceIntent.REPORTED_SCAM,
            SentenceIntent.SAFETY_ADVICE,
            SentenceIntent.NEGATED_REQUEST,
            SentenceIntent.QUESTION
        )

    val isActionRequest: Boolean
        get() = intent == SentenceIntent.DIRECT_REQUEST ||
            intent == SentenceIntent.INDIRECT_REQUEST
}

data class ConversationTurn(
    val sender: String,
    val text: String,
    val timestamp: Long
)

data class ConversationTrajectoryAssessment(
    val extraRiskScore: Int,
    val reasons: List<String>
)

object SentenceIntentAnalyzer {
    private val marks = Regex("\\\\p{Mn}+")
    private fun norm(value: String): String =
        Normalizer.normalize(value.lowercase(Locale.ROOT), Normalizer.Form.NFD)
            .replace(marks, "")
            .replace('đ', 'd')
            .replace(Regex("\\\\s+"), " ")
            .trim()

    private val actionTargetPatterns = linkedMapOf(
        "otp_or_verification_code" to Regex(
            """\b(otp|ma xac minh|ma xac thuc|ma xac nhan|ma bao mat)\b"""
        ),
        "money_or_deposit" to Regex(
            """\b(chuyen tien|chuyen khoan|nap tien|dat coc|tien coc|dong phi|phi ho so|ung tien|tai khoan ngan hang)\b"""
        ),
        "credentials_or_identity" to Regex(
            """\b(mat khau|dang nhap|ten dang nhap|cccd|can cuoc|so the|cvv|xac minh danh tinh|thong tin ca nhan)\b"""
        ),
        "link_or_website" to Regex(
            """(https?://|www\.|\b(link|duong dan|trang web|website)\b)"""
        ),
        "app_or_remote_access" to Regex(
            """\b(anydesk|ultraviewer|teamviewer|chia se man hinh|cai dat ung dung|tai ung dung|cap quyen dieu khien|truy cap tu xa)\b"""
        )
    )

    private val harmfulActionVerb = Regex(
        """\b(gui|doc|cung cap|nhap|chuyen|nap|dat coc|dong phi|bam|nhan vao|truy cap|dang nhap|mo|cai dat|tai|chia se|cap quyen|xac minh|kiem tra)\b"""
    )

    private val directSensitiveActionVerb = Regex(
        """\b(gui|doc|cung cap|nhap|cho|xin|chuyen tien|chuyen khoan|nap tien|dat coc|dong phi|cai dat|tai ung dung|chia se man hinh|cap quyen)\b"""
    )

    private val indirectImperativeFrame = Regex(
        """^\s*(mo|truy cap|dang nhap|bam vao|nhan vao|kiem tra|cai dat|tai ung dung|vao link)\b"""
    )

    private val negativeActionClause = Regex(
        """\b(tuyet doi khong|khong nen|khong duoc|dung|khong)\b[^.!?;\n]{0,90}\b(gui|doc|cung cap|nhap|chuyen|nap|dat coc|dong phi|bam|nhan vao|truy cap|dang nhap|mo|cai dat|tai|chia se|cap quyen)\b[^.!?;\n]{0,70}\b(otp|ma xac minh|ma xac thuc|ma xac nhan|tien|tai khoan|mat khau|cccd|can cuoc|so the|cvv|link|duong dan|ung dung|anydesk|man hinh)\b"""
    )

    private val reportFrame = Regex(
        """\b(hom qua|hom truoc|truoc day|luc do|toi da|toi tung|toi nhan duoc|co nguoi|nguoi la|nguoi ta|tin nhan toi nhan|cuoc goi toi nhan|bai viet|noi dung tin nhan|ke lai|da bi lua|bi lua dao|bi chiem doat)\b"""
    )

    private val adviceFrame = Regex(
        """\b(canh bao|luu y|tuyet doi khong|khong nen|khong bao gio|hay can trong|khuyen ban|de phong|phong tranh|bao cao tin nhan)\b"""
    )

    private val directAddressFrame = Regex(
        """\b(ban|anh|chi|em|quy khach|ong|ba)\b.{0,48}\b(hay|vui long|de nghi|can|phai|gui|doc|cung cap|nhap|chuyen|bam|nhan vao|mo|truy cap|dang nhap|cai dat|tai|chia se|cap quyen|xac minh|cho toi|giup toi)\b"""
    )

    private val imperativeFrame = Regex(
        """^\s*(hay|vui long|de nghi|yeu cau ban|gui cho toi|doc cho toi|cung cap cho toi|nhap cho toi|cho toi xin)\b"""
    )

    private val indirectFrame = Regex(
        """\b(ban|anh|chi|em|quy khach)\b.{0,50}\b(kiem tra|mo|truy cap|dang nhap|bam|nhan vao|vao|tai|cai dat|xac minh|cap nhat|ket noi|chia se man hinh)\b"""
    )

    private val politeQuestionRequest = Regex(
        """\b(co the|giup minh|giup toi|cho minh hoi)\b.{0,55}\b(gui|doc|cung cap|nhap|chuyen|bam|truy cap|dang nhap)\b"""
    )

    private val pressurePattern = Regex(
        """\b(khan cap|ngay lap tuc|lap tuc|trong hom nay|trong 24 gio|chi con hom nay|het han|sap het han|mat co hoi|neu khong se|tai khoan se bi khoa|se bi phong toa|khong con thoi gian|phai lam ngay)\b"""
    )

    private val secrecyPattern = Regex(
        """\b(giu bi mat|dung noi voi ai|khong noi voi ai|khong ke voi ai|dung cho ai biet|khong duoc tiet lo|chi noi voi toi)\b"""
    )

    private val verificationSuppressionPattern = Regex(
        """\b(dung tu kiem tra|khong can kiem tra|dung hoi ai|khong hoi ngan hang|khong lien he tong dai|cu lam theo|lam theo huong dan cua toi|bo qua canh bao|khong can hoi nguoi than)\b"""
    )

    private val trustPattern = Regex(
        """\b(nhan vien ho tro|nhan vien ngan hang|bo phan cham soc khach hang|can bo ho tro|chuyen vien tu van|ban co the tin toi|tin tuong toi|toi se ho tro ban|toi dang ho tro ban|tai khoan cua ban dang duoc ho tro)\b"""
    )

    private fun actionTargets(text: String): Set<String> =
        actionTargetPatterns.filterValues { it.containsMatchIn(text) }.keys

    fun analyze(rawText: String): SentenceIntentAssessment {
        val text = norm(rawText)
        if (text.isBlank()) {
            return SentenceIntentAssessment(
                SentenceIntent.NEUTRAL, emptySet(), emptyList(),
                false, false, false, false
            )
        }

        val targets = actionTargets(text)
        val negativeClauses = negativeActionClause.findAll(text).map { it.value }.toList()
        val activeText = negativeActionClause.replace(text, " ")
        val hasNegatedAction = negativeClauses.isNotEmpty()
        val hasPressure = pressurePattern.containsMatchIn(text)
        val hasSecrecy = secrecyPattern.containsMatchIn(text)
        val suppressesVerification = verificationSuppressionPattern.containsMatchIn(text)
        val buildsTrust = trustPattern.containsMatchIn(text)
        val hasReportFrame = reportFrame.containsMatchIn(text) && targets.isNotEmpty()
        val hasAdviceFrame = adviceFrame.containsMatchIn(text)
        val activeTargets = actionTargets(activeText)

        val activeActionVerb = harmfulActionVerb.containsMatchIn(activeText)
        val addressed = directAddressFrame.containsMatchIn(activeText)
        val imperative = imperativeFrame.containsMatchIn(activeText)
        val politeRequest = politeQuestionRequest.containsMatchIn(activeText)
        val indirect = (indirectFrame.containsMatchIn(activeText) || indirectImperativeFrame.containsMatchIn(activeText)) && activeTargets.isNotEmpty()

        // A reporting frame wins over quoted/retold action verbs unless the current
        // sentence independently addresses the recipient with a live instruction.
        val directRequest = activeTargets.isNotEmpty() &&
            (addressed || imperative || politeRequest) &&
            directSensitiveActionVerb.containsMatchIn(activeText)

        val intent = when {
            directRequest -> SentenceIntent.DIRECT_REQUEST
            indirect -> SentenceIntent.INDIRECT_REQUEST
            hasReportFrame -> SentenceIntent.REPORTED_SCAM
            hasAdviceFrame && (hasNegatedAction || !directRequest) -> SentenceIntent.SAFETY_ADVICE
            hasNegatedAction -> SentenceIntent.NEGATED_REQUEST
            hasPressure -> SentenceIntent.PRESSURE
            text.contains("?") || Regex("""\b(co phai|lieu|co nen|tai sao|lam sao|la gi)\b""").containsMatchIn(text) ->
                SentenceIntent.QUESTION
            else -> SentenceIntent.NEUTRAL
        }

        val evidence = buildList {
            if (targets.isNotEmpty()) add("Nhắc đến: " + targets.joinToString(", "))
            if (hasReportFrame) add("Có dấu hiệu kể lại/trích dẫn sự việc")
            if (hasAdviceFrame || hasNegatedAction) add("Có dấu hiệu cảnh báo hoặc phủ định hành động")
            if (directRequest) add("Có yêu cầu hành động hướng đến người nhận")
            else if (indirect) add("Có dấu hiệu dẫn dắt người nhận thực hiện hành động")
            if (hasPressure) add("Có dấu hiệu gây áp lực thời gian/đe dọa")
            if (hasSecrecy) add("Có yêu cầu giữ bí mật")
            if (suppressesVerification) add("Có dấu hiệu ngăn người nhận kiểm chứng")
            if (buildsTrust) add("Có dấu hiệu tạo lòng tin/nhận vai trò hỗ trợ")
        }

        return SentenceIntentAssessment(
            intent = intent,
            actionTargets = targets,
            evidence = evidence,
            hasPressure = hasPressure,
            hasSecrecy = hasSecrecy,
            suppressesVerification = suppressesVerification,
            buildsTrustOrAuthority = buildsTrust
        )
    }
}

/**
 * Multi-turn escalation detector.
 *
 * Adds supporting evidence only when the same external sender first establishes
 * trust/secrecy/pressure or discourages verification, and later asks for a
 * sensitive action. A single mention or a single normal greeting is not enough.
 */
object ConversationTrajectoryAnalyzer {
    private fun normalizeSender(value: String): String =
        Normalizer.normalize(value.lowercase(Locale.ROOT), Normalizer.Form.NFD)
            .replace(Regex("\\\\p{Mn}+"), "")
            .replace('đ', 'd')
            .replace(Regex("""[^a-z0-9]+"""), " ")
            .trim()

    private fun isUserSender(sender: String): Boolean =
        normalizeSender(sender) in setOf(
            "ban", "toi", "me", "you", "myself", "user", "outgoing"
        )

    private fun isUnknownSender(sender: String): Boolean {
        val value = normalizeSender(sender)
        return value.isBlank() || value == "nguoi gui chua xac dinh" ||
            value == "unknown" || value == "khong xac dinh"
    }

    fun analyze(turns: List<ConversationTurn>): ConversationTrajectoryAssessment {
        if (turns.size < 2) return ConversationTrajectoryAssessment(0, emptyList())

        val incoming = turns
            .filterNot { isUserSender(it.sender) || isUnknownSender(it.sender) }
            .filter { it.text.isNotBlank() }
            .sortedWith(compareBy<ConversationTurn> { it.timestamp })

        if (incoming.size < 2) return ConversationTrajectoryAssessment(0, emptyList())

        val assessments = incoming.map { SentenceIntentAnalyzer.analyze(it.text) }
        val actionIndex = assessments.indices.lastOrNull { index ->
            val assessment = assessments[index]
            assessment.isActionRequest && assessment.actionTargets.any {
                it in setOf(
                    "otp_or_verification_code",
                    "money_or_deposit",
                    "credentials_or_identity",
                    "app_or_remote_access"
                )
            }
        } ?: return ConversationTrajectoryAssessment(0, emptyList())

        // Limit the trajectory window so a long-past request does not keep
        // raising every unrelated later message indefinitely.
        if (actionIndex < assessments.lastIndex - 2) {
            return ConversationTrajectoryAssessment(0, emptyList())
        }

        val actor = normalizeSender(incoming[actionIndex].sender)
        val sameActorIndices = incoming.indices.filter {
            normalizeSender(incoming[it].sender) == actor
        }
        val trustBefore = sameActorIndices.any {
            it < actionIndex && assessments[it].buildsTrustOrAuthority
        }
        val secrecyBefore = sameActorIndices.any {
            it < actionIndex && assessments[it].hasSecrecy
        }
        val pressureBefore = sameActorIndices.any {
            it < actionIndex && assessments[it].hasPressure
        }
        val suppressBefore = sameActorIndices.any {
            it < actionIndex && assessments[it].suppressesVerification
        }

        // Trust by itself is a weak signal. Require a control/pressure cue as well.
        if (!secrecyBefore && !pressureBefore && !suppressBefore) {
            return ConversationTrajectoryAssessment(0, emptyList())
        }

        var score = 0
        val reasons = mutableListOf<String>()
        if (trustBefore) {
            score += 8
            reasons += "Diễn biến: người gửi tạo lòng tin/vai trò hỗ trợ trước khi đưa ra yêu cầu nhạy cảm"
        }
        if (secrecyBefore) {
            score += 12
            reasons += "Diễn biến: người gửi yêu cầu giữ bí mật trước khi yêu cầu hành động nhạy cảm"
        }
        if (pressureBefore) {
            score += 12
            reasons += "Diễn biến: người gửi tạo áp lực trước khi yêu cầu hành động nhạy cảm"
        }
        if (suppressBefore) {
            score += 12
            reasons += "Diễn biến: người gửi ngăn kiểm chứng trước khi yêu cầu hành động nhạy cảm"
        }

        return ConversationTrajectoryAssessment(score.coerceAtMost(40), reasons.distinct())
    }
}
