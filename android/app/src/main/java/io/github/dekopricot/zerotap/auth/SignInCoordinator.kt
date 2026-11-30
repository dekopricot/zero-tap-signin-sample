package io.github.dekopricot.zerotap.auth

import io.github.dekopricot.zerotap.data.ApiResult
import io.github.dekopricot.zerotap.data.AuthApi
import io.github.dekopricot.zerotap.data.CredentialKinds
import io.github.dekopricot.zerotap.data.ErrorCodes
import io.github.dekopricot.zerotap.data.PendingLogout
import io.github.dekopricot.zerotap.data.SessionResponse
import io.github.dekopricot.zerotap.data.SessionStore
import io.github.dekopricot.zerotap.data.StoredSession
import io.github.dekopricot.zerotap.data.UserDto
import kotlinx.coroutines.sync.withLock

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
 * 起動時: 保存済みセッション → なければ（または失効していれば）
 *        ① 復元キー（Restore Credentials。新端末・再インストール後に UI なしでサインイン）
 *        ② Credential Manager の自動選択（保存済みパスワード／認可済み Google アカウントの autoSelect）
 *        → どれも無ければサインイン画面。
 * サインインできたら [ensureRestoreKey] でこの端末の復元キーを作る。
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
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val pendingLogoutLock = kotlinx.coroutines.sync.Mutex()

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
        restoreSignIn(cc)?.let { return it }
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
            is CredentialResult.RestoreKey -> AuthState.SignedOut() // silentSignIn では返らない
        }
    }

    /**
     * 復元キーでのサインイン（UI なし）。null なら使えなかったので次の手段へ進む。
     * サーバが unknown_credential（失効・削除済み）を返したら端末のキーも消す。一時的な失敗では消さない。
     */
    private suspend fun restoreSignIn(cc: CredentialClient): AuthState? = try {
        tryRestoreSignIn(cc)
    } catch (e: kotlin.coroutines.cancellation.CancellationException) {
        throw e
    } catch (e: Exception) {
        // 復元キーの想定外の失敗（オプションの形式不正で GetRestoreCredentialOption が例外を投げる等）で、
        // 後ろの自動選択まで止めない
        log("restore: 想定外のエラー: $e")
        null
    }

    private suspend fun tryRestoreSignIn(cc: CredentialClient): AuthState? {
        val options = when (val o = api.authenticationOptions(CredentialKinds.RESTORE_KEY)) {
            is ApiResult.Success -> o.value
            else -> return null.also { log("restore: 認証オプションを取得できません: $o") }
        }
        val c = cc.getRestoreKey(options)
        if (c !is CredentialResult.RestoreKey) {
            if (c != CredentialResult.None) log("restore: 復元キーを取得できません: $c")
            return null
        }
        return when (val r = api.authenticationVerify(c.authenticationResponseJson, deviceId(), CredentialKinds.RESTORE_KEY)) {
            is ApiResult.Success -> signedIn(r.value)
            is ApiResult.Failure -> null.also {
                // unknown_credential（サーバで失効・削除済み）だけ端末のキーを消す。verification_failed はサーバの設定ミス
                // （証明書・rpId）でも起き、設定を直せば通るキーを消してしまうので残す。
                if (r.code == ErrorCodes.UNKNOWN_CREDENTIAL) {
                    cc.clearRestoreKey()
                    sessionStore.restoreKeyCreatedAt = null
                }
                log("restore: サーバで検証できません: ${r.code} ${r.message}")
            }
            is ApiResult.NetworkError -> null.also { log("restore: 通信エラー: ${r.cause}") }
        }
    }

    /**
     * サインイン済みなら、必要なときにこの端末の復元キーを作ってサーバに登録する。UI は出ない。
     * - このインストールで未作成、または消した後 → 作る
     * - 作ってから [RESTORE_KEY_REFRESH_MILLIS] 以上たった → 作り直す（端末側でキーが失われても気づけないため）
     * - それ以外 → サーバに確かめ、無ければ（TTL・全セッション失効等）作る
     * 失敗してもサインインには影響させない（次回起動時に再試行）。
     */
    suspend fun ensureRestoreKey(cc: CredentialClient, state: AuthState) {
        if (state !is AuthState.SignedIn) return
        val s = sessionStore.get() ?: return
        val createdAt = sessionStore.restoreKeyCreatedAt
        if (createdAt != null && now() - createdAt < RESTORE_KEY_REFRESH_MILLIS) {
            when (val st = api.restoreKeyRegistered(s.accessToken)) {
                is ApiResult.Success -> if (st.value) return
                else -> return log("restore: 登録状況を確認できません: $st")
            }
        }
        val id = deviceId()
        val options = when (val o = api.registrationOptions(s.accessToken, CredentialKinds.RESTORE_KEY, id)) {
            is ApiResult.Success -> o.value
            else -> return log("restore: 登録オプションを取得できません: $o")
        }
        val response = cc.createRestoreKey(options) ?: return log("restore: 復元キーを作成できませんでした")
        when (val r = api.registrationVerify(s.accessToken, CredentialKinds.RESTORE_KEY, id, response)) {
            is ApiResult.Success -> sessionStore.restoreKeyCreatedAt = now()
            else -> log("restore: 復元キーをサーバに登録できません: $r")
        }
    }

    /** 成功したら、画面を切り替えた後に [offerPasswordSave] を呼ぶ（保存シートで画面遷移を待たせない）。 */
    suspend fun signInWithPassword(email: String, password: String): AuthState {
        return passwordSignIn(email, password)
    }

    suspend fun signUpWithPassword(email: String, password: String): AuthState {
        return when (val r = api.passwordSignup(email, password, deviceId())) {
            is ApiResult.Success -> signedIn(r.value)
            is ApiResult.Failure -> AuthState.SignedOut(
                when (r.code) {
                    ErrorCodes.EMAIL_TAKEN -> "このメールアドレスは登録済みです"
                    else -> "登録できませんでした（${r.message}）"
                }
            )
            is ApiResult.NetworkError -> AuthState.SignedOut(NETWORK_ERROR)
        }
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
            is CredentialResult.Password, is CredentialResult.RestoreKey -> AuthState.SignedOut()
        }
    }

    suspend fun signOut(cc: CredentialClient): AuthState {
        sessionStore.get()?.let { s ->
            // 失敗してもローカルは消す。サーバ側の失効（この端末の復元キーを含む）は次回起動時にやり直す。
            if (api.logout(s.accessToken) !is ApiResult.Success) {
                pendingLogoutLock.withLock {
                    sessionStore.pendingLogouts = sessionStore.pendingLogouts.filter { it.refreshToken != s.refreshToken } + PendingLogout(s.user.id, s.refreshToken)
                }
            }
        }
        sessionStore.clear()
        cc.clearState()
        // 復元キーも消す。残すと次回起動で自動サインインしてしまう。
        cc.clearRestoreKey()
        sessionStore.restoreKeyCreatedAt = null
        return AuthState.SignedOut()
    }

    /**
     * 前回のサインアウトでサーバに届かなかったログアウトを refresh トークンでやり直す。届かなければ次回また試す。
     * 起動時に裏で呼ぶ（サインインを待たせない）。refresh トークンでのログアウトはそのセッションだけを破棄するので、
     * 後から同じ端末でサインインし直したセッションとは順序を気にしなくてよい
     * （この端末の復元キーは失効するが、次の [ensureRestoreKey] でサーバに確かめて作り直す）。
     */
    suspend fun retryPendingLogouts() {
        val pending = sessionStore.pendingLogouts
        if (pending.isEmpty()) return
        // 2xx は失効済み（該当なしも 204）。4xx もやり直しても変わらないので諦める。通信エラーと 5xx だけ残す。
        val done = pending.filter { p ->
            when (val r = api.logoutWithRefreshToken(p.refreshToken)) {
                is ApiResult.Success -> true
                is ApiResult.Failure -> r.status < 500
                is ApiResult.NetworkError -> false
            }
        }.map { it.refreshToken }.toSet()
        // 送っている間に追加されたもの（サインアウト）を消さないよう、終わったものだけ除く
        pendingLogoutLock.withLock { sessionStore.pendingLogouts = sessionStore.pendingLogouts.filter { it.refreshToken !in done } }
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
        /** 復元キーを作り直す間隔（端末側でキーが失われていても、この間隔で回復する）。 */
        const val RESTORE_KEY_REFRESH_MILLIS = 30L * 24 * 60 * 60 * 1000
        const val NETWORK_ERROR = "サーバに接続できません。通信環境を確認してください"
        const val OFFLINE = "オフラインです。保存済みの情報を表示しています"
        const val INVALID_PASSWORD = "メールアドレスまたはパスワードが違います"
        const val SAVED_PASSWORD_OUTDATED = "保存済みのパスワードでサインインできませんでした。パスワードを入力してください"
        const val SESSION_EXPIRED = "セッションの有効期限が切れました。もう一度サインインしてください"
    }
}
