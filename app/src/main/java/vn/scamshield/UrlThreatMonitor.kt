package vn.scamshield

import android.content.Context
import org.json.JSONObject

/**
 * Optional VirusTotal integration for links captured from visible chat text
 * or submitted manually in the link-analysis screen.
 */
object UrlThreatMonitor {
    private const val ENABLED_KEY = "visible_chat_virustotal_opt_in"

    fun isEnabled(context: Context): Boolean = Store.flag(context, ENABLED_KEY)

    fun setEnabled(context: Context, enabled: Boolean) {
        Store.putFlag(context, ENABLED_KEY, enabled)
    }

    /** URL is sent only after the shared VirusTotal opt-in has been enabled. */
    fun scan(
        context: Context,
        url: String,
        onResult: (Int, JSONObject?) -> Unit
    ) {
        if (SensitiveDataRedactor.hasSensitiveUrlParameters(url)) {
            onResult(
                422,
                JSONObject().put(
                    "error",
                    "Không gửi URL tới VirusTotal vì tham số liên kết có thể chứa token đăng nhập hoặc dữ liệu cá nhân."
                )
            )
            return
        }
        Api.call(
            context,
            "POST",
            "/api/scan/url",
            JSONObject().put("url", url),
            onResult
        )
    }
}
