package io.github.dekopricot.zerotap.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

/** サーバに届かなかったログアウト。userId は新しくサインインしたユーザーと同じかの判定に使う。 */
@Serializable
data class PendingLogout(val userId: String, val refreshToken: String)

@Serializable
data class StoredSession(
    val accessToken: String,
    val refreshToken: String,
    val user: UserDto,
    val signInMethod: String?,
)

interface SessionStore {
    fun get(): StoredSession?
    fun save(session: StoredSession)
    fun clear()

    /**
     * サーバに届かなかったログアウト。起動時に裏で refresh トークンでやり直し、
     * サーバ側でこの端末の復元キーを失効させる（クラウドバックアップに残ったキーで勝手にサインインさせない）。
     */
    var pendingLogouts: List<PendingLogout>

    /**
     * このインストールで最後に復元キーを作成・登録した時刻（epoch ミリ秒）。null なら未作成か、
     * 端末のキーを消した（サインアウト・unknown_credential）後。
     * null のとき、または古いとき（端末側でキーが失われていても気づけないため）は、サーバが「登録済み」と言っても作り直す。
     */
    var restoreKeyCreatedAt: Long?
}

/** session.xml はバックアップ対象外（Android 12 以上は data_extraction_rules.xml、11 以下は backup_rules.xml）。 */
class SharedPrefsSessionStore(context: Context) : SessionStore {
    private val prefs = context.getSharedPreferences("session", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    override fun get(): StoredSession? =
        prefs.getString(KEY, null)?.let { runCatching { json.decodeFromString<StoredSession>(it) }.getOrNull() }

    override fun save(session: StoredSession) {
        prefs.edit().putString(KEY, json.encodeToString(session)).apply()
    }

    override fun clear() {
        prefs.edit().remove(KEY).apply()
    }

    override var pendingLogouts: List<PendingLogout>
        get() = prefs.getString(PENDING_LOGOUT, null)?.let { runCatching { json.decodeFromString<List<PendingLogout>>(it) }.getOrNull() }.orEmpty()
        set(value) { prefs.edit().putString(PENDING_LOGOUT, json.encodeToString(value)).apply() }

    override var restoreKeyCreatedAt: Long?
        get() = prefs.getLong(RESTORE_KEY_CREATED_AT, -1).takeIf { it >= 0 }
        set(value) { prefs.edit().apply { if (value == null) remove(RESTORE_KEY_CREATED_AT) else putLong(RESTORE_KEY_CREATED_AT, value) }.apply() }

    private companion object {
        const val KEY = "session"
        const val PENDING_LOGOUT = "pending_logout"
        const val RESTORE_KEY_CREATED_AT = "restore_key_created_at"
    }
}

/**
 * インストールごとの ID。noBackupFilesDir に置くのでバックアップ・端末間転送されない
 * （新端末は必ず別の deviceId になり、サーバ側で端末単位の復元キー管理ができる）。
 */
class DeviceIdProvider(private val context: Context) {
    @Volatile private var cached: String? = null
    private val lock = Mutex()

    /** 初回だけファイル I/O（IO スレッド）。以降はメモリから。 */
    suspend fun get(): String = cached ?: lock.withLock {
        cached ?: withContext(Dispatchers.IO) {
            val f = File(context.noBackupFilesDir, "device_id")
            f.takeIf { it.exists() }?.readText()?.trim()?.takeIf { it.isNotEmpty() }
                ?: UUID.randomUUID().toString().also { f.writeText(it) }
        }.also { cached = it }
    }
}

/** デバッグ用: スタブの X-Stub-Scenario ヘッダ値。 */
object ScenarioHolder {
    @Volatile var current: String? = null
    val all = listOf("expired_session", "unknown_credential", "user_not_found", "account_link_required", "server_error", "slow")
}
