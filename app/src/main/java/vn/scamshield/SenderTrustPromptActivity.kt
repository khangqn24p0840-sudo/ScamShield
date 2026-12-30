package vn.scamshield

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.widget.Toast

/**
 * Opens from the sender-warning notification so the two decisions remain visible
 * even when Android collapses notification action buttons.
 */
class SenderTrustPromptActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val memoryKey = intent.getStringExtra("sender_memory_key").orEmpty()
        if (!memoryKey.matches(Regex("[0-9a-f]{64}"))) {
            finish()
            return
        }

        val displayName = intent.getStringExtra("sender_display_name")
            ?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: "Người gửi"
        val suspiciousCount = intent.getIntExtra("sender_suspicious_count", 2).coerceAtLeast(2)

        AlertDialog.Builder(this)
            .setTitle("Cảnh báo người gửi")
            .setMessage(
                "Tin nhắn này đến từ $displayName, họ đã có dấu hiệu lừa đảo. " +
                    "ScamShield đã ghi nhận $suspiciousCount tin nhắn đáng ngờ từ người này. " +
                    "Bạn có muốn tiếp tục trò chuyện không?"
            )
            .setPositiveButton("Tin tưởng") { _, _ -> saveChoice(memoryKey, displayName, true) }
            .setNegativeButton("Không tin tưởng") { _, _ -> saveChoice(memoryKey, displayName, false) }
            .setOnCancelListener { finish() }
            .show()
    }

    private fun saveChoice(memoryKey: String, displayName: String, trusted: Boolean) {
        val saved = SenderTrustStore.setDecision(this, memoryKey, trusted)
        val message = when {
            !saved -> "Chưa lưu được lựa chọn cho $displayName."
            trusted ->
                "Đã ghi nhớ $displayName là người bạn chọn Tin tưởng. ScamShield vẫn cảnh báo khi có bằng chứng lừa đảo mạnh."
            else ->
                "Đã ghi nhớ $displayName là người bạn chọn Không tin tưởng."
        }
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        finish()
    }
}
