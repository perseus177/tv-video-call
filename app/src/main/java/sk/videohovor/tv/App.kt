package sk.videohovor.tv

import android.app.Application
import android.os.Build

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        L10n.init(this)
        DiagLog.init(this)
        StallWatchdog.start()
        sk.videohovor.tv.config.ConfigStore.load(this)
        sk.videohovor.tv.call.CallManager.init(this)
        DiagLog.i("SYSTEM", "app_start", mapOf(
            "version" to BuildConfig.VERSION_NAME,
            "versionCode" to BuildConfig.VERSION_CODE,
            "model" to Build.MODEL,
            "device" to Build.DEVICE,
            "android" to Build.VERSION.RELEASE,
            "sdk" to Build.VERSION.SDK_INT,
            "build" to Build.DISPLAY,
        ))
    }
}
