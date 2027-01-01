package vn.scamshield

import android.app.Application
import app.rive.runtime.kotlin.core.Rive

/** Khởi tạo sớm bộ phân loại logistic Kotlin cho tin nhắn, cuộc gọi và thông báo. */
class ScamApp : Application() {
    override fun onCreate() {
        super.onCreate()
        TextModel.init(this)
        SherpaModelManager.removeLegacySpeechModels(this)
        Rive.init(this)
        ScreenState.register(this)
        VoiceAlerter.warmUp(this)
    }
}
