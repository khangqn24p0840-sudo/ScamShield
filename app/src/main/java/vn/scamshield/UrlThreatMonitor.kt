package vn.scamshield

import android.content.Context

/**
 * Optional VirusTotal integration for links captured from visible chat text.
 * This setting is independent from Accessibility permission and conversation-AI consent.
 */
object UrlThreatMonitor {
    private const val ENABLED_KEY = "visible_chat_virustotal_opt_in"

    fun isEnabled(context: Context): Boolean = Store.flag(context, ENABLED_KEY)

    fun setEnabled(context: Context, enabled: Boolean) {
        Store.putFlag(context, ENABLED_KEY, enabled)
    }
}
