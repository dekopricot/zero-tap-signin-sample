package io.github.dekopricot.zerotap.auth

/** Credential Manager から取れた資格情報。 */
sealed interface CredentialResult {
    data class Password(val id: String, val password: String) : CredentialResult
    data class GoogleIdToken(val idToken: String) : CredentialResult
    /** 復元キーでのアサーション（WebAuthn の authenticationResponseJson）。 */
    data class RestoreKey(val authenticationResponseJson: String) : CredentialResult
    /** 該当する資格情報がない（NoCredentialException）。サインイン画面を出す。 */
    data object None : CredentialResult
    /** ユーザーがキャンセルした。 */
    data object Cancelled : CredentialResult
    /** Google Play 開発者サービスがない等で Credential Manager が使えない。 */
    data object Unavailable : CredentialResult
    /** 前面に Activity が無く UI を出せなかった（アプリが背景にいた）。前面に戻ったら再試行する。 */
    data object NoForegroundUi : CredentialResult
    /** 実行中に中断された（GetCredentialInterruptedException）。すぐに 1 回だけ再試行してよい。 */
    data object Interrupted : CredentialResult
    data class Error(val message: String) : CredentialResult
}

/**
 * Credential Manager の薄いラッパー。アプリで 1 つ持ち、呼び出し時点の前面 Activity を使う
 * （getCredential は Activity の Context が要り、画面回転で Activity が作り直されても古いものを使わないため）。
 * テストではフェイクに差し替える。
 */
interface CredentialClient {
    /**
     * 起動時の自動サインイン。保存済みパスワードと、認可済み Google アカウント（autoSelect）を 1 回で問い合わせる。
     * 条件を満たせばユーザー操作なしで返る。
     */
    suspend fun silentSignIn(nonce: String?, googleWebClientId: String?): CredentialResult

    /** 「Google でログイン」ボタン。アカウント選択 UI を出す。 */
    suspend fun signInWithGoogleButton(nonce: String, googleWebClientId: String): CredentialResult

    /** パスワードサインイン成功後に Google パスワードマネージャーへの保存を提案する。 */
    suspend fun savePassword(id: String, password: String)

    /** サインアウト時。autoSelect による再サインインのループを防ぐ。 */
    suspend fun clearState()

    /**
     * 復元キー（Restore Credentials）を作る。UI は出ない。requestJson はサーバの登録オプション。
     * 成功したら registrationResponseJson、作れなければ null（非対応端末等。サインイン自体は続ける）。
     */
    suspend fun createRestoreKey(requestJson: String): String?

    /**
     * 復元キーでのサインイン（UI なし）。新端末・再インストール後の初回起動で使う。
     * 結果は RestoreKey / None（キーなし）/ Unavailable / Error。
     */
    suspend fun getRestoreKey(requestJson: String): CredentialResult

    /** この端末の復元キーを消す（サインアウト時、サーバが unknown_credential を返したとき）。 */
    suspend fun clearRestoreKey()
}
