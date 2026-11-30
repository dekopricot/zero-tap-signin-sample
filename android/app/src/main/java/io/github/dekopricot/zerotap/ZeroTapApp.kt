package io.github.dekopricot.zerotap

import android.app.Application
import io.github.dekopricot.zerotap.auth.AndroidCredentialClient
import io.github.dekopricot.zerotap.auth.CredentialClient
import io.github.dekopricot.zerotap.auth.SignInCoordinator
import io.github.dekopricot.zerotap.data.DeviceIdProvider
import io.github.dekopricot.zerotap.data.OkHttpAuthApi
import io.github.dekopricot.zerotap.data.ScenarioHolder
import io.github.dekopricot.zerotap.data.SharedPrefsSessionStore
import io.github.dekopricot.zerotap.ui.ForegroundActivity

/** 手動 DI。スタブ段階なので Hilt 等は入れない。 */
class ZeroTapApp : Application() {
    lateinit var coordinator: SignInCoordinator
        private set
    lateinit var credentialClient: CredentialClient
        private set

    override fun onCreate() {
        super.onCreate()
        // アプリ自身の Activity だけ（Credential Manager の補助 Activity は除く）
        // このクラス（マニフェストで参照するので難読化しても名前が変わらない）のパッケージを基準にする
        // （Class.packageName は API 31 から）
        val appPackage = javaClass.name.substringBeforeLast('.') + "."
        val foreground = ForegroundActivity { it.javaClass.name.startsWith(appPackage) }.also(::registerActivityLifecycleCallbacks)
        credentialClient = AndroidCredentialClient(this, foreground::get)
        val api = OkHttpAuthApi(BuildConfig.STUB_BASE_URL, scenario = { if (BuildConfig.DEBUG) ScenarioHolder.current else null })
        val deviceIds = DeviceIdProvider(this)
        coordinator = SignInCoordinator(
            api = api,
            sessionStore = SharedPrefsSessionStore(this),
            deviceId = deviceIds::get,
            googleWebClientId = BuildConfig.GOOGLE_WEB_CLIENT_ID,
            log = { android.util.Log.w("SignIn", it) },
        )
    }
}
