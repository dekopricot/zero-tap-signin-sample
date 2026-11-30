package stub

enum class Mode { MOCK, VERIFY }

/** スタブの設定。すべて環境変数で上書きできる。 */
data class StubConfig(
    /** 全体の既定モード。googleMode / webAuthnMode で個別に上書きできる。 */
    val mode: Mode = Mode.MOCK,
    /** Google ID トークンの検証モード（M3a で verify 実装済み）。 */
    val googleMode: Mode = mode,
    /** WebAuthn の検証モード（verify: webauthn4j で署名を検証。M3b）。 */
    val webAuthnMode: Mode = mode,
    val port: Int = 8080,
    /** WebAuthn の rpId。assetlinks.json を HTTPS で配信できるドメインにする。 */
    val rpId: String = "zero-tap-signin-check.web.app",
    val rpName: String = "Zero-tap Stub",
    /** Android アプリのパッケージ名（assetlinks.json 用）。 */
    val androidPackageName: String = "io.github.dekopricot.zerotap",
    /** 署名証明書の SHA-256 フィンガープリント（AA:BB:... 形式、カンマ区切りで複数可）。既定はリポジトリ同梱の app/debug.keystore。 */
    val androidCertFingerprints: List<String> = listOf(DEBUG_KEYSTORE_SHA256),
    /** Google の Web クライアント ID（ID トークンの aud）。google が verify モードのとき必須。 */
    val googleWebClientId: String = DEV_GOOGLE_WEB_CLIENT_ID,
    /** Google の公開鍵（JWKS）。 */
    val googleJwksUrl: String = "https://www.googleapis.com/oauth2/v3/certs",
    /** ID トークンの exp / iat の許容誤差。 */
    val googleClockSkewSeconds: Long = 60,
    /** 未登録の Google ユーザーを自動登録するか（false なら 404 user_not_found）。 */
    val googleAutoSignup: Boolean = true,
    val accessTokenTtlSeconds: Long = 3600,
    val refreshTokenTtlSeconds: Long = 30L * 24 * 3600,
    val challengeTtlSeconds: Long = 300,
    /** 復元キーの有効期限（日）。端末のアンインストールはサーバに通知されないため TTL で掃除する。 */
    val restoreKeyTtlDays: Long = 180,
    /** シナリオ slow の遅延。 */
    val slowDelayMillis: Long = 3000,
) {
    companion object {
        /** 開発用 OAuth クライアント（Web）。Android 側は同じプロジェクトの Android クライアント（debug.keystore の SHA-1）。 */
        const val DEV_GOOGLE_WEB_CLIENT_ID = "YOUR_WEB_CLIENT_ID.apps.googleusercontent.com"

        const val DEBUG_KEYSTORE_SHA256 =
            "B0:F7:E6:3C:F9:3F:0A:EB:96:AD:C7:7F:9B:A3:F5:53:79:3D:0C:D3:00:C4:2E:C5:59:17:B4:22:3C:72:4C:C7"

        /**
         * SHA-256 フィンガープリントを assetlinks.json の形式（大文字・コロン区切り）にそろえる。
         * `aabb...`（apksigner の出力）も受け付ける。形式が違えば起動時にエラーにする。
         */
        fun normalizeFingerprint(fp: String): String {
            val hex = fp.filter { it != ':' && !it.isWhitespace() }.uppercase()
            require(hex.length == 64 && hex.all { it in "0123456789ABCDEF" }) {
                "ANDROID_CERT_SHA256 は SHA-256（16 進 64 桁、コロン区切り可）で指定してください: $fp"
            }
            return hex.chunked(2).joinToString(":")
        }

        private fun mode(v: String?) = v?.let { Mode.valueOf(it.uppercase()) }

        fun fromEnv(env: Map<String, String> = System.getenv()): StubConfig {
            val d = StubConfig()
            val mode = mode(env["STUB_MODE"]) ?: d.mode
            return StubConfig(
                mode = mode,
                googleMode = mode(env["GOOGLE_MODE"]) ?: mode,
                webAuthnMode = mode(env["WEBAUTHN_MODE"]) ?: mode,
                port = env["PORT"]?.toInt() ?: d.port,
                rpId = env["RP_ID"] ?: d.rpId,
                rpName = env["RP_NAME"] ?: d.rpName,
                androidPackageName = env["ANDROID_PACKAGE_NAME"] ?: d.androidPackageName,
                androidCertFingerprints = env["ANDROID_CERT_SHA256"]
                    ?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.map(::normalizeFingerprint)
                    ?.also { require(it.isNotEmpty()) { "ANDROID_CERT_SHA256 が空です（未設定なら debug.keystore の値を使います）" } }
                    ?: d.androidCertFingerprints,
                googleWebClientId = env["GOOGLE_WEB_CLIENT_ID"] ?: d.googleWebClientId,
                googleJwksUrl = env["GOOGLE_JWKS_URL"] ?: d.googleJwksUrl,
                googleClockSkewSeconds = env["GOOGLE_CLOCK_SKEW_SECONDS"]?.toLong() ?: d.googleClockSkewSeconds,
                googleAutoSignup = env["GOOGLE_AUTO_SIGNUP"]?.toBooleanStrictOrNull() ?: d.googleAutoSignup,
                accessTokenTtlSeconds = env["ACCESS_TOKEN_TTL_SECONDS"]?.toLong() ?: d.accessTokenTtlSeconds,
                refreshTokenTtlSeconds = env["REFRESH_TOKEN_TTL_SECONDS"]?.toLong() ?: d.refreshTokenTtlSeconds,
                challengeTtlSeconds = env["CHALLENGE_TTL_SECONDS"]?.toLong() ?: d.challengeTtlSeconds,
                restoreKeyTtlDays = env["RESTORE_KEY_TTL_DAYS"]?.toLong() ?: d.restoreKeyTtlDays,
                slowDelayMillis = env["SLOW_DELAY_MILLIS"]?.toLong() ?: d.slowDelayMillis,
            )
        }
    }
}
