package vn.scamshield

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.TextView
import android.widget.Toast

/**
 * A tiny, user-triggered trampoline from the accessibility overlay.
 *
 * Android 14+ requires a visible Activity when creating a microphone foreground
 * service. This screen requests the runtime permissions on first use, starts the
 * one-call service while visible, then closes itself. It does not start listening
 * until the phone call reaches OFFHOOK.
 */
class CallListenQuickStartActivity : Activity() {

    companion object {
        private const val REQUEST_CALL_LISTEN_PERMISSIONS = 7401

        fun launch(context: Context) {
            val intent = Intent(context, CallListenQuickStartActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            context.startActivity(intent)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window?.setDimAmount(0.38f)
        setContentView(TextView(this).apply {
            text = "ScamShield đang chuẩn bị theo dõi một cuộc gọi. Micro chỉ bật khi cuộc gọi kết nối và tự dừng sau cuộc gọi."
            textSize = 15f
            setTextColor(0xFF18365F.toInt())
            setPadding(28, 24, 28, 24)
        })

        val missing = requiredPermissions().filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            startOneCallMonitor()
        } else {
            requestPermissions(missing.toTypedArray(), REQUEST_CALL_LISTEN_PERMISSIONS)
        }
    }

    private fun requiredPermissions(): List<String> = buildList {
        add(Manifest.permission.RECORD_AUDIO)
        add(Manifest.permission.READ_PHONE_STATE)
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_CALL_LISTEN_PERMISSIONS) return
        val allGranted = requiredPermissions().all {
            checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
        }
        if (allGranted) {
            startOneCallMonitor()
        } else {
            Toast.makeText(
                this,
                "Chưa đủ quyền micro/thông báo/trạng thái cuộc gọi nên ScamShield chưa bật nghe.",
                Toast.LENGTH_LONG
            ).show()
            finish()
        }
    }

    private fun startOneCallMonitor() {
        try {
            ListenService.armOneCallFromOverlay(this)
            Toast.makeText(
                this,
                "Đã bật theo dõi một cuộc gọi. Micro chỉ mở khi bạn bắt máy.",
                Toast.LENGTH_SHORT
            ).show()
        } catch (error: Exception) {
            ListenService.stopAll(this)
            Toast.makeText(
                this,
                "Android chưa cho phép bật theo dõi cuộc gọi: ${error.localizedMessage ?: "hãy mở ScamShield để kiểm tra quyền"}",
                Toast.LENGTH_LONG
            ).show()
        } finally {
            finish()
        }
    }
}
