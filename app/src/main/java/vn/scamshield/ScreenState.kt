package vn.scamshield

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import android.util.Log

/**
 * Tracks display interactivity for voice-alert policy.
 * Screen-off suppresses speech only; it does not disable scam detection or notifications.
 */
object ScreenState {
    @Volatile private var screenOn: Boolean = true
    private const val TAG = "ScamShieldScreen"

    fun isScreenOn(context: Context): Boolean {
        val power = context.applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val actual = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT_WATCH) power?.isInteractive
            else @Suppress("DEPRECATION") power?.isScreenOn
        }.getOrNull()
        if (actual != null) screenOn = actual
        return screenOn
    }

    fun register(context: Context) {
        val app = context.applicationContext
        val power = app.getSystemService(Context.POWER_SERVICE) as? PowerManager
        screenOn = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT_WATCH) power?.isInteractive
            else @Suppress("DEPRECATION") power?.isScreenOn
        }.getOrNull() ?: true

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        screenOn = false
                        Log.i(TAG, "Screen off: voice alerts suppressed")
                        VoiceAlerter.onScreenTurnedOff()
                    }
                    Intent.ACTION_SCREEN_ON -> {
                        screenOn = true
                        Log.i(TAG, "Screen on: voice alerts enabled")
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                app.registerReceiver(receiver, filter)
            }
        } catch (error: Exception) {
            Log.e(TAG, "Could not register screen-state receiver", error)
        }
    }
}
