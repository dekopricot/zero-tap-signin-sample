package stub

enum class Mode { MOCK, VERIFY }

/** スタブの設定。すべて環境変数で上書きできる。 */
data class StubConfig(
    val mode: Mode = Mode.MOCK,
    val port: Int = 8080,
    /** WebAuthn の rpId。assetlinks.json を HTTPS で配信できるドメインにする。 */
    val rpId: String = "example.com",
    val rpName: String = "Zero-tap Stub",
    /** Android アプリのパッケージ名（assetlinks.json 用）。 */
    val androidPackageName: String = "com.example.zerotap",
    /** 署名証明書の SHA-256 フィンガープリント（AA:BB:... 形式、カンマ区切りで複数可）。 */
    val androidCertFingerprints: List<String> = emptyList(),
    /** Google の Web クライアント ID（ID トークンの aud）。verify モード（M3a で実装）で使う。mock では未使用。 */
    val googleWebClientId: String = "",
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
        fun fromEnv(env: Map<String, String> = System.getenv()): StubConfig {
            val d = StubConfig()
            return StubConfig(
                mode = env["STUB_MODE"]?.let { Mode.valueOf(it.uppercase()) } ?: d.mode,
                port = env["PORT"]?.toInt() ?: d.port,
                rpId = env["RP_ID"] ?: d.rpId,
                rpName = env["RP_NAME"] ?: d.rpName,
                androidPackageName = env["ANDROID_PACKAGE_NAME"] ?: d.androidPackageName,
                androidCertFingerprints = env["ANDROID_CERT_SHA256"]
                    ?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: d.androidCertFingerprints,
                googleWebClientId = env["GOOGLE_WEB_CLIENT_ID"] ?: d.googleWebClientId,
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
