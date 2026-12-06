package vn.scamshield

import android.app.Application
import app.rive.runtime.kotlin.core.Rive

/** Khởi tạo mô hình, giao diện và làm nóng TTS để cảnh báo đọc được ngay cả khi tiến trình được mở bởi broadcast. */
class ScamApp : Application() {
    override fun onCreate() {
        super.onCreate()
        TextModel.init(this)
        Rive.init(this)
        VoiceAlerter.warmUp(this)
    }
}
