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
            if (!protectionEnabled && !monitoredSender) return@forEach
            if (Habit.senderBurst(c, from)) {
                Store.log(c, 1, "Nhiều số lạ nhắn tin", "5 số lạ trong 1 giờ")
                Notifier.show(c, "⚠️ Nhiều số lạ nhắn tin liên tiếp", "5 số lạ nhắn trong 1 giờ – dấu hiệu chiến dịch lừa đảo hàng loạt. Đừng bấm link.")
            }
            val watchedTarget = MonitorStore.targets(c).firstOrNull { target ->
                target.channel == "sms" &&
                    Store.digits(target.identifier) == Store.digits(from)
            }
            val recentMessages = watchedTarget?.let {
                MonitorStore.recentMessages(c, it.id, 8)
            }.orEmpty()
            val risk = if (recentMessages.size > 1) {
                ScamDetector.analyzeConversation(
                    recentMessages.map { item ->
                        ConversationTurn(item.sender, item.body, item.timestamp)
                    }
                )
            } else {
                ScamDetector.analyze(body)
            }
            val recent = Store.calledRecently(c, from) && risk.score > 0   // số lạ vừa gọi rồi nhắn tin có link/từ khóa lạ
            val blocked = Store.isBlocked(c, from)
            if (risk.level >= 1 || recent || blocked) {
                val high = risk.level == 2 || recent || blocked
                val flagReasons = risk.reasons.ifEmpty {
                    listOf(if (blocked) "Số này đã nằm trong danh sách chặn" else "Số này vừa gọi rồi gửi tin nhắn đáng ngờ")
                }
                MonitorStore.markSmsTargetRisk(c, from, if (high) 2 else 1, flagReasons)
                val t = when { recent -> "🚨 Số lạ vừa gọi đã nhắn tin đáng ngờ"; risk.level == 2 -> "🚨 Tin nhắn có dấu hiệu LỪA ĐẢO"; else -> "⚠️ Tin nhắn đáng ngờ" }
                Store.log(c, if (high) 2 else 1, "$t từ $from", body)
                val advice = if (recent) " Số này vừa gọi cho bạn – nên CHẶN ngay, không bấm link." else " Không bấm link, không cung cấp OTP."
                Notifier.show(c, t, "Từ $from: " + risk.reasons.joinToString(", ") + "." + advice, from.takeIf { Store.digits(it).length >= 7 })
                Alerter.fire(c, if (high) 2 else 1)
            }
        }
    }
}
