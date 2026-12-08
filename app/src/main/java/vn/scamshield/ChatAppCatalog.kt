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
 * Discovers likely messaging/social apps from the installed launcher apps.
 *
 * CATEGORY_SOCIAL is intentionally treated as a suggestion, not proof that an app
 * is a messenger. The user must explicitly enable each app before Accessibility
 * events or visible text are inspected.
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

    fun discoverMessagingApps(
        context: Context,
        installedApps: List<InstalledChatApp> = installedLaunchableApps(context)
    ): List<InstalledChatApp> {
        val pm = context.packageManager
        return installedApps.filter { app ->
            val name = (app.packageName + " " + app.label).lowercase(Locale.ROOT)
            val hasMessagingHint = messagingHints.any { hint -> name.contains(hint) }
            val isSocialCategory = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                runCatching {
                    pm.getApplicationInfo(app.packageName, 0).category == ApplicationInfo.CATEGORY_SOCIAL
                }.getOrDefault(false)
            } else {
                false
            }
            hasMessagingHint || isSocialCategory
        }
    }

    fun findLaunchableApp(context: Context, packageName: String): InstalledChatApp? =
        installedLaunchableApps(context).firstOrNull { it.packageName == packageName }

    fun isLaunchable(context: Context, packageName: String): Boolean {
        if (packageName.isBlank() || packageName == context.packageName) return false
        return runCatching {
            context.packageManager.getLaunchIntentForPackage(packageName) != null
        }.getOrDefault(false)
    }

    fun appLabel(context: Context, packageName: String): String? =
        findLaunchableApp(context, packageName)?.label
}
