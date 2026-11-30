package io.github.dekopricot.zerotap.auth

import io.github.dekopricot.zerotap.data.ApiResult
import io.github.dekopricot.zerotap.data.AuthApi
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
        override suspend fun logout(accessToken: String): ApiResult<Unit> = ApiResult.Success(Unit, 204).also { calls += "logout:$accessToken" }
        override suspend fun me(accessToken: String) = me.also { calls += "me:$accessToken" }
    }

    private class FakeCc(
        var silent: CredentialResult = CredentialResult.None,
        var button: CredentialResult = CredentialResult.Cancelled,
    ) : CredentialClient {
        var cleared = 0
        val saved = mutableListOf<Pair<String, String>>()
        var silentNonce: String? = null
        var silentClientId: String? = "unset"
        override suspend fun silentSignIn(nonce: String?, googleWebClientId: String?) = silent.also { silentNonce = nonce; silentClientId = googleWebClientId }
        override suspend fun signInWithGoogleButton(nonce: String, googleWebClientId: String) = button
        override suspend fun savePassword(id: String, password: String) { saved += id to password }
        override suspend fun clearState() { cleared++ }
    }

    private val api = FakeApi()
    private val store = MemStore()
    private fun coordinator(clientId: String? = "web-client") =
        SignInCoordinator(api, store, deviceId = { "dev-1" }, googleWebClientId = clientId)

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
        assertEquals(listOf("nonce", "login:demo@example.com:dev-1"), api.calls)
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
}
