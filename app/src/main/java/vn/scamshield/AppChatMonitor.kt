package vn.scamshield

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * One global opt-in for automatic monitoring of discovered messaging/social apps.
 * Conversation profiles are created automatically from notification thread metadata.
 */
object AppChatMonitor {
    private const val PREFS = "app_chat_monitor_v1"
    private const val CONFIGURED_APPS = "configured_apps"
    private const val AUTO_MONITOR_ENABLED = "auto_monitor_enabled"
    private const val AUTO_VIRUSTOTAL_ENABLED = "auto_virustotal_enabled"

    fun supportedPackages(context: Context): Set<String> =
        (ChatAppCatalog.discoverMessagingApps(context).map { it.packageName } +
            configuredPackages(context))
            .filterTo(linkedSetOf()) { ChatAppCatalog.isLaunchable(context, it) }

    fun configuredPackages(context: Context): Set<String> =
        prefs(context).getStringSet(CONFIGURED_APPS, emptySet()).orEmpty().toSet()

    fun addToCatalog(context: Context, packageName: String) {
        require(ChatAppCatalog.isLaunchable(context, packageName)) {
            "Application is not installed or does not have a launcher activity"
        }
        val current = configuredPackages(context).toMutableSet()
        current += packageName
        prefs(context).edit().putStringSet(CONFIGURED_APPS, current).apply()
        ChatAccessibilityService.refreshPackageFilter(context)
    }

    fun appLabel(context: Context, packageName: String): String? =
        ChatAppCatalog.appLabel(context, packageName)

    fun isAutoMonitoringEnabled(context: Context): Boolean =
        prefs(context).getBoolean(AUTO_MONITOR_ENABLED, false)

    fun setAutoMonitoringEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().apply {
            putBoolean(AUTO_MONITOR_ENABLED, enabled)
            if (!enabled) putBoolean(AUTO_VIRUSTOTAL_ENABLED, false)
        }.apply()
        ChatAccessibilityService.refreshPackageFilter(context)
    }

    fun isEnabled(context: Context, packageName: String): Boolean {
        if (!isAutoMonitoringEnabled(context)) return false
        return packageName in configuredPackages(context) ||
            ChatAppCatalog.isMessagingCandidate(context, packageName)
    }

    fun enabledPackages(context: Context): Set<String> =
        if (isAutoMonitoringEnabled(context)) supportedPackages(context) else emptySet()

    fun isAutoVirusTotalEnabled(context: Context): Boolean =
        prefs(context).getBoolean(AUTO_VIRUSTOTAL_ENABLED, false)

    /** VirusTotal checks are one opt-in covering detected messaging apps, separate from chat reading. */
    fun isVirusTotalLinkScanEnabled(context: Context, packageName: String): Boolean =
        isEnabled(context, packageName) && isAutoVirusTotalEnabled(context)

    fun setAutoVirusTotalEnabled(context: Context, enabled: Boolean) {
        require(!enabled || isAutoMonitoringEnabled(context)) {
            "Enable automatic chat monitoring before enabling link checks"
        }
        prefs(context).edit().putBoolean(AUTO_VIRUSTOTAL_ENABLED, enabled).apply()
    }

    /** Compatibility wrapper for older call sites; enabling opts into all detected apps. */
    fun setEnabled(context: Context, packageName: String, enabled: Boolean) {
        require(ChatAppCatalog.isLaunchable(context, packageName)) {
            "Unsupported or unavailable application"
        }
        addToCatalog(context, packageName)
        setAutoMonitoringEnabled(context, enabled)
    }

    fun setVirusTotalLinkScanEnabled(context: Context, packageName: String, enabled: Boolean) {
        require(ChatAppCatalog.isLaunchable(context, packageName)) {
            "Unsupported or unavailable application"
        }
        setAutoVirusTotalEnabled(context, enabled)
    }

    fun hasExplainedConsent(context: Context, packageName: String): Boolean =
        packageName.isNotBlank() && prefs(context).getBoolean("explained_$packageName", false)

    fun setExplainedConsent(context: Context, packageName: String, accepted: Boolean) {
        require(packageName.isNotBlank())
        prefs(context).edit().putBoolean("explained_$packageName", accepted).apply()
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
