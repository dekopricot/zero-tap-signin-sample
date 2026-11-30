package io.github.dekopricot.zerotap.auth

import io.github.dekopricot.zerotap.data.ApiResult
import io.github.dekopricot.zerotap.data.AuthApi
import io.github.dekopricot.zerotap.data.PendingLogout
import io.github.dekopricot.zerotap.data.SessionResponse
import io.github.dekopricot.zerotap.data.SessionStore
import io.github.dekopricot.zerotap.data.StoredSession
import io.github.dekopricot.zerotap.data.UserDto
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class SignInCoordinatorTest {
    private val user = UserDto("u1", "demo@example.com", "Demo")
    private fun session(method: String) = SessionResponse("at-$method", "rt-$method", 3600, user, method)

    private class MemStore : SessionStore {
        var s: StoredSession? = null
        override fun get() = s
        override fun save(session: StoredSession) { s = session }
        override fun clear() { s = null }
        override var pendingLogouts: List<PendingLogout> = emptyList()
        override var restoreKeyCreatedAt: Long? = null
    }

    private class FakeApi : AuthApi {
        val calls = mutableListOf<String>()
        var login: ApiResult<SessionResponse> = ApiResult.Failure(401, "invalid_credentials", "")
        var signup: ApiResult<SessionResponse> = ApiResult.Failure(409, "email_taken", "")
        var google: ApiResult<SessionResponse> = ApiResult.Failure(401, "invalid_id_token", "")
        var refresh: ApiResult<SessionResponse> = ApiResult.Failure(401, "session_expired", "")
        var me: ApiResult<UserDto> = ApiResult.Failure(401, "session_expired", "")
        var lastGoogle: Triple<String, String?, String>? = null
        var nonce: ApiResult<String> = ApiResult.Success("nonce-1", 200)
        override suspend fun googleNonce() = nonce.also { calls += "nonce" }
        override suspend fun passwordLogin(email: String, password: String, deviceId: String) = login.also { calls += "login:$email:$deviceId" }
        override suspend fun passwordSignup(email: String, password: String, deviceId: String) = signup.also { calls += "signup:$email" }
        override suspend fun google(idToken: String, nonce: String?, deviceId: String) = google.also { lastGoogle = Triple(idToken, nonce, deviceId); calls += "google" }
        override suspend fun refresh(refreshToken: String) = refresh.also { calls += "refresh:$refreshToken" }
        override suspend fun logout(accessToken: String): ApiResult<Unit> = logoutResult.also { calls += "logout:$accessToken" }
        override suspend fun me(accessToken: String) = me.also { calls += "me:$accessToken" }

        var regOptions: ApiResult<String> = ApiResult.Success("{\"challenge\":\"reg\"}", 200)
        var regVerify: ApiResult<Unit> = ApiResult.Success(Unit, 201)
        var authOptions: ApiResult<String> = ApiResult.Success("{\"challenge\":\"auth\"}", 200)
        var authVerify: ApiResult<SessionResponse> = ApiResult.Failure(404, "unknown_credential", "")
        override suspend fun registrationOptions(accessToken: String, kind: String, deviceId: String) =
            regOptions.also { calls += "regOptions:$kind:$deviceId" }
        override suspend fun registrationVerify(accessToken: String, kind: String, deviceId: String, registrationResponseJson: String) =
            regVerify.also { calls += "regVerify:$registrationResponseJson" }
        var registered: ApiResult<Boolean> = ApiResult.Success(false, 200)
        var logoutResult: ApiResult<Unit> = ApiResult.Success(Unit, 204)
        var logoutRt: ApiResult<Unit> = ApiResult.Success(Unit, 204)
        override suspend fun logoutWithRefreshToken(refreshToken: String) = logoutRt.also { calls += "logoutRt:$refreshToken" }
        override suspend fun restoreKeyRegistered(accessToken: String) = registered.also { calls += "restoreStatus" }
        override suspend fun authenticationOptions(kind: String?) = authOptions.also { calls += "authOptions:$kind" }
        override suspend fun authenticationVerify(authenticationResponseJson: String, deviceId: String, kind: String?) =
            authVerify.also { calls += "authVerify:$authenticationResponseJson:$deviceId" }
    }

    private class FakeCc(
        var silent: CredentialResult = CredentialResult.None,
        var button: CredentialResult = CredentialResult.Cancelled,
        var restore: CredentialResult = CredentialResult.None,
    ) : CredentialClient {
        var cleared = 0
        val saved = mutableListOf<Pair<String, String>>()
        var silentNonce: String? = null
        var silentClientId: String? = "unset"
        override suspend fun silentSignIn(nonce: String?, googleWebClientId: String?) = silent.also { silentNonce = nonce; silentClientId = googleWebClientId }
        override suspend fun signInWithGoogleButton(nonce: String, googleWebClientId: String) = button
        override suspend fun savePassword(id: String, password: String) { saved += id to password }
        override suspend fun clearState() { cleared++ }

        var created: String? = "reg-response"
        var restoreCleared = 0
        val createRequests = mutableListOf<String>()
        override suspend fun createRestoreKey(requestJson: String) = created.also { createRequests += requestJson }
        override suspend fun getRestoreKey(requestJson: String) = restore
        override suspend fun clearRestoreKey() { restoreCleared++ }
    }

    private val api = FakeApi()
    private val store = MemStore()
    private var clock = 1_000L
    private fun coordinator(clientId: String? = "web-client") =
        SignInCoordinator(api, store, deviceId = { "dev-1" }, googleWebClientId = clientId, now = { clock })

    @Test fun `no session and no credential shows sign-in screen silently`() = runTest {
        val s = coordinator().start(FakeCc())
        assertEquals(AuthState.SignedOut(null), s)
    }

    @Test fun `authorized google account signs in with zero taps and nonce is forwarded`() = runTest {
        api.google = ApiResult.Success(session("google"), 200)
        val cc = FakeCc(silent = CredentialResult.GoogleIdToken("id-token"))
        val s = coordinator().start(cc)
        assertTrue(s is AuthState.SignedIn)
        assertEquals("nonce-1", cc.silentNonce)
        assertEquals(Triple("id-token", "nonce-1", "dev-1"), api.lastGoogle)
        assertEquals("at-google", store.s?.accessToken)
    }

    @Test fun `saved password signs in silently without re-saving`() = runTest {
        api.login = ApiResult.Success(session("password"), 200)
        val cc = FakeCc(silent = CredentialResult.Password("demo@example.com", "password"))
        assertTrue(coordinator().start(cc) is AuthState.SignedIn)
        assertTrue(cc.saved.isEmpty())
        assertEquals(listOf("authOptions:restore_key", "nonce", "login:demo@example.com:dev-1"), api.calls)
    }

    @Test fun `google is not queried when client id is not configured`() = runTest {
        val cc = FakeCc()
        coordinator(clientId = "").start(cc)
        assertNull(cc.silentClientId)
    }

    @Test fun `stored session is resumed when me succeeds`() = runTest {
        store.s = StoredSession("at", "rt", user, "google")
        api.me = ApiResult.Success(user.copy(displayName = "New"), 200)
        val s = coordinator().start(FakeCc()) as AuthState.SignedIn
        assertEquals("New", s.user.displayName)
        assertEquals("google", s.method)
    }

    @Test fun `expired session is refreshed`() = runTest {
        store.s = StoredSession("at", "rt", user, "google")
        api.refresh = ApiResult.Success(session("google"), 200)
        assertTrue(coordinator().start(FakeCc()) is AuthState.SignedIn)
        assertEquals("rt-google", store.s?.refreshToken)
    }

    @Test fun `refresh rejection drops the session but keeps credential state and shows a message`() = runTest {
        store.s = StoredSession("at", "rt", user, "google")
        val cc = FakeCc()
        val s = coordinator().start(cc)
        assertEquals(AuthState.SignedOut(SignInCoordinator.SESSION_EXPIRED), s)
        assertNull(store.s)
        assertEquals(0, cc.cleared) // autoSelect を壊さない
    }

    @Test fun `refresh rejection falls back to zero-tap google sign-in`() = runTest {
        store.s = StoredSession("at", "rt", user, "google")
        api.google = ApiResult.Success(session("google"), 200)
        val s = coordinator().start(FakeCc(silent = CredentialResult.GoogleIdToken("fresh")))
        assertTrue(s is AuthState.SignedIn)
        assertEquals("at-google", store.s?.accessToken)
    }

    @Test fun `google is skipped in silent sign-in when the nonce cannot be fetched`() = runTest {
        api.nonce = ApiResult.NetworkError(IOException())
        val cc = FakeCc()
        coordinator().start(cc)
        assertNull(cc.silentClientId)
        assertNull(cc.silentNonce)
    }

    @Test fun `google button reports a network error when the nonce cannot be fetched`() = runTest {
        api.nonce = ApiResult.NetworkError(IOException())
        val s = coordinator().signInWithGoogle(FakeCc(button = CredentialResult.GoogleIdToken("t"))) as AuthState.SignedOut
        assertEquals(SignInCoordinator.NETWORK_ERROR, s.message)
    }

    @Test fun `server outage keeps the user signed in offline instead of signing out`() = runTest {
        store.s = StoredSession("at", "rt", user, "password")
        api.me = ApiResult.Failure(500, "server_error", "")
        val s = coordinator().start(FakeCc()) as AuthState.SignedIn
        assertTrue(s.notice!!.contains("server_error"))
        api.me = ApiResult.NetworkError(IOException())
        assertEquals(SignInCoordinator.OFFLINE, (coordinator().start(FakeCc()) as AuthState.SignedIn).notice)
        assertEquals("at", store.s?.accessToken)
    }

    @Test fun `manual password sign-in offers to save the password`() = runTest {
        api.login = ApiResult.Success(session("password"), 200)
        val cc = FakeCc()
        val c = coordinator()
        val s = c.signInWithPassword("demo@example.com", "password")
        assertTrue(s is AuthState.SignedIn)
        assertTrue(cc.saved.isEmpty()) // 画面遷移の前には保存シートを出さない
        c.offerPasswordSave(cc, s, "demo@example.com", "password")
        assertEquals(listOf("demo@example.com" to "password"), cc.saved)
        c.offerPasswordSave(cc, AuthState.SignedOut("x"), "a", "b")
        assertEquals(1, cc.saved.size)
    }

    @Test fun `wrong password shows a message`() = runTest {
        val s = coordinator().signInWithPassword("demo@example.com", "x") as AuthState.SignedOut
        assertEquals("メールアドレスまたはパスワードが違います", s.message)
    }

    @Test fun `google account with existing password user asks to link`() = runTest {
        api.google = ApiResult.Failure(409, "account_link_required", "")
        val s = coordinator().signInWithGoogle(FakeCc(button = CredentialResult.GoogleIdToken("t"))) as AuthState.SignedOut
        assertTrue(s.message!!.contains("パスワード"))
    }

    @Test fun `mock google is used when client id is not configured`() = runTest {
        api.google = ApiResult.Success(session("google"), 201)
        assertTrue(coordinator(clientId = null).signInWithGoogle(FakeCc()) is AuthState.SignedIn)
        assertEquals("mock:google-user@example.com", api.lastGoogle?.first)
        assertEquals("nonce-1", api.lastGoogle?.second)
    }

    @Test fun `devices without play services fall back to email sign-in`() = runTest {
        val s = coordinator().signInWithGoogle(FakeCc(button = CredentialResult.Unavailable)) as AuthState.SignedOut
        assertTrue(s.message!!.contains("メールアドレス"))
        assertEquals(AuthState.SignedOut(null), coordinator().start(FakeCc(silent = CredentialResult.Unavailable)))
    }

    @Test fun `startup without a foreground activity asks to retry and logs the reason`() = runTest {
        val logs = mutableListOf<String>()
        val c = SignInCoordinator(api, store, deviceId = { "dev-1" }, googleWebClientId = "web", log = { logs += it })
        assertEquals(AuthState.SignedOut(retrySilently = true), c.start(FakeCc(silent = CredentialResult.NoForegroundUi)))
        c.start(FakeCc(silent = CredentialResult.Error("boom")))
        assertTrue(logs.any { "boom" in it })
    }

    @Test fun `expired session plus background start keeps the retry flag`() = runTest {
        store.s = StoredSession("at", "rt", user, "google")
        val s = coordinator().start(FakeCc(silent = CredentialResult.NoForegroundUi)) as AuthState.SignedOut
        assertTrue(s.retrySilently)
        assertEquals(SignInCoordinator.SESSION_EXPIRED, s.message)
    }

    @Test fun `outdated saved password shows a dedicated message`() = runTest {
        val s = coordinator().start(FakeCc(silent = CredentialResult.Password("demo@example.com", "old")))
        assertEquals(AuthState.SignedOut(SignInCoordinator.SAVED_PASSWORD_OUTDATED), s)
    }

    @Test fun `saved password with server down shows the network error, not outdated`() = runTest {
        api.login = ApiResult.NetworkError(IOException())
        val s = coordinator().start(FakeCc(silent = CredentialResult.Password("demo@example.com", "pw")))
        assertEquals(AuthState.SignedOut(SignInCoordinator.NETWORK_ERROR), s)
    }

    @Test fun `interrupted silent sign-in is retried once`() = runTest {
        api.login = ApiResult.Success(session("password"), 200)
        val results = ArrayDeque(listOf(CredentialResult.Interrupted, CredentialResult.Password("demo@example.com", "pw")))
        val cc = object : CredentialClient by FakeCc() {
            override suspend fun silentSignIn(nonce: String?, googleWebClientId: String?) = results.removeFirst()
        }
        assertTrue(coordinator().start(cc) is AuthState.SignedIn)
    }

    @Test fun `twice interrupted silent sign-in is retried on foreground`() = runTest {
        assertEquals(AuthState.SignedOut(retrySilently = true), coordinator().start(FakeCc(silent = CredentialResult.Interrupted)))
    }

    @Test fun `interrupted google button asks to try again`() = runTest {
        val s = coordinator().signInWithGoogle(FakeCc(button = CredentialResult.Interrupted)) as AuthState.SignedOut
        assertTrue(s.message!!.contains("もう一度"))
    }

    @Test fun `sign out calls server, clears session and credential state`() = runTest {
        store.s = StoredSession("at", "rt", user, "google")
        val cc = FakeCc()
        assertEquals(AuthState.SignedOut(null), coordinator().signOut(cc))
        assertTrue("logout:at" in api.calls)
        assertNull(store.s)
        assertEquals(1, cc.cleared)
    }

    // ---- 復元キー（M5） ----

    @Test fun `restore key signs in with zero ui before auto-select`() = runTest {
        api.authVerify = ApiResult.Success(session("restore_key"), 200)
        val cc = FakeCc(restore = CredentialResult.RestoreKey("assertion"), silent = CredentialResult.GoogleIdToken("unused"))
        val s = coordinator().start(cc) as AuthState.SignedIn
        assertEquals("restore_key", s.method)
        assertEquals(listOf("authOptions:restore_key", "authVerify:assertion:dev-1"), api.calls)
        assertNull(cc.silentNonce) // 自動選択までは進まない
    }

    @Test fun `unknown restore key is deleted and auto-select continues`() = runTest {
        api.google = ApiResult.Success(session("google"), 200)
        val cc = FakeCc(restore = CredentialResult.RestoreKey("stale"), silent = CredentialResult.GoogleIdToken("id"))
        assertTrue(coordinator().start(cc) is AuthState.SignedIn)
        assertEquals(1, cc.restoreCleared)
    }

    @Test fun `temporary restore failure keeps the key`() = runTest {
        api.authVerify = ApiResult.Failure(503, "server_busy", "")
        val cc = FakeCc(restore = CredentialResult.RestoreKey("a"))
        assertEquals(AuthState.SignedOut(null), coordinator().start(cc))
        assertEquals(0, cc.restoreCleared)
    }

    @Test fun `restore key is created when the server has none for this device`() = runTest {
        api.login = ApiResult.Success(session("password"), 200)
        store.restoreKeyCreatedAt = 1_000L // 作成済みのつもりでもサーバに無ければ作る
        val c = coordinator()
        val cc = FakeCc()
        val s = c.signInWithPassword("demo@example.com", "pw")
        c.ensureRestoreKey(cc, s)
        assertEquals(listOf("{\"challenge\":\"reg\"}"), cc.createRequests)
        assertTrue(api.calls.containsAll(listOf("restoreStatus", "regOptions:restore_key:dev-1", "regVerify:reg-response")))
    }

    @Test fun `restore key is not recreated while the server has it`() = runTest {
        store.s = StoredSession("at", "rt", user, "password")
        store.restoreKeyCreatedAt = 1_000L
        api.registered = ApiResult.Success(true, 200)
        val cc = FakeCc()
        coordinator().ensureRestoreKey(cc, AuthState.SignedIn(user, "password"))
        assertTrue(cc.createRequests.isEmpty())
        // サーバ側で失効したら作り直す
        api.registered = ApiResult.Success(false, 200)
        coordinator().ensureRestoreKey(cc, AuthState.SignedIn(user, "password"))
        assertEquals(1, cc.createRequests.size)
    }

    @Test fun `restore key is recreated periodically in case the device lost it`() = runTest {
        store.s = StoredSession("at", "rt", user, "password")
        store.restoreKeyCreatedAt = 1_000L
        api.registered = ApiResult.Success(true, 200)
        val cc = FakeCc()
        clock = 1_000L + SignInCoordinator.RESTORE_KEY_REFRESH_MILLIS - 1
        coordinator().ensureRestoreKey(cc, AuthState.SignedIn(user, "password"))
        assertTrue(cc.createRequests.isEmpty())
        clock = 1_000L + SignInCoordinator.RESTORE_KEY_REFRESH_MILLIS
        coordinator().ensureRestoreKey(cc, AuthState.SignedIn(user, "password"))
        assertEquals(1, cc.createRequests.size)
        assertEquals(clock, store.restoreKeyCreatedAt)
    }

    @Test fun `restore key is left alone when the status cannot be checked`() = runTest {
        store.s = StoredSession("at", "rt", user, "password")
        store.restoreKeyCreatedAt = 1_000L
        api.registered = ApiResult.NetworkError(IOException())
        val cc = FakeCc()
        coordinator().ensureRestoreKey(cc, AuthState.SignedIn(user, "password"))
        assertTrue(cc.createRequests.isEmpty())
        coordinator().ensureRestoreKey(cc, AuthState.SignedOut())
        assertTrue(cc.createRequests.isEmpty())
    }

    @Test fun `sign-out deletes the restore key`() = runTest {
        store.s = StoredSession("at", "rt", user, "password")
        val cc = FakeCc()
        coordinator().signOut(cc)
        assertEquals(1, cc.restoreCleared)
        assertTrue(store.pendingLogouts.isEmpty())
    }

    @Test fun `offline sign-out is finished with the refresh token on next launch`() = runTest {
        store.s = StoredSession("at", "rt", user, "password")
        api.logoutResult = ApiResult.NetworkError(IOException())
        val c = coordinator()
        c.signOut(FakeCc())
        assertEquals(listOf(PendingLogout("u1", "rt")), store.pendingLogouts)

        // まだオフライン・5xx なら残す
        api.logoutRt = ApiResult.NetworkError(IOException())
        c.retryPendingLogouts()
        api.logoutRt = ApiResult.Failure(503, "server_busy", "")
        c.retryPendingLogouts()
        assertEquals(listOf(PendingLogout("u1", "rt")), store.pendingLogouts)

        // 届いたら消す（refresh はしない）
        api.logoutRt = ApiResult.Success(Unit, 204)
        api.calls.clear()
        c.retryPendingLogouts()
        assertTrue("logoutRt:rt" in api.calls)
        assertTrue(api.calls.none { it.startsWith("refresh") })
        assertTrue(store.pendingLogouts.isEmpty())
    }

    @Test fun `pending logouts of several users are all kept and retried`() = runTest {
        api.logoutResult = ApiResult.NetworkError(IOException())
        store.s = StoredSession("at-a", "rt-a", user.copy(id = "a"), "password")
        coordinator().signOut(FakeCc())
        store.s = StoredSession("at-b", "rt-b", user.copy(id = "b"), "password")
        coordinator().signOut(FakeCc())
        assertEquals(listOf(PendingLogout("a", "rt-a"), PendingLogout("b", "rt-b")), store.pendingLogouts)
        coordinator().retryPendingLogouts()
        assertTrue(api.calls.containsAll(listOf("logoutRt:rt-a", "logoutRt:rt-b")))
        assertTrue(store.pendingLogouts.isEmpty())
    }

    @Test fun `sign-in does not wait for pending logouts and same-user entries are all kept`() = runTest {
        api.logoutResult = ApiResult.NetworkError(IOException())
        store.s = StoredSession("at1", "rt1", user, "password")
        coordinator().signOut(FakeCc())
        store.s = StoredSession("at2", "rt2", user, "password")
        coordinator().signOut(FakeCc())
        assertEquals(listOf(PendingLogout("u1", "rt1"), PendingLogout("u1", "rt2")), store.pendingLogouts)
        api.calls.clear()
        api.login = ApiResult.Success(session("password"), 200)
        coordinator().signInWithPassword("demo@example.com", "pw")
        assertEquals(listOf("login:demo@example.com:dev-1"), api.calls)
    }

    @Test fun `restore key is recreated after sign-out even if the server still lists it`() = runTest {
        store.s = StoredSession("at", "rt", user, "password")
        api.logoutResult = ApiResult.NetworkError(IOException())
        val c = coordinator()
        val cc = FakeCc()
        c.signOut(cc)
        assertNull(store.restoreKeyCreatedAt)
        api.login = ApiResult.Success(session("password"), 200)
        api.registered = ApiResult.Success(true, 200)
        val s = c.signInWithPassword("demo@example.com", "pw")
        c.ensureRestoreKey(cc, s)
        assertEquals(1, cc.createRequests.size)
        assertEquals(1_000L, store.restoreKeyCreatedAt)
    }

    @Test fun `restore key failing verification is kept but unknown one is deleted`() = runTest {
        api.authVerify = ApiResult.Failure(400, "verification_failed", "origin")
        val cc = FakeCc(restore = CredentialResult.RestoreKey("a"))
        coordinator().start(cc)
        assertEquals(0, cc.restoreCleared)
    }

    @Test fun `unexpected restore error falls through to auto-select`() = runTest {
        api.google = ApiResult.Success(session("google"), 200)
        val cc = object : CredentialClient by FakeCc(silent = CredentialResult.GoogleIdToken("id")) {
            override suspend fun getRestoreKey(requestJson: String): CredentialResult = throw IllegalArgumentException("bad json")
        }
        assertTrue(coordinator().start(cc) is AuthState.SignedIn)
    }

    @Test fun `device without credential manager support falls back to the sign-in screen quietly`() = runTest {
        // 古い Play 開発者サービス・非 GMS 端末: 復元キーも自動選択も Unavailable → メール＋パスワード画面（メッセージなし）
        val cc = FakeCc(restore = CredentialResult.Unavailable, silent = CredentialResult.Unavailable)
        assertEquals(AuthState.SignedOut(null), coordinator().start(cc))
        assertEquals(0, cc.restoreCleared)
    }

    @Test fun `failed restore key creation keeps sign-in and is retried next time`() = runTest {
        store.s = StoredSession("at", "rt", user, "password")
        val cc = FakeCc().apply { created = null }
        coordinator().ensureRestoreKey(cc, AuthState.SignedIn(user, "password"))
        assertEquals(1, cc.createRequests.size)
        assertTrue(api.calls.none { it.startsWith("regVerify") })
        assertNull(store.restoreKeyCreatedAt)
        assertEquals("at", store.s?.accessToken) // サインインはそのまま
        assertEquals(0, cc.restoreCleared)
        cc.created = "ok"
        coordinator().ensureRestoreKey(cc, AuthState.SignedIn(user, "password"))
        assertEquals(clock, store.restoreKeyCreatedAt)
    }
}
