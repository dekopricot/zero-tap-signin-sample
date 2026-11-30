package io.github.dekopricot.zerotap.auth

import io.github.dekopricot.zerotap.data.ApiResult
import io.github.dekopricot.zerotap.data.AuthApi
import io.github.dekopricot.zerotap.data.ErrorCodes
import io.github.dekopricot.zerotap.data.SessionResponse
import io.github.dekopricot.zerotap.data.SessionStore
import io.github.dekopricot.zerotap.data.StoredSession
import io.github.dekopricot.zerotap.data.UserDto

sealed interface AuthState {
    data object Loading : AuthState
    /**
     * message: 画面に出す理由（null なら何も出さない）。
     * retrySilently: 起動時の自動サインインがアプリが背景にいたせいで試せなかった。前面に戻ったら再試行する。
     */
    data class SignedOut(val message: String? = null, val retrySilently: Boolean = false) : AuthState
    /** notice: サーバに確認できず保存済みの情報で表示しているときの注意書き。 */
    data class SignedIn(val user: UserDto, val method: String?, val notice: String? = null) : AuthState
}

/**
 * サインインのフロー制御（docs/PLAN.md §2）。Android 依存を持たないので JVM の単体テストで検証できる。
 *
 * 起動時: 保存済みセッション → なければ（または失効していれば）Credential Manager で自動サインイン
 *        （保存済みパスワード／認可済み Google アカウントの autoSelect）→ それも無ければサインイン画面。
 * M5 で、自動サインインの前に Restore Credentials（復元キー）の試行を追加する。
 *
 * clearCredentialState は明示的なサインアウトのときだけ呼ぶ。セッション失効で呼ぶと autoSelect が
 * 無効になり、ゼロタップで再サインインできなくなるため。
 */
class SignInCoordinator(
    private val api: AuthApi,
    private val sessionStore: SessionStore,
    private val deviceId: suspend () -> String,
    googleWebClientId: String?,
    private val log: (String) -> Unit = {},
) {
    /** null なら Google 実サインインは無効（スタブ mock モード向けの mock Google を使う）。 */
    val googleWebClientId: String? = googleWebClientId?.takeIf { it.isNotBlank() }

    /** 起動時のサインイン。SignedOut(retrySilently = true) なら前面に戻ったときにもう一度呼ぶ。 */
    suspend fun start(cc: CredentialClient): AuthState {
        sessionStore.get()?.let { return resume(cc, it) }
        return silentSignIn(cc)
    }

    private suspend fun resume(cc: CredentialClient, s: StoredSession): AuthState =
        when (val me = api.me(s.accessToken)) {
            is ApiResult.Success -> {
                sessionStore.save(s.copy(user = me.value))
                AuthState.SignedIn(me.value, s.signInMethod)
            }
            is ApiResult.Failure ->
                if (me.status == 401) refreshOrSilent(cc, s) else AuthState.SignedIn(s.user, s.signInMethod, serverNotice(me))
            is ApiResult.NetworkError -> AuthState.SignedIn(s.user, s.signInMethod, OFFLINE)
        }

    private suspend fun refreshOrSilent(cc: CredentialClient, s: StoredSession): AuthState =
        when (val r = api.refresh(s.refreshToken)) {
            is ApiResult.Success -> signedIn(r.value)
            is ApiResult.NetworkError -> AuthState.SignedIn(s.user, s.signInMethod, OFFLINE)
            is ApiResult.Failure ->
                if (r.status == 401) {
                    // セッションだけ捨てて、ゼロタップでの再サインインを試す
                    sessionStore.clear()
                    when (val again = silentSignIn(cc)) {
                        is AuthState.SignedOut -> again.copy(message = again.message ?: SESSION_EXPIRED)
                        else -> again
                    }
                } else {
                    AuthState.SignedIn(s.user, s.signInMethod, serverNotice(r))
                }
        }

    /** ユーザー操作なしのサインイン。資格情報が無ければ静かにサインイン画面へ。 */
    private suspend fun silentSignIn(cc: CredentialClient): AuthState {
        // Google を問い合わせるならサーバ発行の nonce が要る。取れなければパスワードだけで試す。
        val nonce = googleWebClientId?.let {
            when (val n = api.googleNonce()) {
                is ApiResult.Success -> n.value
                else -> null.also { log("silent sign-in: nonce を取得できないので Google を除外します: $n") }
            }
        }
        val clientId = if (nonce != null) googleWebClientId else null
        var c = cc.silentSignIn(nonce, clientId)
        if (c == CredentialResult.Interrupted) {
            log("silent sign-in: 中断されたので 1 回だけ再試行します")
            c = cc.silentSignIn(nonce, clientId)
        }
        return when (c) {
            // 保存済みパスワードが古い（他端末で変更等）場合だけ専用の文言。通信・サーバエラーはそのまま出す。
            is CredentialResult.Password -> passwordSignIn(c.id, c.password, invalidMessage = SAVED_PASSWORD_OUTDATED)
            is CredentialResult.GoogleIdToken -> googleSignIn(c.idToken, nonce)
            CredentialResult.None, CredentialResult.Cancelled -> AuthState.SignedOut()
            CredentialResult.Unavailable -> AuthState.SignedOut().also { log("silent sign-in: Credential Manager を利用できません") }
            CredentialResult.NoForegroundUi -> AuthState.SignedOut(retrySilently = true).also { log("silent sign-in: 背景にいたため保留") }
            // 背景への移行と onStop の順序次第で Interrupted になることがあるので、前面復帰時にも再試行させる
            CredentialResult.Interrupted -> AuthState.SignedOut(retrySilently = true).also { log("silent sign-in: 再試行も中断されたので前面復帰時に再試行します") }
            is CredentialResult.Error -> AuthState.SignedOut().also { log("silent sign-in failed: ${c.message}") }
        }
    }

    /** 成功したら、画面を切り替えた後に [offerPasswordSave] を呼ぶ（保存シートで画面遷移を待たせない）。 */
    suspend fun signInWithPassword(email: String, password: String): AuthState = passwordSignIn(email, password)

    suspend fun signUpWithPassword(email: String, password: String): AuthState =
        when (val r = api.passwordSignup(email, password, deviceId())) {
            is ApiResult.Success -> signedIn(r.value)
            is ApiResult.Failure -> AuthState.SignedOut(
                when (r.code) {
                    ErrorCodes.EMAIL_TAKEN -> "このメールアドレスは登録済みです"
                    else -> "登録できませんでした（${r.message}）"
                }
            )
            is ApiResult.NetworkError -> AuthState.SignedOut(NETWORK_ERROR)
        }

    /** 「Google でログイン」ボタン。Web クライアント ID 未設定時はスタブ用の mock トークンを送る。 */
    suspend fun signInWithGoogle(cc: CredentialClient, mockEmail: String = "google-user@example.com"): AuthState {
        val nonce = when (val n = api.googleNonce()) {
            is ApiResult.Success -> n.value
            is ApiResult.Failure -> return AuthState.SignedOut("Google ログインを開始できません（${n.message}）")
            is ApiResult.NetworkError -> return AuthState.SignedOut(NETWORK_ERROR)
        }
        val clientId = googleWebClientId ?: return googleSignIn("mock:$mockEmail", nonce)
        return when (val c = cc.signInWithGoogleButton(nonce, clientId)) {
            is CredentialResult.GoogleIdToken -> googleSignIn(c.idToken, nonce)
            CredentialResult.Cancelled -> AuthState.SignedOut()
            CredentialResult.None -> AuthState.SignedOut("この端末に Google アカウントがありません")
            CredentialResult.Unavailable -> AuthState.SignedOut("この端末では Google ログインを利用できません。メールアドレスでサインインしてください")
            CredentialResult.NoForegroundUi, CredentialResult.Interrupted -> AuthState.SignedOut("Google ログインが中断されました。もう一度お試しください")
            is CredentialResult.Error -> AuthState.SignedOut("Google ログインに失敗しました（${c.message}）")
            is CredentialResult.Password -> AuthState.SignedOut()
        }
    }

    suspend fun signOut(cc: CredentialClient): AuthState {
        sessionStore.get()?.let { api.logout(it.accessToken) } // 失敗してもローカルは消す
        sessionStore.clear()
        cc.clearState()
        return AuthState.SignedOut()
    }

    /** 手入力のパスワードでサインインできたら Google パスワードマネージャーへの保存を提案する。 */
    suspend fun offerPasswordSave(cc: CredentialClient, state: AuthState, email: String, password: String) {
        if (state is AuthState.SignedIn) cc.savePassword(email, password)
    }

    private suspend fun passwordSignIn(email: String, password: String, invalidMessage: String = INVALID_PASSWORD): AuthState =
        when (val r = api.passwordLogin(email, password, deviceId())) {
            is ApiResult.Success -> signedIn(r.value)
            is ApiResult.Failure -> AuthState.SignedOut(
                when (r.code) {
                    ErrorCodes.INVALID_CREDENTIALS -> invalidMessage
                    else -> "サインインできませんでした（${r.message}）"
                }
            )
            is ApiResult.NetworkError -> AuthState.SignedOut(NETWORK_ERROR)
        }

    private suspend fun googleSignIn(idToken: String, nonce: String?): AuthState =
        when (val r = api.google(idToken, nonce, deviceId())) {
            is ApiResult.Success -> signedIn(r.value)
            is ApiResult.Failure -> AuthState.SignedOut(
                when (r.code) {
                    ErrorCodes.ACCOUNT_LINK_REQUIRED -> "このメールアドレスはパスワードで登録済みです。パスワードでサインインしてください"
                    ErrorCodes.USER_NOT_FOUND -> "この Google アカウントは未登録です"
                    else -> "Google ログインに失敗しました（${r.message}）"
                }
            )
            is ApiResult.NetworkError -> AuthState.SignedOut(NETWORK_ERROR)
        }

    private fun signedIn(r: SessionResponse): AuthState {
        sessionStore.save(StoredSession(r.accessToken, r.refreshToken, r.user, r.signInMethod))
        return AuthState.SignedIn(r.user, r.signInMethod)
    }

    private fun serverNotice(f: ApiResult.Failure) = "サーバに確認できません（${f.code}）。保存済みの情報を表示しています"

    companion object {
        const val NETWORK_ERROR = "サーバに接続できません。通信環境を確認してください"
        const val OFFLINE = "オフラインです。保存済みの情報を表示しています"
        const val INVALID_PASSWORD = "メールアドレスまたはパスワードが違います"
        const val SAVED_PASSWORD_OUTDATED = "保存済みのパスワードでサインインできませんでした。パスワードを入力してください"
        const val SESSION_EXPIRED = "セッションの有効期限が切れました。もう一度サインインしてください"
    }
}
