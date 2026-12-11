package com.cctvlive.app

import android.app.Application
import android.util.Log
import com.cctvlive.app.data.ConfigRepository
import com.cctvlive.app.data.SettingsStore
import com.cctvlive.app.net.Http
import com.cctvlive.app.youtube.NewPipeDownloader
import org.conscrypt.Conscrypt
import org.schabi.newpipe.extractor.NewPipe
import java.security.Security

class App : Application() {
    lateinit var settingsStore: SettingsStore
        private set
    lateinit var configRepository: ConfigRepository
        private set

    override fun onCreate() {
        // 必须最先执行：把 Conscrypt 置为首选安全提供者，Android 5.0 才能握手 TLS 1.2/1.3 的现代站点。
        try {
            Security.insertProviderAt(Conscrypt.newProvider(), 1)
        } catch (t: Throwable) {
            Log.w("App", "Conscrypt unavailable, falling back to platform TLS", t)
        }
        super.onCreate()
        instance = this

        settingsStore = SettingsStore(this)
        Http.init(this, settingsStore.load())

        // NewPipe 必须在 Conscrypt 注册、OkHttp 就绪之后初始化
        try {
            NewPipe.init(NewPipeDownloader())
        } catch (t: Throwable) {
            Log.w("App", "NewPipe init failed", t)
        }

        configRepository = ConfigRepository(this, settingsStore)
    }

    companion object {
        lateinit var instance: App
            private set
    }
}
