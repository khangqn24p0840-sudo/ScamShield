package vn.scamshield

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.widget.Toast

/** Notification action: explicit user tap is required before microphone capture starts. */
class VoipCallActionReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_START = "vn.scamshield.action.VOIP_LISTEN_START"
        const val EXTRA_PACKAGE = "voip_call_package"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_START) return
        val packageName = intent.getStringExtra(EXTRA_PACKAGE).orEmpty()
        if (!VoipCallMonitor.isCallApp(packageName) ||
            !AppChatMonitor.isEnabled(context, packageName)
        ) return

        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            val openApp = Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(EXTRA_PACKAGE, packageName)
            context.startActivity(openApp)
            return
        }

        VoipCallMonitor.onUserStartedListening(context, packageName)
        ListenService.startVoipCall(context, packageName)
        context.getSystemService(android.app.NotificationManager::class.java)
            .cancel(VoipCallMonitor.notificationId(packageName))
    }
}
