package vn.scamshield

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Một lựa chọn bật/tắt chung cho các ứng dụng chat được hỗ trợ.
 * Việc cấp quyền Trợ năng của Android và việc đồng ý gửi nội dung lên máy chủ
 * là hai lựa chọn riêng; phần gửi AI do ConversationAiMonitor kiểm soát.
 */
object AppChatMonitor {
    private const val PREFS = "app_chat_monitor_v1"
    private const val ENABLED_ALL = "enabled_all_supported"
    private const val EXPLAINED_ALL = "explained_all_supported"

    private val supported = setOf(
        "com.zing.zalo",
        "com.facebook.orca",
        "com.facebook.mlite",
        "com.facebook.katana",
        "org.telegram.messenger",
        "com.viber.voip",
        "com.instagram.android",
        "com.whatsapp",
        "com.zhiliaoapp.musically",
        "com.ss.android.ugc.trill",
        "com.google.android.apps.messaging"
    )

    fun supportedPackages(): Set<String> = supported

    /**
     * The explicit opt-in enables screen-wide scanning for the foreground app.
     * Keep system surfaces, keyboards, this app, banking apps and VNeID out of scope.
     */
    fun isEnabled(context: Context, packageName: String): Boolean {
        if (!isAllEnabled(context) || packageName.isBlank() || packageName == context.packageName) {
            return false
        }
        val excludedSystemPackages = setOf(
            "com.android.systemui",
            "com.android.settings",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.google.android.packageinstaller",
            "com.android.launcher3",
            "com.google.android.apps.nexuslauncher",
            "com.sec.android.app.launcher",
            "com.google.android.inputmethod.latin",
            "com.samsung.android.honeyboard",
            "com.touchtype.swiftkey",
            "com.microsoft.swiftkey"
        )
        if (packageName in excludedSystemPackages) return false
        if (packageName in Habit.bankApps) return false
        val normalized = packageName.lowercase()
        if (normalized.contains("vneid") || normalized.contains("vnid")) return false
        return true
    }

    /** API tương thích với các màn hình/phiên bản cũ; bật một package đồng nghĩa bật chế độ chung. */
    fun setEnabled(context: Context, packageName: String, enabled: Boolean) {
        require(packageName in supported) { "Unsupported chat application" }
        setAllEnabled(context, enabled)
    }

    fun setAllEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(ENABLED_ALL, enabled).apply()
        ChatAccessibilityService.refreshPackageFilter(context)
    }

    fun isAllEnabled(context: Context): Boolean =
        prefs(context).getBoolean(ENABLED_ALL, false)

    fun enabledPackages(context: Context): Set<String> =
        if (isAllEnabled(context)) supported else emptySet()

    fun hasExplainedConsent(context: Context, packageName: String = ""): Boolean =
        prefs(context).getBoolean(EXPLAINED_ALL, false)

    fun setExplainedConsent(context: Context, packageName: String, accepted: Boolean) {
        prefs(context).edit().putBoolean(EXPLAINED_ALL, accepted).apply()
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * Stores only opaque event metadata and the user's response. No message text, contact,
     * screenshot, or transcript is persisted. "Incorrect" is always PENDING_RECHECK.
     */
    fun recordFeedback(
        context: Context,
        eventId: String,
        predictedCategory: String,
        confidenceBand: String,
        userSaysCorrect: Boolean,
        modelVersion: String = "on-device-current"
    ) {
        val p = prefs(context)
        val old = runCatching { JSONArray(p.getString("review_queue", "[]")) }
            .getOrElse { JSONArray() }
        val record = JSONObject()
            .put("event_id", eventId.take(80))
            .put("model_version", modelVersion.take(80))
            .put("predicted_category", predictedCategory.take(100))
            .put("confidence_band", confidenceBand.take(30))
            .put("user_feedback", if (userSaysCorrect) "CORRECT" else "INCORRECT")
            .put("review_state", if (userSaysCorrect) "USER_CONFIRMED_UNVERIFIED" else "PENDING_RECHECK")
            .put("created_at", System.currentTimeMillis())
        val next = JSONArray().put(record)
        for (i in 0 until minOf(old.length(), 199)) {
            val existing = old.optJSONObject(i) ?: continue
            if (existing.optString("event_id") != eventId) next.put(existing)
        }
        p.edit().putString("review_queue", next.toString()).apply()
    }

    fun newEventId(): String = UUID.randomUUID().toString()
}
