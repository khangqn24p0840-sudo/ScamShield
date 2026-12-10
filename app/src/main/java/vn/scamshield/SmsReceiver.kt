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
            Habit.onText(c, body)
            val monitoredSender = MonitorStore.captureSms(
                c, from, body, parts.maxOfOrNull { it.timestampMillis } ?: System.currentTimeMillis()
            )
            if (AiOnlyExperiment.isEnabled(c)) {
                if (!monitoredSender) {
                    AiOnlyMessageWorker.enqueue(
                        c, "sms", "sms|" + Store.digits(from), from, body
                    )
                }
                // AI-only means every incoming SMS delivered by Android is analyzed,
                // even when the separate on-device SMS protection switch is off.
                // Monitored senders already enter ConversationAiMonitor via captureSms().
                // Do not run the local keyword/TFLite warning path in this experiment.
                return@forEach
            }
            if (!protectionEnabled && !monitoredSender) return@forEach
            if (Habit.senderBurst(c, from)) {
                Store.log(c, 1, "Nhiều số lạ nhắn tin", "5 số lạ trong 1 giờ")
                Notifier.show(c, "⚠️ Nhiều số lạ nhắn tin liên tiếp", "5 số lạ nhắn trong 1 giờ – dấu hiệu chiến dịch lừa đảo hàng loạt. Đừng bấm link.")
            }
            val r = ScamDetector.analyze(body)
            FloatingSafetyStatus.updateLocal(
                c,
                r.score,
                r.reasons.joinToString(" · ").ifBlank {
                    "Chưa thấy dấu hiệu rủi ro nổi bật trong tin nhắn SMS vừa quét."
                },
                "SMS tại máy"
            )
            val recent = Store.calledRecently(c, from) && r.score > 0   // số lạ vừa gọi rồi nhắn tin có link/từ khóa lạ
            val blocked = Store.isBlocked(c, from)
            if (r.level >= 1 || recent || blocked) {
                val high = r.level == 2 || recent || blocked
                val flagReasons = r.reasons.ifEmpty {
                    listOf(if (blocked) "Số này đã nằm trong danh sách chặn" else "Số này vừa gọi rồi gửi tin nhắn đáng ngờ")
                }
                MonitorStore.markSmsTargetRisk(c, from, if (high) 2 else 1, flagReasons)
                val t = when { recent -> "🚨 Số lạ vừa gọi đã nhắn tin đáng ngờ"; r.level == 2 -> "🚨 Tin nhắn có dấu hiệu LỪA ĐẢO"; else -> "⚠️ Tin nhắn đáng ngờ" }
                Store.log(c, if (high) 2 else 1, "$t từ $from", body)
                if (recent || blocked) {
                    FloatingSafetyStatus.updateAlert(
                        c, if (high) 2 else 1,
                        flagReasons.joinToString(" · "),
                        "SMS bảo vệ"
                    )
                } else {
                    FloatingSafetyStatus.updateLocal(
                        c, r.score,
                        r.reasons.joinToString(" · ").ifBlank { "Tin nhắn vừa quét." },
                        "SMS tại máy"
                    )
                }
                val advice = if (recent) " Số này vừa gọi cho bạn – nên CHẶN ngay, không bấm link." else " Không bấm link, không cung cấp OTP."
                Notifier.show(c, t, "Từ $from: " + r.reasons.joinToString(", ") + "." + advice, from.takeIf { Store.digits(it).length >= 7 })
                Alerter.fire(c, if (high) 2 else 1)
            }
        }
    }
}
