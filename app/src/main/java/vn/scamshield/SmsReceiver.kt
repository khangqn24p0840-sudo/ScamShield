package vn.scamshield

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony

class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val msgs = Telephony.Sms.Intents.getMessagesFromIntent(i) ?: return
        val protectionEnabled = Protect.on(c)
        msgs.groupBy { it.originatingAddress ?: "?" }.forEach { (from, parts) ->
            val body = parts.joinToString("") { it.messageBody ?: "" }
            val timestamp = parts.maxOfOrNull { it.timestampMillis } ?: System.currentTimeMillis()
            Habit.onText(c, body)
            val monitoredSender = MonitorStore.captureSms(c, from, body, timestamp)
            if (!protectionEnabled && !monitoredSender) return@forEach

            if (Habit.senderBurst(c, from)) {
                Store.log(c, 1, "Nhiều số lạ nhắn tin", "5 số lạ trong 1 giờ")
                Notifier.show(c, "⚠️ Nhiều số lạ nhắn tin liên tiếp", "5 số lạ nhắn trong 1 giờ – dấu hiệu chiến dịch lừa đảo hàng loạt. Đừng bấm link.")
            }

            val risk = ScamDetector.analyzeConversation(body)
            val recent = Store.calledRecently(c, from) && risk.score > 0
            val blocked = Store.isBlocked(c, from)
            if (risk.level >= 1 || recent || blocked) {
                val high = risk.level == 2 || recent || blocked
                val flagReasons = risk.reasons.ifEmpty {
                    listOf(if (blocked) "Số này đã nằm trong danh sách chặn" else "Số này vừa gọi rồi gửi tin nhắn đáng ngờ")
                }
                MonitorStore.markSmsTargetRisk(c, from, if (high) 2 else 1, flagReasons)

                val senderName = SenderTrustStore.resolveSmsDisplayName(c, from)
                val senderProfile = if (risk.level >= 1) {
                    SenderTrustStore.recordSuspicious(
                        context = c,
                        packageName = "sms",
                        conversationKey = Store.digits(from),
                        senderIdentity = "phone:${Store.digits(from)}",
                        displayName = senderName,
                        eventFingerprint = "${timestamp}|${body}"
                    )
                } else null

                if (senderProfile != null &&
                    SenderTrustStore.shouldSuppressTrustedWarning(risk, senderProfile.decision)
                ) {
                    Store.log(
                        c,
                        1,
                        "Đã ghi nhớ người gửi đáng tin: $senderName",
                        "Tin nhắn mới chỉ có tín hiệu mức thấp; vẫn tiếp tục phân tích các tin sau."
                    )
                    return@forEach
                }

                val trustPrompt = senderProfile?.shouldAsk == true
                val title = when {
                    trustPrompt -> "Cảnh báo người gửi"
                    senderProfile?.decision == SenderTrustStore.UNTRUSTED ->
                        "Cảnh báo: Người gửi đã bị đánh dấu không tin tưởng"
                    senderProfile?.decision == SenderTrustStore.TRUSTED ->
                        "Cảnh báo mạnh từ người gửi đã được tin tưởng"
                    recent -> "🚨 Số lạ vừa gọi đã nhắn tin đáng ngờ"
                    risk.level == 2 -> "🚨 Tin nhắn có dấu hiệu LỪA ĐẢO"
                    else -> "⚠️ Tin nhắn đáng ngờ"
                }

                val promptText =
                    "Tin nhắn này đến từ $senderName, họ đã có dấu hiệu lừa đảo. Bạn có muốn tiếp tục trò chuyện không."
                val ordinaryDetails =
                    "Từ $senderName: ${risk.reasons.joinToString(", ")}." +
                        if (recent) " Số này vừa gọi cho bạn – hãy xác minh qua kênh độc lập." else " Không bấm link, không cung cấp OTP."
                val details = when {
                    trustPrompt -> "$promptText Đã ghi nhận ${senderProfile?.suspiciousCount ?: 2} tin nhắn có dấu hiệu đáng ngờ từ người này."
                    senderProfile?.decision == SenderTrustStore.UNTRUSTED ->
                        "Bạn đã chọn Không tin tưởng $senderName. Tin nhắn mới tiếp tục có dấu hiệu đáng ngờ. " + ordinaryDetails
                    senderProfile?.decision == SenderTrustStore.TRUSTED ->
                        "Dù bạn đã chọn Tin tưởng $senderName, tin nhắn mới có bằng chứng rủi ro mạnh. " + ordinaryDetails
                    else -> ordinaryDetails
                }

                val finalAlertLevel = if (high || trustPrompt) 2 else 1
                Store.log(c, finalAlertLevel, "$title từ $senderName", details)
                val shown = Notifier.show(
                    c,
                    title,
                    details,
                    blockNum = if (trustPrompt) null else from.takeIf { Store.digits(it).length >= 7 },
                    speechText = if (trustPrompt) promptText else null,
                    feedbackEventId = if (!trustPrompt && (risk.level >= 1 || recent)) AppChatMonitor.newEventId() else null,
                    feedbackCategory = risk.reasons.take(3).joinToString("|").ifBlank { "SMS_CONTEXT" },
                    feedbackConfidence = if (high) "HIGH" else "MEDIUM",
                    learningText = body.takeIf { !trustPrompt && (risk.level >= 1 || recent) },
                    dedupeKey = if (trustPrompt) {
                        "sender-trust-prompt|${senderProfile?.key}|${senderProfile?.suspiciousCount}"
                    } else null,
                    alertLevel = finalAlertLevel,
                    senderTrustPrompt = trustPrompt,
                    senderMemoryKey = senderProfile?.key,
                    senderDisplayName = senderProfile?.displayName ?: senderName,
                    senderSuspiciousCount = senderProfile?.suspiciousCount ?: 0
                )
                if (shown) Alerter.fire(c, finalAlertLevel)
            }
        }
    }
}
