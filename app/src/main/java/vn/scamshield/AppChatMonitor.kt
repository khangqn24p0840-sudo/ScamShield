package vn.scamshield

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Per-app opt-in preferences and a privacy-minimal false-positive review queue.
 * Feedback is never used as a training label or applied to the active model.
 */
object AppChatMonitor {
    private const val PREFS = "app_chat_monitor_v1"
    private val supported = setOf("com.zing.zalo", "com.facebook.orca")

    fun supportedPackages(): Set<String> = supported

    fun isEnabled(context: Context, packageName: String): Boolean =
        packageName in supported && prefs(context).getBoolean("enabled_$packageName", false)

    fun setEnabled(context: Context, packageName: String, enabled: Boolean) {
        require(packageName in supported) { "Unsupported chat application" }
        prefs(context).edit().apply {
            putBoolean("enabled_$packageName", enabled)
            if (!enabled) putBoolean("virustotal_url_scan_$packageName", false)
        }.apply()
        ChatAccessibilityService.refreshPackageFilter(context)
    }

    fun enabledPackages(context: Context): Set<String> =
        supported.filterTo(linkedSetOf()) { isEnabled(context, it) }

    /** VirusTotal URL checks are a separate per-app opt-in from local chat reading. */
    fun isVirusTotalLinkScanEnabled(context: Context, packageName: String): Boolean =
        isEnabled(context, packageName) &&
            prefs(context).getBoolean("virustotal_url_scan_$packageName", false)

    fun setVirusTotalLinkScanEnabled(context: Context, packageName: String, enabled: Boolean) {
        require(packageName in supported) { "Unsupported chat application" }
        require(!enabled || isEnabled(context, packageName)) {
            "Enable visible chat monitoring before enabling URL checks"
        }
        prefs(context).edit().putBoolean("virustotal_url_scan_$packageName", enabled).apply()
    }

    fun hasExplainedConsent(context: Context, packageName: String): Boolean =
        packageName in supported && prefs(context).getBoolean("explained_$packageName", false)

    fun setExplainedConsent(context: Context, packageName: String, accepted: Boolean) {
        require(packageName in supported)
        prefs(context).edit().putBoolean("explained_$packageName", accepted).apply()
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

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
