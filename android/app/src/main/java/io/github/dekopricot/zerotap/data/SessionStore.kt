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
}

/** session.xml は data_extraction_rules.xml でバックアップ対象外にしている。 */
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

    private companion object { const val KEY = "session" }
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
