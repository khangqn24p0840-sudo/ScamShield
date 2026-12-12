package vn.scamshield

import android.content.Context

data class FloatingSafetySnapshot(
    val kind: Int,
    val score: Int,
    val title: String,
    val detail: String,
    val source: String,
    val updatedAt: Long
)

data class FloatingChatVisit(
    val packageName: String,
    val appName: String,
    val contactLabel: String?,
    val enteredAt: Long,
    val dismissed: Boolean
)

/** Chỉ phản ánh nội dung mới nhất mà ScamShield đã phân tích, không đại diện cho mọi nội dung trên điện thoại. */
object FloatingSafetyStatus {
    private const val PREFS = "scamshield_floating_safety_status"
    private const val KEY_KIND = "kind"
    private const val KEY_SCORE = "score"
    private const val KEY_TITLE = "title"
    private const val KEY_DETAIL = "detail"
    private const val KEY_SOURCE = "source"
    private const val KEY_UPDATED = "updated"
    private const val KEY_CHAT_PACKAGE = "chat_package"
    private const val KEY_CHAT_APP = "chat_app"
    private const val KEY_CHAT_TITLE = "chat_title"
    private const val KEY_CHAT_ENTERED = "chat_entered"
    private const val KEY_CHAT_DISMISSED = "chat_dismissed"

    fun showChatTrustPrompt(
        c: Context,
        packageName: String,
        appName: String,
        contactLabel: String? = null
    ) {
        val p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val safeTitle = contactLabel?.trim()?.take(70)?.takeIf { it.isNotBlank() }
        val oldPackage = p.getString(KEY_CHAT_PACKAGE, null)
        val oldTitle = p.getString(KEY_CHAT_TITLE, null)
        if (oldPackage == packageName && oldTitle == safeTitle) return
        p.edit()
            .putString(KEY_CHAT_PACKAGE, packageName.take(120))
            .putString(KEY_CHAT_APP, appName.take(48))
            .putString(KEY_CHAT_TITLE, safeTitle)
            .putLong(KEY_CHAT_ENTERED, System.currentTimeMillis())
            .putBoolean(KEY_CHAT_DISMISSED, false)
            .apply()
    }

    fun clearChatTrustPrompt(c: Context) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(KEY_CHAT_PACKAGE)
            .remove(KEY_CHAT_APP)
            .remove(KEY_CHAT_TITLE)
            .remove(KEY_CHAT_ENTERED)
            .remove(KEY_CHAT_DISMISSED)
            .apply()
    }

    fun dismissChatTrustPrompt(c: Context) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_CHAT_DISMISSED, true)
            .apply()
    }

    fun readChatVisit(c: Context): FloatingChatVisit? {
        val p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val pkg = p.getString(KEY_CHAT_PACKAGE, null)?.takeIf { it.isNotBlank() } ?: return null
        return FloatingChatVisit(
            packageName = pkg,
            appName = p.getString(KEY_CHAT_APP, null) ?: "ứng dụng nhắn tin",
            contactLabel = p.getString(KEY_CHAT_TITLE, null)?.takeIf { it.isNotBlank() },
            enteredAt = p.getLong(KEY_CHAT_ENTERED, 0L),
            dismissed = p.getBoolean(KEY_CHAT_DISMISSED, false)
        )
    }

    fun updateAi(c: Context, score: Int, detail: String, source: String) {
        val bounded = score.coerceIn(0, 100)
        val kind = when {
            bounded >= 70 -> 3
            bounded >= 35 -> 2
            else -> 1
        }
        val title = when (kind) {
            3 -> "NGUY CƠ CAO"
            2 -> "CÓ DẤU HIỆU ĐÁNG NGỜ"
            else -> "CHƯA THẤY DẤU HIỆU RỦI RO"
        }
        save(c, kind, bounded, title, detail, source)
    }

    fun updateLocal(c: Context, score: Int, detail: String, source: String) {
        val bounded = score.coerceIn(0, 100)
        val kind = when {
            bounded >= 60 -> 3
            bounded >= 30 -> 2
            else -> 1
        }
        val title = when (kind) {
            3 -> "NGUY CƠ CAO"
            2 -> "CẦN CẨN TRỌNG"
            else -> "CHƯA THẤY DẤU HIỆU RỦI RO"
        }
        save(c, kind, bounded, title, detail, source)
    }

    fun updateCall(c: Context, score: Int, liveLevel: Int, detail: String, source: String) {
        val bounded = score.coerceIn(0, 100)
        val kind = when {
            liveLevel >= 2 -> 3
            liveLevel >= 1 -> 2
            else -> 1
        }
        val title = when (kind) {
            3 -> "CUỘC GỌI NGUY CƠ CAO"
            2 -> "CUỘC GỌI CẦN CHÚ Ý"
            else -> "CHƯA THẤY DẤU HIỆU RỦI RO"
        }
        save(c, kind, bounded, title, detail, source)
    }

    fun updateAlert(c: Context, level: Int, detail: String, source: String) {
        val kind = if (level >= 2) 3 else 2
        val title = if (kind == 3) "CẢNH BÁO NGUY CƠ CAO" else "CẦN CHÚ Ý"
        save(c, kind, -1, title, detail, source)
    }

    /** Trạng thái đang chờ/không đủ dữ liệu; chỉ hiển thị thông tin, không phải cảnh báo. */
    fun updatePending(c: Context, detail: String, source: String) {
        save(c, 0, -1, "ĐANG KIỂM TRA", detail, source)
    }

    /** Kết quả chưa phát hiện dấu hiệu; không đồng nghĩa URL chắc chắn an toàn. */
    fun updateNotice(c: Context, title: String, detail: String, source: String) {
        save(c, 1, -1, title, detail, source)
    }

    fun read(c: Context): FloatingSafetySnapshot {
        val prefs = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val kind = prefs.getInt(KEY_KIND, 0).coerceIn(0, 3)
        return FloatingSafetySnapshot(
            kind = kind,
            score = prefs.getInt(KEY_SCORE, -1),
            title = prefs.getString(KEY_TITLE, null) ?: "CHƯA CÓ KẾT QUẢ",
            detail = prefs.getString(KEY_DETAIL, null)
                ?: "ScamShield chưa có kết quả phân tích mới.",
            source = prefs.getString(KEY_SOURCE, null) ?: "",
            updatedAt = prefs.getLong(KEY_UPDATED, 0L)
        )
    }

    private fun save(c: Context, kind: Int, score: Int, title: String, detail: String, source: String) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt(KEY_KIND, kind)
            .putInt(KEY_SCORE, score)
            .putString(KEY_TITLE, title.take(64))
            .putString(KEY_DETAIL, detail.take(260))
            .putString(KEY_SOURCE, source.take(48))
            .putLong(KEY_UPDATED, System.currentTimeMillis())
            .apply()
    }
}
