package io.github.dekopricot.zerotap.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.dekopricot.zerotap.BuildConfig
import io.github.dekopricot.zerotap.ZeroTapApp
import io.github.dekopricot.zerotap.auth.AuthState

class MainActivity : ComponentActivity() {
    private val vm: AuthViewModel by viewModels {
        object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                AuthViewModel((application as ZeroTapApp).coordinator) as T
        }
    }

    override fun onStart() {
        super.onStart()
        vm.onForeground((application as ZeroTapApp).credentialClient)
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) vm.onBackground()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val cc = (application as ZeroTapApp).credentialClient
        vm.start(cc)
        setContent {
            MaterialTheme {
                val state by vm.state.collectAsStateWithLifecycle()
                val busy by vm.busy.collectAsStateWithLifecycle()
                when (val s = state) {
                    AuthState.Loading -> LoadingScreen()
                    is AuthState.SignedOut -> SignInScreen(
                        message = s.message,
                        busy = busy,
                        googleConfigured = vm.googleConfigured,
                        showDebug = BuildConfig.DEBUG,
                        onSignIn = { e, p -> vm.signIn(cc, e, p) },
                        onSignUp = { e, p -> vm.signUp(cc, e, p) },
                        onGoogle = { vm.signInWithGoogle(cc) },
                    )
                    is AuthState.SignedIn -> HomeScreen(s, busy, onSignOut = { vm.signOut(cc) })
                }
            }
        }
    }
}
