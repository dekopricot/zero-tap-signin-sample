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
        val foreground = ForegroundActivity().also(::registerActivityLifecycleCallbacks)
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
