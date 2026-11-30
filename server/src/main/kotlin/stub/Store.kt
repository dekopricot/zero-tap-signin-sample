package stub

import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

object B64 {
    private val enc = Base64.getUrlEncoder().withoutPadding()
    private val dec = Base64.getUrlDecoder()
    private val rnd = SecureRandom()
    fun encode(bytes: ByteArray): String = enc.encodeToString(bytes)
    fun decode(s: String): ByteArray = dec.decode(s.trimEnd('='))
    fun random(n: Int = 32): String = encode(ByteArray(n).also(rnd::nextBytes))
}

data class User(
    val id: String,
    /** WebAuthn の user.id（Base64URL）。アサーションの userHandle と一致する。 */
    val userHandle: String,
    val email: String,
    val displayName: String,
    var passwordHash: String?,
    var googleSub: String?,
) {
    fun toDto() = UserDto(id, email, displayName, passwordHash != null, googleSub != null)
}

data class StoredCredential(
    val id: String,
    val userId: String,
    val kind: CredentialKind,
    val deviceId: String,
    /** 公開鍵などの検証用データ（verify モードの webauthn4j CredentialRecord）。mock では null。 */
    val record: Any?,
    var signCount: Long,
    val createdAt: Instant,
    var lastUsedAt: Instant?,
    /** 復元キーは利用のたびに延長する（スライディング TTL）。パスキーは null（無期限）。 */
    var expiresAt: Instant?,
)

data class Challenge(val value: String, val userId: String?, val purpose: String, val expiresAt: Instant)

data class Session(
    val accessToken: String,
    val refreshToken: String,
    val userId: String,
    val deviceId: String,
    val method: SignInMethod,
    val expiresAt: Instant,
    val refreshExpiresAt: Instant,
    /** 復元キー／パスキーでサインインした場合、その credential ID（refresh 後も引き継ぐ）。 */
    val credentialId: String? = null,
)

/** インメモリのストア。スタブ用途なので永続化しない（再起動で初期化）。 */
class Store(private val config: StubConfig) {
    val users = ConcurrentHashMap<String, User>()
    val credentials = ConcurrentHashMap<String, StoredCredential>()
    val challenges = ConcurrentHashMap<String, Challenge>()
    val sessions = ConcurrentHashMap<String, Session>()
    private val refreshIndex = ConcurrentHashMap<String, String>()
    /**
     * 発行したすべての refresh トークンの持ち主（ユーザー・端末）。期限切れ・回転後も残す。
     * オフライン中のサインアウトを後から refresh トークンでやり直すとき、セッションが既に無くても
     * その端末の復元キーを失効させられるようにする（スタブなので消さない。本番では保持期間を決める）。
     */
    private val refreshOwners = ConcurrentHashMap<String, Session>()
    val pushTokens = ConcurrentHashMap<String, String>()

    init { seed() }

    fun reset() {
        users.clear(); credentials.clear(); challenges.clear(); sessions.clear(); refreshIndex.clear(); refreshOwners.clear(); pushTokens.clear()
        seed()
    }

    private fun seed() {
        createUser(SEED_EMAIL, SEED_PASSWORD, "Demo User", id = "user-demo")
    }

    fun createUser(email: String, password: String?, displayName: String, googleSub: String? = null, id: String = "user-" + B64.random(9)): User {
        val u = User(id, B64.random(16), email.lowercase(), displayName, password?.let(::hash), googleSub)
        users[u.id] = u
        return u
    }

    fun findByEmail(email: String) = users.values.firstOrNull { it.email == email.lowercase() }
    fun findByGoogleSub(sub: String) = users.values.firstOrNull { it.googleSub == sub }
    fun findByUserHandle(handle: String) = users.values.firstOrNull { it.userHandle == handle }
    fun checkPassword(u: User, password: String) = u.passwordHash == hash(password)

    @Volatile private var lastChallengePurge = Instant.EPOCH

    fun newChallenge(userId: String?, purpose: String): Challenge {
        val now = Instant.now()
        // 期限切れの掃除は 30 秒に 1 回。未認証で発行できるので上限も設け、超えたら発行を断る。
        if (lastChallengePurge.plusSeconds(30).isBefore(now)) {
            lastChallengePurge = now
            challenges.values.removeIf { !it.expiresAt.isAfter(now) }
        }
        // 未認証で発行できる Google nonce と WebAuthn の challenge は上限を分ける（片方を溢れさせても、もう片方は使える）
        val isNonce = purpose == GOOGLE_NONCE
        fun count() = challenges.values.count { (it.purpose == GOOGLE_NONCE) == isNonce }
        if (count() >= MAX_CHALLENGES) {
            challenges.values.removeIf { !it.expiresAt.isAfter(now) }
            if (count() >= MAX_CHALLENGES) throw ApiException(503, "server_busy", "challenge の発行数が上限です。時間をおいて再試行してください")
        }
        val c = Challenge(B64.random(), userId, purpose, now.plusSeconds(config.challengeTtlSeconds))
        challenges[c.value] = c
        return c
    }

    /** 消費せずに有効か確認する（検証が一時的な理由で失敗したとき再試行できるように）。 */
    fun peekChallenge(value: String, purpose: String): Challenge? =
        challenges[value]?.takeIf { it.purpose == purpose && it.expiresAt.isAfter(Instant.now()) }

    /** 使い捨て。期限切れ・目的違いは null。 */
    fun consumeChallenge(value: String, purpose: String): Challenge? {
        val c = challenges.remove(value) ?: return null
        return if (c.purpose == purpose && c.expiresAt.isAfter(Instant.now())) c else null
    }

    fun issueSession(userId: String, deviceId: String, method: SignInMethod, credentialId: String? = null): Session {
        purgeExpiredSessions()
        val now = Instant.now()
        val s = Session(
            B64.random(), B64.random(), userId, deviceId, method,
            now.plusSeconds(config.accessTokenTtlSeconds), now.plusSeconds(config.refreshTokenTtlSeconds), credentialId,
        )
        sessions[s.accessToken] = s
        refreshIndex[s.refreshToken] = s.accessToken
        refreshOwners[s.refreshToken] = s
        return s
    }

    fun findSession(accessToken: String): Session? =
        sessions[accessToken]?.takeIf { it.expiresAt.isAfter(Instant.now()) }

    fun refresh(refreshToken: String): Session? {
        val old = refreshIndex.remove(refreshToken)?.let { sessions.remove(it) } ?: return null
        if (!old.refreshExpiresAt.isAfter(Instant.now())) return null
        touchRestoreKeys(old)
        return issueSession(old.userId, old.deviceId, old.method, old.credentialId)
    }

    /** refresh できるセッション数（アクセストークンが切れていても refresh 可能なものを含む）。 */
    fun refreshableSessionCount() = sessions.values.count { it.refreshExpiresAt.isAfter(Instant.now()) }
    fun accessValidSessionCount() = sessions.values.count { it.expiresAt.isAfter(Instant.now()) }

    private fun purgeExpiredSessions() {
        val now = Instant.now()
        sessions.values.filter { !it.refreshExpiresAt.isAfter(now) }.forEach {
            sessions.remove(it.accessToken); refreshIndex.remove(it.refreshToken)
        }
    }

    /**
     * 端末が使われている間はその端末の復元キーを延長する。復元キー自体でのサインインは
     * 機種変更・再インストール時にしか起きないため、通常利用（認証付き API・refresh）で延長しないと
     * 毎日使っていても作成から TTL 日で失効してしまう。
     */
    fun touchRestoreKeys(s: Session) {
        val now = Instant.now()
        val newExpiry = now.plus(config.restoreKeyTtlDays, ChronoUnit.DAYS)
        val keys = credentials.values.filter { it.userId == s.userId && it.kind == CredentialKind.RESTORE_KEY && it.isActive() }
        val own = keys.filter { it.deviceId == s.deviceId }
        // この端末のキーを延長する。まだ無い間だけ、このセッションを作った（別端末から移ってきた）キーを延長する。
        // この端末のキーができた後も延長し続けると、元の端末が使われなくなっても移ってきたキーが失効しない。
        (own.ifEmpty { keys.filter { it.id == s.credentialId } })
            .forEach { it.expiresAt = newExpiry; it.lastUsedAt = now }
    }

    /**
     * refresh トークンでのログアウト（オフライン中のサインアウトのやり直し）。そのセッションだけを破棄し
     * （同じ端末で後からサインインし直したセッションは残す）、その端末の復元キーを失効させる。
     * セッションが期限切れ・破棄済みでも、トークンの持ち主が分かれば復元キーは失効させる。
     * 新しいセッションで作り直したキーも消えるが、アプリはサーバに登録状況を確かめて作り直す。
     */
    @Synchronized
    fun revokeByRefreshToken(refreshToken: String) {
        val s = refreshOwners[refreshToken] ?: return
        refreshIndex.remove(refreshToken)?.let { sessions.remove(it) }
        revokeRestoreKeysOf(s)
        pushTokens.remove(pushKey(s.userId, s.deviceId))
    }

    /**
     * この端末の復元キーをサーバ側でも失効させる（アプリ側も clearRestoreKey で消す）。
     * この端末のキーがまだ無く、別端末から移ってきたキーでサインインしたセッションなら、そのキーも失効させる
     * （このセッションで延長してきたキー。残すとバックアップの写しで勝手にサインインできてしまう）。
     */
    private fun revokeRestoreKeysOf(s: Session) {
        val own = credentials.values.filter { it.userId == s.userId && it.deviceId == s.deviceId && it.kind == CredentialKind.RESTORE_KEY }
        if (own.isEmpty()) {
            s.credentialId?.let { id -> credentials[id]?.takeIf { it.kind == CredentialKind.RESTORE_KEY && it.userId == s.userId } }
                ?.let { credentials.remove(it.id) }
        } else {
            own.forEach { credentials.remove(it.id) }
        }
    }

    /** セッションが有効なときだけ保存する（ログアウトと同時に来た登録で、失効させたキーを復活させない）。 */
    @Synchronized
    fun saveCredentialIfSessionActive(c: StoredCredential, accessToken: String) {
        findSession(accessToken) ?: throw ApiException(401, "session_expired", "セッションが無効になりました")
        saveCredential(c)
    }

    @Synchronized
    fun revoke(s: Session) {
        // 同じユーザー・同じ端末のセッションはすべて破棄する
        sessions.values.filter { it.userId == s.userId && it.deviceId == s.deviceId }.forEach {
            sessions.remove(it.accessToken); refreshIndex.remove(it.refreshToken)
        }
        revokeRestoreKeysOf(s)
        pushTokens.remove(pushKey(s.userId, s.deviceId))
    }

    fun pushKey(userId: String, deviceId: String) = "$userId:$deviceId"

    /** 同じ端末の別ユーザー分は消す（端末を別ユーザーが使い始めたとき前のユーザーの通知が届かないように）。 */
    fun registerPushToken(userId: String, deviceId: String, token: String) {
        pushTokens.keys.removeIf { it.endsWith(":$deviceId") && it != pushKey(userId, deviceId) }
        pushTokens.values.removeIf { it == token }
        pushTokens[pushKey(userId, deviceId)] = token
    }

    fun credentialsOf(userId: String, kind: CredentialKind) =
        credentials.values.filter { it.userId == userId && it.kind == kind && it.isActive() }

    fun saveCredential(c: StoredCredential) {
        credentials.values.removeIf { !it.isActive() }
        credentials[c.id]?.let { existing ->
            if (existing.userId != c.userId || existing.kind != c.kind) {
                throw ApiException(409, "credential_conflict", "同じ ID のクレデンシャルが別のユーザーまたは種別で登録済みです")
            }
        }
        // 復元キーは端末ごとに 1 つ: 同じ端末の古い復元キーは置き換える（他端末分は保持）。
        // パスキーは同じ端末に複数（別のパスワードマネージャー等）ありうるので置き換えない。
        if (c.kind == CredentialKind.RESTORE_KEY) {
            credentials.values.removeIf { it.userId == c.userId && it.deviceId == c.deviceId && it.kind == CredentialKind.RESTORE_KEY && it.id != c.id }
        }
        credentials[c.id] = c
    }

    fun findCredential(id: String): StoredCredential? = credentials[id]?.takeIf { it.isActive() }

    private fun StoredCredential.isActive() = expiresAt.let { it == null || it.isAfter(Instant.now()) }

    companion object {
        /** 種類（Google nonce / それ以外）ごとの上限。スタブなのでクライアント単位の制限はしない。 */
        const val MAX_CHALLENGES = 10_000
        const val GOOGLE_NONCE = "google-nonce"
        const val SEED_EMAIL = "demo@example.com"
        const val SEED_PASSWORD = "password"
        private fun hash(p: String) = B64.encode(MessageDigest.getInstance("SHA-256").digest(p.toByteArray()))
    }
}
