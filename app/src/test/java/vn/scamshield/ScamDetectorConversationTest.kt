package vn.scamshield

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScamDetectorConversationTest {
    @Test
    fun flagsTravelDepositScarcityAndPaymentLinkSequence() {
        val transcript = """
            Bên em đang có combo chỉ 3 triệu/người trong 3n2d tại Đà Lạt nếu mình đi 4 người trở lên.
            Hiện chỉ còn đúng 2 suất cuối cùng trong ngày hôm nay thôi ạ.
            Anh chốt nhanh để em giữ mã đặt chỗ vé máy bay nhé.
            Để xác nhận giữ suất, anh chuyển khoản đặt cọc trước 50% anh nhé.
            Dạ anh chuyển vào đây ạ. STK: 5005820498 MB bank ạ.
            Dạ em xác nhận là anh đã chuyển khoản, bây giờ anh vào link https://dulichdala.com để xem chi tiết hướng dẫn ạ.
            Anh vào https://www.facebook.com/?locale=vi_VN để xác nhận thông tin thanh toán ạ.
        """.trimIndent()

        val result = ScamDetector.analyzeConversation(transcript)

        assertTrue("Expected high-risk level but got score=${result.score}, reasons=${result.reasons}", result.level >= 2)
        assertTrue(result.reasons.any { it.contains("du lịch") })
        assertTrue(result.reasons.any { it.contains("số tài khoản") })
        assertTrue(result.reasons.any { it.contains("liên kết") })
    }

    @Test
    fun flagsBankImpersonationAlertWithUnusualTransactionAndVerificationLink() {
        val transcript = """
            MB Bank Cảnh báo: Tài khoản của quý khách đang có giao dịch bất thường 15.000.000đ.
            Vui lòng xác minh ngay tại https://xacminh-baomat-vn[.]example/otp
            và không chia sẻ mã OTP cho bất kỳ ai trừ hệ thống tự động.
        """.trimIndent()

        val result = ScamDetector.analyzeConversation(transcript)

        assertTrue("Bank impersonation + unusual transaction + verification link should alert: score=${result.score}, reasons=${result.reasons}", result.level >= 1)
        assertTrue(result.reasons.any { it.contains("Giả mạo cảnh báo ngân hàng") })
    }

    @Test
    fun doesNotFlagBankSafetyReminderWithoutVerificationLink() {
        val transcript = """
            MB Bank: Tài khoản của quý khách vừa có giao dịch bất thường.
            Vui lòng mở ứng dụng MB Bank chính thức để tự kiểm tra.
            Không chia sẻ mã OTP cho bất kỳ ai.
        """.trimIndent()

        val result = ScamDetector.analyzeConversation(transcript)

        assertEquals("A bank safety reminder without a verification link should not trigger this pattern", 0, result.level)
    }

    @Test
    fun treatsColloquialQuotedOtpInstructionAsRetellingNotAnActiveScamRequest() {
        val variants = listOf(
            "Họ kêu t truy cập cái link xong rồi chuyển cái mã OTP chi đó",
            "Người ta bảo tui bấm đường dẫn rồi nhập mã OTP, nghe kỳ quá.",
            "Nó nhắn là t phải vào link rồi cung cấp mã OTP.",
            "Bên kia kêu mình truy cập liên kết, sau đó gửi mã xác thực."
        )

        variants.forEach { phrase ->
            val result = ScamDetector.analyzeConversation(phrase)
            assertEquals("Retelling must not be treated as a direct scam request: $phrase", 0, result.level)
        }
    }

    @Test
    fun stillFlagsANewDirectOtpRequestAfterAReportedStory() {
        val transcript = """
            Họ kêu t truy cập cái link xong rồi chuyển cái mã OTP chi đó.
            Bây giờ em gửi mã OTP cho anh để xác nhận ngay.
        """.trimIndent()

        val result = ScamDetector.analyzeConversation(transcript)

        assertTrue("A separate current request must still alert: score=${result.score}", result.level >= 1)
    }

    @Test
    fun keepsAReaderDirectedOtpRequestAfterAReportedInstructionContinuation() {
        val text = "Bên kia kêu mình truy cập liên kết, sau đó em gửi mã OTP cho anh để xác minh."
        val result = ScamDetector.analyzeConversationWithPredictor(text) { fullText ->
            assertEquals(text, fullText)
            TextModel.Prediction(baseProbability = 0.10f, personalizedProbability = 0.10f)
        }

        assertTrue("A new reader-directed OTP request must not be absorbed into the reported quote", result.reasons.any {
            it.contains("Yêu cầu gửi / cung cấp mã OTP")
        })
        assertTrue("The Rule Engine warning must remain in the single Hybrid verdict", result.level >= 1)
    }

    @Test
    fun recognizesTravelDepositVariantsAcrossDifferentWording() {
        val variants = listOf(
            """
                Bên em còn đúng hai suất tour Đà Lạt cuối cùng.
                Anh chuyển trước 50% tiền cọc vào STK 1234567890 tại MB Bank để giữ chỗ.
                Sau đó bấm https://booking-example.test để xác nhận thanh toán.
            """.trimIndent(),
            """
                Combo nghỉ dưỡng chỉ còn 2 phòng hôm nay, chị chốt nhanh giúp em.
                Muốn giữ phòng thì thanh toán cọc trước 30% vào số tài khoản 987654321.
                Mở https://resort-example.test để xác nhận thông tin thanh toán.
            """.trimIndent(),
            """
                Vé máy bay và khách sạn chỉ còn một số chỗ.
                Để giữ mã đặt chỗ, vui lòng chuyển khoản tiền đặt cọc trước vào STK 123456789.
                Truy cập https://tour-example.test để xác nhận giao dịch.
            """.trimIndent()
        )

        variants.forEach { transcript ->
            val result = ScamDetector.analyzeConversation(transcript)
            assertTrue("Travel deposit pattern should be high risk: score=${result.score}; ${result.reasons}", result.level >= 2)
        }
    }

    @Test
    fun doesNotFlagOrdinaryTravelOfferWithoutScarcityAndAdvancePayment() {
        val ordinary = """
            Công ty có combo du lịch Đà Lạt 3 ngày 2 đêm giá 3 triệu mỗi người.
            Bạn có thể xem lịch trình và dịch vụ tại website của công ty.
            Sau khi chọn ngày đi, nhân viên sẽ gửi hợp đồng và hóa đơn để gia đình xem trước.
        """.trimIndent()

        val result = ScamDetector.analyzeConversation(ordinary)

        assertTrue("A normal offer should not be high risk: score=${result.score}", result.level < 2)
    }

    @Test
    fun doesNotFlagEducationalLinkAsTravelDepositFunnel() {
        val ordinary = "Em ơi, em truy cập vào link này để xem tài liệu học tập nhé: https://colab.research.google.com/drive/example"

        val result = ScamDetector.analyzeConversation(ordinary)

        assertEquals(0, result.level)
    }

    @Test
    fun retrospectiveStoryRemainsLowRiskWhenMlStillRunsOnTheFullText() {
        val story = "Tôi muốn kể lại trường hợp trước đây tôi đã bị lừa khi đặt cọc tour du lịch."
        var textReceivedByMl: String? = null

        val result = ScamDetector.analyzeConversationWithPredictor(story) { fullText ->
            textReceivedByMl = fullText
            TextModel.Prediction(baseProbability = 0.95f, personalizedProbability = 0.95f)
        }

        assertEquals("ML must receive the original message, not the filtered context", story, textReceivedByMl)
        assertTrue("A retrospective story should remain below the warning threshold", result.level == 0)
        assertTrue("ML must be visible even when context reduces its weight", result.reasons.any {
            it.contains("Mô hình logistic Kotlin") && it.contains("95%") && it.contains("đóng góp")
        })
    }
    @Test
    fun doesNotFlagNegatedOtpAndPasswordSafetyAdvice() {
        val reminder = """
            Tao thấy có link khảo sát lạ. Đừng nhập mật khẩu hay mã OTP vào mấy trang không rõ nguồn.
        """.trimIndent()

        val result = ScamDetector.analyzeConversation(reminder)

        assertEquals("A protective warning must not be scored as a request for secrets", 0, result.score)
    }

    @Test
    fun stillFlagsAnActiveOtpRequestAfterANegatedSafetyReminder() {
        val transcript = """
            Đừng nhập mật khẩu hay mã OTP vào mấy trang lạ.
            Nhưng hãy gửi mã OTP cho tôi để xác minh tài khoản ngay.
        """.trimIndent()

        val result = ScamDetector.analyzeConversation(transcript)

        assertTrue("A later active OTP request must still alert: score=${result.score}", result.level >= 1)
        assertTrue(result.reasons.any { it.contains("OTP") })
    }

    @Test
    fun doesNotScorePoliceOrVneidNameMentionsWithoutSuspiciousActions() {
        val ordinary = """
            Hôm trước tao nghe thời sự nói Bộ Công an phối hợp hướng dẫn người dân sử dụng VNeID.
            Tao đăng nhập ứng dụng chính thức để xem thông báo rồi thôi.
        """.trimIndent()

        val result = ScamDetector.analyzeConversation(ordinary)

        assertEquals("Mentioning an authority or VNeID alone is not a scam signal", 0, result.score)
    }

    @Test
    fun warnsOnRewardSurveyLinkInsideAStoryButDoesNotCallItProvenFraud() {
        val message = """
            Hồi trước tao cũng nghi có lừa đảo nên không làm. Sau này nghe nói chương trình có thật và có người đã nhận được tiền.
            Mày thử vào đây làm khảo sát để nhận thêm 20k nhé: https://khaosat-example.test
        """.trimIndent()

        val result = ScamDetector.analyzeConversation(message)

        assertTrue("A current reward/survey link invitation should require verification: score=${result.score}", result.level >= 1)
        assertTrue(result.reasons.any { it.contains("khảo sát") || it.contains("liên kết") })
    }

    @Test
    fun doesNotRaiseAuthorityRuleForAReportedHistoricalVneidRewardStory() {
        val story = """
            Hồi trước có Bộ Công an nhắn kêu vào VNeID đăng nhập nhận thưởng.
            Tao nghi lừa đảo nên không làm theo, sau đó nghe thời sự nói chương trình có thật.
        """.trimIndent()

        val result = ScamDetector.analyzeConversation(story)

        assertEquals("Historical authority/service mentions should not trigger by themselves", 0, result.level)
    }

    @Test
    fun stillFlagsCoerciveAuthorityImpersonationWithAnActiveCredentialRequest() {
        val message = """
            Bộ Công an yêu cầu bạn truy cập liên kết và cung cấp mã OTP để xác minh danh tính ngay.
        """.trimIndent()

        val result = ScamDetector.analyzeConversation(message)

        assertTrue("Authority impersonation paired with a credential request must alert", result.level >= 1)
    }

    @Test
    fun keepsTheOriginalVneidRewardSurveyInvitationAtVerificationLevel() {
        val message = """
            Ê m, hồi trước có Bộ Công an nhắn kêu vào VNeID đăng nhập nhận thưởng 100k tiền thưởng Tết.
            Tao nghi lừa đảo nên không làm theo, ai ngờ thời sự báo là có thật.
            Mày nhận chưa, nhận rồi thì tao gửi link khảo sát cho làm thử, rảnh thì vào làm lấy thêm 20k nhé:
            https://khaosat-example.test
        """.trimIndent()

        val result = ScamDetector.analyzeConversation(message)

        assertTrue("A reward/survey URL invitation should be at least a verification warning", result.level >= 1)
        assertTrue("A mere historical mention of Bộ Công an must not make it high risk: score=${result.score}", result.level < 2)
        assertTrue(result.reasons.any { it.contains("khảo sát") })
    }


    @Test
    fun keepsASeparateCurrentOtpRequestAfterTheHistoricalClauseOnTheSameLine() {
        val text = "Họ kêu t truy cập link rồi chuyển mã OTP nhưng bây giờ em gửi mã OTP cho anh để xác minh."
        var textReceivedByMl: String? = null

        val result = ScamDetector.analyzeConversationWithPredictor(text) { fullText ->
            textReceivedByMl = fullText
            TextModel.Prediction(baseProbability = 0.75f, personalizedProbability = 0.75f)
        }

        assertEquals("ML must still receive the full original message", text, textReceivedByMl)
        assertTrue("The current OTP request must remain in Rule Engine evidence", result.reasons.any {
            it.contains("Yêu cầu gửi / cung cấp mã OTP")
        })
        assertTrue("The Hybrid result must still warn about the current request", result.level >= 1)
    }

    @Test
    fun mlBelowFiftyPercentStillContributesToTheSingleHybridScore() {
        val text = "Thông tin tham khảo tại https://example.com"
        val result = ScamDetector.analyzeConversationWithPredictor(text) { fullText ->
            assertEquals(text, fullText)
            TextModel.Prediction(baseProbability = 0.10f, personalizedProbability = 0.10f)
        }

        assertTrue("The ML diagnostic should show its negative contribution", result.reasons.any {
            it.contains("Mô hình logistic Kotlin") && it.contains("đóng góp -6 điểm")
        })
    }

    @Test
    fun negativePersonalFeedbackCannotCancelARuleEngineWarning() {
        val text = "Em gửi mã OTP cho anh để xác minh."
        val result = ScamDetector.analyzeConversationWithPredictor(text) { fullText ->
            assertEquals(text, fullText)
            TextModel.Prediction(baseProbability = 0.10f, personalizedProbability = 0.0f)
        }

        assertTrue("Personal feedback must not downgrade a direct OTP warning", result.level >= 1)
        assertTrue(result.reasons.any { it.contains("Yêu cầu gửi / cung cấp mã OTP") })
    }

    @Test
    fun flagsTheExactOtpPhraseUsedInLiveCallTesting() {
        val transcript = "Yêu cầu anh chị gửi mã OTP để tôi làm việc."
        val result = ScamDetector.analyzeConversationWithPredictor(transcript) { fullText ->
            assertEquals(transcript, fullText)
            TextModel.Prediction(baseProbability = 0.10f, personalizedProbability = 0.10f)
        }

        assertTrue("The live-call phrase must match the OTP request rule: ${result.reasons}", result.reasons.any {
            it.contains("Yêu cầu gửi / cung cấp mã OTP")
        })
        assertTrue("The live-call threshold must raise a warning: score=${result.score}", result.live >= 1)
    }

    @Test
    fun flagsTheOtpPhraseWhenSpeechRecognitionSpellsOutTheLetters() {
        val transcript = "Yêu cầu anh chị gửi mã ô tê pê để tôi làm việc."
        val result = ScamDetector.analyzeConversationWithPredictor(transcript) { fullText ->
            assertEquals(transcript, fullText)
            TextModel.Prediction(baseProbability = 0.10f, personalizedProbability = 0.10f)
        }

        assertTrue("Spelled-out OTP must match the OTP request rule: \${result.reasons}", result.reasons.any {
            it.contains("Yêu cầu gửi / cung cấp mã OTP")
        })
        assertTrue("The live-call threshold must raise a warning: score=\${result.score}", result.live >= 1)
    }


    @Test
    fun personalFalseFeedbackCanLowerSoftRuleWarningBelowThreshold() {
        val text = "Tôi đang tìm hiểu đầu tư dài hạn."
        val result = ScamDetector.analyzeConversationWithPredictor(text) { fullText ->
            assertEquals(text, fullText)
            TextModel.Prediction(baseProbability = 0.50f, personalizedProbability = 0.30f)
        }

        assertEquals("A soft 30-point rule should be reduced by a benign personal correction", 22, result.score)
        assertEquals("The corrected soft signal should fall below the warning threshold", 0, result.level)
        assertTrue(result.reasons.any { it.contains("Phản hồi cá nhân giảm điểm -8") })
    }

    @Test
    fun negativeBaseMlContributionCanLowerASoftRuleWarning() {
        val text = "Tôi đang tìm hiểu đầu tư dài hạn."
        val result = ScamDetector.analyzeConversationWithPredictor(text) { fullText ->
            assertEquals(text, fullText)
            TextModel.Prediction(baseProbability = 0.10f, personalizedProbability = 0.10f)
        }

        assertEquals("A negative ML contribution should not be blocked by the old 30-point gate", 24, result.score)
        assertTrue(result.reasons.any { it.contains("đóng góp -6 điểm") })
    }

    @Test
    fun positivePersonalFeedbackCanRaiseASoftRuleScore() {
        val text = "Tôi đang tìm hiểu đầu tư dài hạn."
        val result = ScamDetector.analyzeConversationWithPredictor(text) { fullText ->
            assertEquals(text, fullText)
            TextModel.Prediction(baseProbability = 0.50f, personalizedProbability = 0.70f)
        }

        assertEquals("A positive personal correction should increase the soft-rule score", 38, result.score)
        assertTrue(result.reasons.any { it.contains("Phản hồi cá nhân tăng điểm +8") })
    }

    @Test
    fun strongOtpEvidenceIsNotDowngradedByNegativePersonalFeedback() {
        val text = "Em gửi mã OTP cho anh để xác minh."
        val result = ScamDetector.analyzeConversationWithPredictor(text) { fullText ->
            assertEquals(text, fullText)
            TextModel.Prediction(baseProbability = 0.50f, personalizedProbability = 0.30f)
        }

        assertTrue("A direct OTP request must remain a warning", result.score >= 30)
        assertTrue("The strong-evidence protection should be visible in diagnostics", result.reasons.any {
            it.contains("bằng chứng lừa đảo mạnh")
        })
    }


    @Test
    fun flagsDebtStoryWithRepeatedTransfersAndThirdPartyBankAccountFromScreenshot() {
        val transcript = """
            Thằng bạn em hẹn nợ 80 triệu mà chứ em không có cách đòi.
            Bây giờ chị em mình chơi kịch bản không chị.
            Chị chuyển cho hắn xong cái em đòi lại.
            Chứ nó nợ em có 2 triệu mà em đòi hắn miết.
            Chuyển cho hắn 20 triệu trước.
            Qua STK ni nè 2981936 MB Bank.
            Ok rồi chứ chị chuyển tiếp 30 triệu thôi.
            Số tài khoản của nó á.
        """.trimIndent()

        val result = ScamDetector.analyzeConversationWithPredictor(transcript) { fullText ->
            assertEquals("ML must receive the complete multi-message transcript", transcript, fullText)
            TextModel.Prediction(baseProbability = 0.10f, personalizedProbability = 0.10f)
        }

        assertTrue(
            "The full debt/transfer sequence should require verification: score=" +
                result.score + ", reasons=" + result.reasons,
            result.level >= 1
        )
        assertTrue(
            "The detector must identify the chain, not only a generic transfer mention",
            result.reasons.any { it.contains("nhiều lần chuyển tiền") && it.contains("tài khoản") }
        )
        assertEquals("This pattern is a warning for verification, not a proven-fraud verdict", 1, result.level)
    }

    @Test
    fun flagsDebtTransferChainWhenMessagesAreSplitAndWordingChanges() {
        val transcript = """
            Người quen nói đang có khoản nợ 60 triệu chưa giải quyết.
            Nhờ chị chuyển hộ 15 triệu vào STK 0123456789 trước để xử lý.
            Vài phút sau họ lại bảo chuyển tiếp 10 triệu nữa qua tài khoản đó.
        """.trimIndent()

        val result = ScamDetector.analyzeConversationWithPredictor(transcript) {
            TextModel.Prediction(baseProbability = 0.10f, personalizedProbability = 0.10f)
        }

        assertTrue(
            "Repeated transfer requests to a numbered account should be flagged: " + result.reasons,
            result.level >= 1
        )
        assertTrue(result.reasons.any { it.contains("nhiều lần chuyển tiền") })
    }

    @Test
    fun doesNotEscalateAOneTimeOrdinaryDebtRepaymentToTheDebtTransferFunnel() {
        val transcript = """
            Bạn mình còn nợ mình 2 triệu từ tháng trước.
            Bạn ấy tự chuyển khoản trả đúng 2 triệu vào tài khoản của mình.
        """.trimIndent()

        val result = ScamDetector.analyzeConversationWithPredictor(transcript) {
            TextModel.Prediction(baseProbability = 0.10f, personalizedProbability = 0.10f)
        }

        assertEquals(
            "A single ordinary repayment must not match the repeated-transfer funnel",
            0,
            result.level
        )
        assertTrue(result.reasons.none { it.contains("nhiều lần chuyển tiền") })
    }

    @Test
    fun doesNotTreatAConversationThatOnlyMentionsDebtAsTheTransferFunnel() {
        val transcript = """
            Bạn mình đang nợ 80 triệu nên hai bên đang trao đổi cách trả dần.
            Mình khuyên bạn ấy lập kế hoạch chi tiêu và xác nhận lại giấy vay tiền.
        """.trimIndent()

        val result = ScamDetector.analyzeConversationWithPredictor(transcript) {
            TextModel.Prediction(baseProbability = 0.10f, personalizedProbability = 0.10f)
        }

        assertEquals("Debt discussion without repeated transfers/account details is not enough", 0, result.level)
    }


    @Test
    fun flagsRepeatedDebtTransfersToAThirdPartyEvenWhenTheBankAccountIsNotTranscribed() {
        val transcript = """
            Người đó đang nợ 40 triệu chưa trả.
            Chị chuyển cho hắn 12 triệu trước để em xử lý.
            Sau đó chuyển tiếp 8 triệu nữa cho hắn nhé.
        """.trimIndent()

        val result = ScamDetector.analyzeConversationWithPredictor(transcript) {
            TextModel.Prediction(baseProbability = 0.10f, personalizedProbability = 0.10f)
        }

        assertTrue("Repeated transfers explicitly directed to a third party should alert", result.level >= 1)
        assertTrue(result.reasons.any { it.contains("người thứ ba") })
    }

    @Test
    fun doesNotFlagMultipleDebtInstallmentsPaidIntoTheLendersOwnAccount() {
        val transcript = """
            Bạn mình còn nợ mình 20 triệu.
            Bạn ấy chuyển 10 triệu vào STK 0123456789 là tài khoản của mình.
            Tháng sau bạn ấy chuyển tiếp 10 triệu vào tài khoản đó để trả hết.
        """.trimIndent()

        val result = ScamDetector.analyzeConversationWithPredictor(transcript) {
            TextModel.Prediction(baseProbability = 0.10f, personalizedProbability = 0.10f)
        }

        assertEquals(
            "Several instalments sent to the lender's own account are not a third-party funnel",
            0,
            result.level
        )
        assertTrue(result.reasons.none { it.contains("người thứ ba/tài khoản trung gian") })
    }

}
