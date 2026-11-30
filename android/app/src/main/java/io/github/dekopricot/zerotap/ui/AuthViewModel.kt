package io.github.dekopricot.zerotap.ui

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.dekopricot.zerotap.auth.AuthState
import io.github.dekopricot.zerotap.auth.CredentialClient
import io.github.dekopricot.zerotap.auth.SignInCoordinator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class AuthViewModel(private val coordinator: SignInCoordinator) : ViewModel() {
    private val _state = MutableStateFlow<AuthState>(AuthState.Loading)
    val state: StateFlow<AuthState> = _state.asStateFlow()

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    private var started = false

    val googleConfigured get() = coordinator.googleWebClientId != null

    /** 起動時に 1 回だけ。画面回転では再実行しない。 */
    fun start(cc: CredentialClient) {
        if (started) return
        started = true
        run(cc) { coordinator.start(cc) }
        // 届かなかったログアウトのやり直しは裏で（起動を待たせない）。復元キーの用意はこれの後に行う
        // （やり直しでこの端末のキーがサーバ側で失効するので、その後に確かめて作り直す）。
        pendingLogoutJob = viewModelScope.launch {
            try {
                coordinator.retryPendingLogouts()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("AuthViewModel", "pending logout retry failed", e)
            }
        }
    }

    private var wentToBackground = false

    /** onStop から呼ぶ（画面回転は除く）。 */
    fun onBackground() { wentToBackground = true }

    /**
     * onStart から呼ぶ: 起動時の自動サインインが保留になっていて、その後いったん背景に回ったときだけ再試行する
     * （画面回転や、前面のまま中断されたケースで勝手に再実行しない）。
     */
    fun onForeground(cc: CredentialClient) {
        val s = _state.value
        val retry = wentToBackground && s is AuthState.SignedOut && s.retrySilently
        wentToBackground = false
        if (retry && s is AuthState.SignedOut) run(cc) {
            // 再試行でも資格情報が無かったときは、最初の理由（セッション切れ等）を表示し続ける
            when (val r = coordinator.start(cc)) {
                is AuthState.SignedOut -> if (r.message == null) r.copy(message = s.message) else r
                else -> r
            }
        }
    }

    fun signIn(cc: CredentialClient, email: String, password: String) =
        run(cc, after = { coordinator.offerPasswordSave(cc, it, email, password) }) { coordinator.signInWithPassword(email, password) }

    fun signUp(cc: CredentialClient, email: String, password: String) =
        run(cc, after = { coordinator.offerPasswordSave(cc, it, email, password) }) { coordinator.signUpWithPassword(email, password) }

    fun signInWithGoogle(cc: CredentialClient) = run(cc) { coordinator.signInWithGoogle(cc) }
    fun signOut(cc: CredentialClient) = run(cc) {
        // 復元キーの作成を止めてからサインアウトする（通信中の登録は止まらないことがあるが、続くログアウトでサーバ側も失効する）
        restoreJob?.cancelAndJoin()
        coordinator.signOut(cc)
    }

    private var restoreJob: Job? = null
    private var pendingLogoutJob: Job? = null

    /**
     * block の結果で画面を切り替えてから after（パスワード保存シート等）を実行し、
     * サインイン済みなら裏でこの端末の復元キーを用意する。
     */
    private fun run(cc: CredentialClient, after: (suspend (AuthState) -> Unit)? = null, block: suspend () -> AuthState) {
        if (_busy.value) return
        _busy.value = true
        viewModelScope.launch {
            try {
                val result = try {
                    block()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e("AuthViewModel", "unexpected error", e)
                    AuthState.SignedOut("予期しないエラーが発生しました（${e.javaClass.simpleName}）")
                }
                // 画面は先に切り替える。after（パスワード保存シート等）の間は busy のままにして、サインアウト等と競合させない。
                _state.value = result
                try {
                    after?.invoke(result)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("AuthViewModel", "post sign-in step failed", e)
                }
            } finally {
                _busy.value = false
            }
            // 復元キーの用意は UI を出さず時間がかかることもあるので、busy を解いてから裏で行う
            val result = _state.value
            if (result is AuthState.SignedIn && restoreJob?.isActive != true) {
                restoreJob = viewModelScope.launch {
                    try {
                        pendingLogoutJob?.join()
                        coordinator.ensureRestoreKey(cc, result)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w("AuthViewModel", "restore key step failed", e)
                    }
                }
            }
        }
    }
}
