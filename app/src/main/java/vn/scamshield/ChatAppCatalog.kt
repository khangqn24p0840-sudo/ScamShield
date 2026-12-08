package vn.scamshield

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import java.util.Locale

/** App found on the device that can be opened from the launcher. */
data class InstalledChatApp(
    val packageName: String,
    val label: String
)

/**
 * Discovers likely messaging/social apps from installed launcher apps.
 * Discovery is only a candidate filter: the user explicitly opts in once before
 * any notifications or visible screen text are monitored.
 */
object ChatAppCatalog {
    private val messagingHints = listOf(
        "whatsapp", "telegram", "signal", "viber", "wechat", "weixin",
        "line", "kakao", "discord", "skype", "slack", "teams",
        "message", "messaging", "chat", "zalo", "messenger", "orca",
        "instagram", "facebook", "snapchat", "imo", "threema",
        "element", "wire", "session", "sms", "tiktok"
    )

    fun installedLaunchableApps(context: Context): List<InstalledChatApp> {
        val pm = context.packageManager
        return runCatching {
            pm.getInstalledApplications(PackageManager.GET_META_DATA)
                .asSequence()
                .filter { it.packageName != context.packageName && it.enabled }
                .mapNotNull { info ->
                    if (runCatching { pm.getLaunchIntentForPackage(info.packageName) }.getOrNull() == null) {
                        return@mapNotNull null
                    }
                    val label = runCatching { pm.getApplicationLabel(info).toString() }
                        .getOrDefault(info.packageName)
                        .ifBlank { info.packageName }
                    InstalledChatApp(info.packageName, label)
                }
                .distinctBy { it.packageName }
                .sortedBy { it.label.lowercase(Locale.ROOT) }
                .toList()
        }.getOrDefault(emptyList())
    }

    private fun isMessagingSuggestion(
        context: Context,
        app: InstalledChatApp
    ): Boolean {
        val pm = context.packageManager
        val name = (app.packageName + " " + app.label).lowercase(Locale.ROOT)
        val hasMessagingHint = messagingHints.any { hint -> name.contains(hint) }
        val isSocialCategory = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                pm.getApplicationInfo(app.packageName, 0).category == ApplicationInfo.CATEGORY_SOCIAL
            }.getOrDefault(false)
        } else {
            false
        }
        return hasMessagingHint || isSocialCategory
    }

    fun discoverMessagingApps(
        context: Context,
        installedApps: List<InstalledChatApp> = installedLaunchableApps(context)
    ): List<InstalledChatApp> =
        installedApps.filter { isMessagingSuggestion(context, it) }

    /** Fast event-time check; avoids rescanning every installed app for every notification. */
    fun isMessagingCandidate(context: Context, packageName: String): Boolean {
        if (packageName.isBlank() || packageName == context.packageName) return false
        val pm = context.packageManager
        val app = runCatching {
            val info = pm.getApplicationInfo(packageName, 0)
            if (!info.enabled || pm.getLaunchIntentForPackage(packageName) == null) return false
            InstalledChatApp(packageName, pm.getApplicationLabel(info).toString())
        }.getOrNull() ?: return false
        return isMessagingSuggestion(context, app)
    }

    fun findLaunchableApp(context: Context, packageName: String): InstalledChatApp? {
        val pm = context.packageManager
        return runCatching {
            val info = pm.getApplicationInfo(packageName, 0)
            if (!info.enabled || pm.getLaunchIntentForPackage(packageName) == null) return null
            InstalledChatApp(
                packageName,
                pm.getApplicationLabel(info).toString().ifBlank { packageName }
            )
        }.getOrNull()
    }

    fun isLaunchable(context: Context, packageName: String): Boolean =
        findLaunchableApp(context, packageName) != null

    fun appLabel(context: Context, packageName: String): String? =
        runCatching {
            val info = context.packageManager.getApplicationInfo(packageName, 0)
            context.packageManager.getApplicationLabel(info).toString().ifBlank { packageName }
        }.getOrNull()
}
