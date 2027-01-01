package vn.scamshield

import android.Manifest
import android.app.AlertDialog
import android.os.Bundle
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

/**
 * A user-confirmed prompt for an incoming social-app call.
 * The notification listener does not start microphone capture.
 */
class SocialCallPromptActivity : ComponentActivity() {
    companion object {
        const val EXTRA_APP_NAME = "social_call_app_name"
        const val EXTRA_CALLER_NAME = "social_call_caller_name"
        const val EXTRA_CALL_KEY = "social_call_notification_key"
    }

    private val microphonePermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startManualAnalysis()
            else {
                Toast.makeText(
                    this,
                    "Cần quyền micro để phân tích lời thoại cuộc gọi.",
                    Toast.LENGTH_LONG
                ).show()
                finish()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return

        val appName = intent.getStringExtra(EXTRA_APP_NAME).orEmpty().ifBlank { "ứng dụng chat" }
        val callerName = intent.getStringExtra(EXTRA_CALLER_NAME).orEmpty()
        val callerLabel = callerName.takeIf { it.isNotBlank() }?.let { " từ $it" }.orEmpty()

        AlertDialog.Builder(this)
            .setTitle("Cuộc gọi đến$callerLabel")
            .setMessage(
                "ScamShield nhận được thông báo cuộc gọi từ $appName. Bạn có muốn bật micro để nhận dạng lời thoại và phân tích dấu hiệu lừa đảo trên thiết bị không? Micro chỉ hoạt động sau khi bạn chọn Bắt đầu."
            )
            .setPositiveButton("Bắt đầu phân tích") { _, _ -> requestMicrophoneAndStart() }
            .setNegativeButton("Bỏ qua") { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }

    private fun requestMicrophoneAndStart() {
        if (ListenService.isAutoCallModeEnabled(this)) {
            Toast.makeText(
                this,
                "Hãy tắt chế độ tự động nghe cuộc gọi SIM trước khi phân tích cuộc gọi mạng xã hội.",
                Toast.LENGTH_LONG
            ).show()
            finish()
            return
        }
        if (ListenService.running || ListenService.recognitionLoading) {
            Toast.makeText(
                this,
                "ScamShield đang có một phiên nghe hoặc đang nạp mô hình.",
                Toast.LENGTH_LONG
            ).show()
            finish()
            return
        }
        if (!SherpaModelManager.isInstalled(this)) {
            Toast.makeText(
                this,
                "Chưa cài mô hình Zipformer. Hãy mở mục Nghe cuộc gọi để tải mô hình trước.",
                Toast.LENGTH_LONG
            ).show()
            finish()
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            startManualAnalysis()
        } else {
            microphonePermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun startManualAnalysis() {
        if (ListenService.isAutoCallModeEnabled(this)) {
            Toast.makeText(
                this,
                "Hãy tắt chế độ tự động nghe cuộc gọi SIM trước khi bắt đầu.",
                Toast.LENGTH_LONG
            ).show()
            finish()
            return
        }
        try {
            ListenService.startManual(this)
            Toast.makeText(
                this,
                "Đang nạp Sherpa-ONNX. Micro sẽ bắt đầu sau khi mô hình sẵn sàng; hãy bật loa ngoài.",
                Toast.LENGTH_LONG
            ).show()
        } catch (error: Exception) {
            Toast.makeText(
                this,
                "Không thể bắt đầu phân tích: ${error.localizedMessage ?: "lỗi Android"}",
                Toast.LENGTH_LONG
            ).show()
        } finally {
            finish()
        }
    }
}
