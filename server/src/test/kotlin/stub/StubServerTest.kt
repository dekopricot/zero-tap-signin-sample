package stub

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class StubServerTest {
    private val config = StubConfig(slowDelayMillis = 10, androidCertFingerprints = listOf("AA:BB"))

    private fun stub(cfg: StubConfig = config, block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        application { module(cfg) }
        block()
    }

    private suspend fun ApplicationTestBuilder.postJson(path: String, body: String, token: String? = null, scenario: String? = null): HttpResponse =
        client.post(path) {
            contentType(ContentType.Application.Json)
            setBody(body)
            token?.let { header("Authorization", "Bearer $it") }
            scenario?.let { header(Scenario.HEADER, it) }
        }

    private suspend fun HttpResponse.json(): JsonObject = lenientJson.parseToJsonElement(bodyAsText()).jsonObject
    private fun JsonObject.s(k: String) = this[k]!!.jsonPrimitive.content
    private fun errorCode(o: JsonObject) = o["error"]!!.jsonObject.s("code")

    private suspend fun ApplicationTestBuilder.loginDemo(deviceId: String = "dev-1"): String =
        postJson("/v1/auth/password/login", """{"email":"${Store.SEED_EMAIL}","password":"${Store.SEED_PASSWORD}","deviceId":"$deviceId"}""").json().s("accessToken")

    /** Credential Manager が返す形に似せた WebAuthn 応答 JSON（署名は mock なので不要）。 */
    private fun fakeCredentialJson(id: String, challenge: String, userHandle: String? = null): String {
        val clientData = B64.encode("""{"type":"webauthn.get","challenge":"$challenge","origin":"android:apk-key-hash:xyz"}""".toByteArray())
        return buildJsonObject {
            put("id", id); put("rawId", id); put("type", "public-key")
            putJsonObject("response") {
                put("clientDataJSON", clientData)
                userHandle?.let { put("userHandle", it) }
            }
        }.toString()
    }

    private fun quoted(s: String) = lenientJson.encodeToString(kotlinx.serialization.json.JsonPrimitive(s))

    @Test fun `seeded user can log in with password and fetch me`() = stub {
        val token = loginDemo()
        val me = client.get("/v1/me") { header("Authorization", "Bearer $token") }
        assertEquals(HttpStatusCode.OK, me.status)
        assertEquals(Store.SEED_EMAIL, me.json().s("email"))
    }

    @Test fun `wrong password and duplicate signup are rejected`() = stub {
        val r1 = postJson("/v1/auth/password/login", """{"email":"${Store.SEED_EMAIL}","password":"nope","deviceId":"d"}""")
        assertEquals(HttpStatusCode.Unauthorized, r1.status)
        assertEquals("invalid_credentials", errorCode(r1.json()))
        val r2 = postJson("/v1/auth/password/signup", """{"email":"${Store.SEED_EMAIL}","password":"password123","deviceId":"d"}""")
        assertEquals(HttpStatusCode.Conflict, r2.status)
    }

    @Test fun `google sign-in creates user then signs in`() = stub {
        val first = postJson("/v1/auth/google", """{"idToken":"mock:alice@example.com","deviceId":"d"}""")
        assertEquals(HttpStatusCode.Created, first.status)
        val second = postJson("/v1/auth/google", """{"idToken":"mock:alice@example.com","deviceId":"d"}""")
        assertEquals(HttpStatusCode.OK, second.status)
        assertEquals("google", second.json().s("signInMethod"))
    }

    @Test fun `google sign-in with email of password user needs linking`() = stub {
        val r = postJson("/v1/auth/google", """{"idToken":"mock:${Store.SEED_EMAIL}","deviceId":"d"}""")
        assertEquals(HttpStatusCode.Conflict, r.status)
        assertEquals("account_link_required", errorCode(r.json()))
    }

    @Test fun `restore key round trip signs in silently and logout revokes it`() = stub {
        val token = loginDemo("dev-old")
        // 1. 作成オプション
        val opts = postJson("/v1/webauthn/registration/options", """{"kind":"restore_key","deviceId":"dev-old"}""", token).json()
        assertEquals("required", opts["authenticatorSelection"]!!.jsonObject.s("residentKey"))
        val userHandle = opts["user"]!!.jsonObject.s("id")
        assertTrue(!userHandle.contains('=') && !userHandle.contains('+'), "user.id はパディングなし Base64URL")
        // 2. 登録
        val reg = fakeCredentialJson("cred-restore-1", opts.s("challenge"))
        val saved = postJson("/v1/webauthn/registration/verify", """{"kind":"restore_key","deviceId":"dev-old","registrationResponseJson":${quoted(reg)}}""", token)
        assertEquals(HttpStatusCode.Created, saved.status)
        // 3. 新端末: 未認証で認証オプション → アサーション
        val authOpts = postJson("/v1/webauthn/authentication/options", "").json()
        assertEquals(0, authOpts["allowCredentials"]!!.jsonArray.size)
        val assertion = fakeCredentialJson("cred-restore-1", authOpts.s("challenge"), userHandle)
        val signIn = postJson("/v1/webauthn/authentication/verify", """{"authenticationResponseJson":${quoted(assertion)},"deviceId":"dev-new"}""")
        assertEquals(HttpStatusCode.OK, signIn.status)
        assertEquals("restore_key", signIn.json().s("signInMethod"))
        // 4. challenge は使い捨て
        val replay = postJson("/v1/webauthn/authentication/verify", """{"authenticationResponseJson":${quoted(assertion)},"deviceId":"dev-new"}""")
        assertEquals(HttpStatusCode.BadRequest, replay.status)
        // 5. 旧端末でサインアウトするとその端末の復元キーは失効
        assertEquals(HttpStatusCode.NoContent, postJson("/v1/auth/logout", "", token).status)
        val authOpts2 = postJson("/v1/webauthn/authentication/options", "").json()
        val after = postJson("/v1/webauthn/authentication/verify", """{"authenticationResponseJson":${quoted(fakeCredentialJson("cred-restore-1", authOpts2.s("challenge")))},"deviceId":"dev-new"}""")
        assertEquals(HttpStatusCode.NotFound, after.status)
        assertEquals("unknown_credential", errorCode(after.json()))
    }

    @Test fun `scenarios reproduce failures`() = stub {
        val token = loginDemo()
        val expired = client.get("/v1/me") { header("Authorization", "Bearer $token"); header(Scenario.HEADER, "expired_session") }
        assertEquals(HttpStatusCode.Unauthorized, expired.status)
        assertEquals("session_expired", errorCode(expired.json()))
        assertEquals(HttpStatusCode.InternalServerError, postJson("/v1/auth/google", """{"idToken":"mock:x@example.com","deviceId":"d"}""", scenario = "server_error").status)
        assertEquals(HttpStatusCode.NotFound, postJson("/v1/auth/google", """{"idToken":"mock:x@example.com","deviceId":"d"}""", scenario = "user_not_found").status)
        assertEquals(HttpStatusCode.NotFound, postJson("/v1/webauthn/authentication/verify", """{"authenticationResponseJson":"{}","deviceId":"d"}""", scenario = "unknown_credential").status)
        assertEquals(HttpStatusCode.OK, client.get("/v1/me") { header("Authorization", "Bearer $token"); header(Scenario.HEADER, "slow") }.status)
    }

    @Test fun `refresh rotates tokens and keeps sign-in method`() = stub {
        val login = postJson("/v1/auth/google", """{"idToken":"mock:bob@example.com","deviceId":"d"}""").json()
        val r = postJson("/v1/auth/refresh", """{"refreshToken":"${login.s("refreshToken")}"}""")
        assertEquals(HttpStatusCode.OK, r.status)
        assertEquals("google", r.json().s("signInMethod"))
        assertEquals(HttpStatusCode.Unauthorized, postJson("/v1/auth/refresh", """{"refreshToken":"${login.s("refreshToken")}"}""").status)
    }

    @Test fun `deviceId is required on sign-in`() = stub {
        val r = postJson("/v1/auth/password/login", """{"email":"${Store.SEED_EMAIL}","password":"${Store.SEED_PASSWORD}"}""")
        assertEquals(HttpStatusCode.BadRequest, r.status)
        assertEquals("invalid_request", errorCode(r.json()))
        assertEquals(HttpStatusCode.BadRequest, postJson("/v1/auth/password/login", """{"email":"${Store.SEED_EMAIL}","password":"${Store.SEED_PASSWORD}","deviceId":" "}""").status)
    }

    @Test fun `authorization header is parsed strictly but case-insensitively`() = stub {
        val token = loginDemo()
        assertEquals(HttpStatusCode.OK, client.get("/v1/me") { header("Authorization", "bearer $token") }.status)
        val bad = client.get("/v1/me") { header("Authorization", "Bearer ") }
        assertEquals("unauthorized", errorCode(bad.json()))
        val basic = client.get("/v1/me") { header("Authorization", "Basic $token") }
        assertEquals("unauthorized", errorCode(basic.json()))
    }

    private suspend fun ApplicationTestBuilder.registerRestoreKey(token: String, credId: String, deviceId: String): HttpResponse {
        val opts = postJson("/v1/webauthn/registration/options", """{"kind":"restore_key","deviceId":"$deviceId"}""", token).json()
        val reg = fakeCredentialJson(credId, opts.s("challenge"))
        return postJson("/v1/webauthn/registration/verify", """{"kind":"restore_key","deviceId":"$deviceId","registrationResponseJson":${quoted(reg)}}""", token)
    }

    @Test fun `credential id owned by another user cannot be overwritten`() = stub {
        assertEquals(HttpStatusCode.Created, registerRestoreKey(loginDemo("dev-a"), "shared-id", "dev-a").status)
        val other = postJson("/v1/auth/google", """{"idToken":"mock:carol@example.com","deviceId":"dev-b"}""").json().s("accessToken")
        val r = registerRestoreKey(other, "shared-id", "dev-b")
        assertEquals(HttpStatusCode.Conflict, r.status)
        assertEquals("credential_conflict", errorCode(r.json()))
    }

    @Test fun `restore key ttl slides on use and expires when unused`() {
        // TTL 0 日 = 作成直後に失効
        stub(config.copy(restoreKeyTtlDays = 0)) {
            registerRestoreKey(loginDemo("dev-x"), "cred-ttl", "dev-x")
            val ch = postJson("/v1/webauthn/authentication/options", "").json().s("challenge")
            val r = postJson("/v1/webauthn/authentication/verify", """{"authenticationResponseJson":${quoted(fakeCredentialJson("cred-ttl", ch))},"deviceId":"dev-y"}""")
            assertEquals(HttpStatusCode.NotFound, r.status)
        }
        // 通常 TTL: 利用で expiresAt が延長される
        stub {
            registerRestoreKey(loginDemo("dev-x"), "cred-ttl", "dev-x")
            val before = client.get("/stub/admin/state").json()["credentials"]!!.jsonArray[0].jsonObject.s("expiresAt")
            Thread.sleep(5)
            val ch = postJson("/v1/webauthn/authentication/options", "").json().s("challenge")
            assertEquals(HttpStatusCode.OK, postJson("/v1/webauthn/authentication/verify", """{"authenticationResponseJson":${quoted(fakeCredentialJson("cred-ttl", ch))},"deviceId":"dev-y"}""").status)
            val after = client.get("/stub/admin/state").json()["credentials"]!!.jsonArray[0].jsonObject.s("expiresAt")
            assertTrue(java.time.Instant.parse(after) > java.time.Instant.parse(before), "expiresAt は利用で延長される: $before -> $after")
        }
    }

    @Test fun `restore key is extended by normal use of the device`() = stub {
        val token = loginDemo("dev-x")
        registerRestoreKey(token, "cred-use", "dev-x")
        val before = client.get("/stub/admin/state").json()["credentials"]!!.jsonArray[0].jsonObject.s("expiresAt")
        Thread.sleep(5)
        client.get("/v1/me") { header("Authorization", "Bearer $token") }
        val after = client.get("/stub/admin/state").json()["credentials"]!!.jsonArray[0].jsonObject.s("expiresAt")
        assertTrue(java.time.Instant.parse(after) > java.time.Instant.parse(before), "認証付き API の利用で延長される: $before -> $after")
    }

    @Test fun `migrated restore key is extended only until the new device has its own`() = stub {
        registerRestoreKey(loginDemo("dev-old"), "rk-old", "dev-old")
        val expiry = { id: String -> suspend {
            client.get("/stub/admin/state").json()["credentials"]!!.jsonArray.map { it.jsonObject }.first { it.s("id") == id }.s("expiresAt")
        } }
        // 新端末が rk-old でサインイン
        val ch = postJson("/v1/webauthn/authentication/options", "").json().s("challenge")
        val newToken = postJson("/v1/webauthn/authentication/verify", """{"authenticationResponseJson":${quoted(fakeCredentialJson("rk-old", ch))},"deviceId":"dev-new"}""").json().s("accessToken")
        val t1 = expiry("rk-old")()
        Thread.sleep(5)
        client.get("/v1/me") { header("Authorization", "Bearer $newToken") }
        val t2 = expiry("rk-old")()
        assertTrue(java.time.Instant.parse(t2) > java.time.Instant.parse(t1), "自分のキーが無い間は延長: $t1 -> $t2")
        // 新端末が自分のキーを作った後は、移ってきたキーを延長しない
        registerRestoreKey(newToken, "rk-new", "dev-new")
        val t3 = expiry("rk-old")()
        Thread.sleep(5)
        client.get("/v1/me") { header("Authorization", "Bearer $newToken") }
        assertEquals(t3, expiry("rk-old")())
    }

    @Test fun `registration deviceId must match the session device`() = stub {
        val token = loginDemo("install-1")
        val r = postJson("/v1/webauthn/registration/options", """{"kind":"restore_key","deviceId":"install-2"}""", token)
        assertEquals(HttpStatusCode.BadRequest, r.status)
        assertEquals(HttpStatusCode.BadRequest, registerRestoreKeyRaw(token, "c1", optionsDevice = "install-1", verifyDevice = "install-2").status)
    }

    private suspend fun ApplicationTestBuilder.registerRestoreKeyRaw(token: String, credId: String, optionsDevice: String, verifyDevice: String, kind: String = "restore_key"): HttpResponse {
        val opts = postJson("/v1/webauthn/registration/options", """{"kind":"$kind","deviceId":"$optionsDevice"}""", token).json()
        val reg = fakeCredentialJson(credId, opts.s("challenge"))
        return postJson("/v1/webauthn/registration/verify", """{"kind":"$kind","deviceId":"$verifyDevice","registrationResponseJson":${quoted(reg)}}""", token)
    }

    @Test fun `two passkeys on the same device are both kept`() = stub {
        val token = loginDemo("dev-p")
        assertEquals(HttpStatusCode.Created, registerRestoreKeyRaw(token, "pk-1", "dev-p", "dev-p", kind = "passkey").status)
        assertEquals(HttpStatusCode.Created, registerRestoreKeyRaw(token, "pk-2", "dev-p", "dev-p", kind = "passkey").status)
        assertEquals(2, client.get("/stub/admin/state").json()["credentials"]!!.jsonArray.size)
        val opts = postJson("/v1/webauthn/registration/options", """{"kind":"passkey","deviceId":"dev-p"}""", token).json()
        assertEquals(2, opts["excludeCredentials"]!!.jsonArray.size)
    }

    @Test fun `restore key options exclude nothing and status reports this device's key`() = stub {
        val oldToken = loginDemo("dev-old")
        registerRestoreKey(oldToken, "rk-old", "dev-old")
        // 同じ端末でも除外しない（登録応答を受け取り損ねても作り直せる）
        val again = postJson("/v1/webauthn/registration/options", """{"kind":"restore_key","deviceId":"dev-old"}""", oldToken).json()
        assertEquals(0, again["excludeCredentials"]!!.jsonArray.size)
        val status = { t: String -> suspend { client.get("/v1/webauthn/restore-key") { header("Authorization", "Bearer $t") }.json()["registered"]!!.jsonPrimitive.content } }
        assertEquals("true", status(oldToken)())
        assertEquals("false", status(loginDemo("dev-new"))())
    }

    @Test fun `push token requires valid device and is removed on logout`() = stub {
        val token = loginDemo("dev-push")
        assertEquals(HttpStatusCode.BadRequest, postJson("/v1/devices/push-token", """{"deviceId":"","token":"t"}""", token).status)
        assertEquals(HttpStatusCode.NoContent, postJson("/v1/devices/push-token", """{"deviceId":"dev-push","token":"t"}""", token).status)
        assertEquals(1, client.get("/stub/admin/state").json()["pushTokens"]!!.jsonPrimitive.content.toInt())
        postJson("/v1/auth/logout", "", token)
        assertEquals(0, client.get("/stub/admin/state").json()["pushTokens"]!!.jsonPrimitive.content.toInt())
    }

    @Test fun `logout revokes all sessions of the device and push token moves with the device`() = stub {
        val s1 = loginDemo("dev-1"); val s2 = loginDemo("dev-1")
        postJson("/v1/auth/logout", "", s1)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/me") { header("Authorization", "Bearer $s2") }.status)
        val a = loginDemo("dev-2")
        postJson("/v1/devices/push-token", """{"deviceId":"dev-2","token":"T"}""", a)
        val b = postJson("/v1/auth/google", """{"idToken":"mock:erin@example.com","deviceId":"dev-2"}""").json().s("accessToken")
        postJson("/v1/devices/push-token", """{"deviceId":"dev-2","token":"T"}""", b)
        assertEquals(1, client.get("/stub/admin/state").json()["pushTokens"]!!.jsonPrimitive.content.toInt())
    }

    @Test fun `assertion kind must match the stored credential`() = stub {
        registerRestoreKey(loginDemo("dev-k"), "rk-k", "dev-k")
        val ch = postJson("/v1/webauthn/authentication/options", "").json().s("challenge")
        val r = postJson("/v1/webauthn/authentication/verify", """{"kind":"passkey","authenticationResponseJson":${quoted(fakeCredentialJson("rk-k", ch))},"deviceId":"d"}""")
        assertEquals(HttpStatusCode.BadRequest, r.status)
    }

    @Test fun `mock google sub ignores email case`() = stub {
        assertEquals(HttpStatusCode.Created, postJson("/v1/auth/google", """{"idToken":"mock:Dave@example.com","deviceId":"d"}""").status)
        assertEquals(HttpStatusCode.OK, postJson("/v1/auth/google", """{"idToken":"mock:dave@example.com","deviceId":"d"}""").status)
    }

    @Test fun `assetlinks lists package and fingerprints`() = stub {
        val body = client.get("/.well-known/assetlinks.json").bodyAsText()
        assertTrue(body.contains("get_login_creds") && body.contains("io.github.dekopricot.zerotap") && body.contains("AA:BB"))
    }

    @Test fun `fingerprints from env are normalized for assetlinks`() {
        val cfg = StubConfig.fromEnv(mapOf("ANDROID_CERT_SHA256" to StubConfig.DEBUG_KEYSTORE_SHA256.replace(":", "").lowercase()))
        assertEquals(listOf(StubConfig.DEBUG_KEYSTORE_SHA256), cfg.androidCertFingerprints)
        kotlin.test.assertFailsWith<IllegalArgumentException> { StubConfig.fromEnv(mapOf("ANDROID_CERT_SHA256" to "AA:BB")) }
    }

    @Test fun `logout by refresh token is idempotent and revokes the device restore key`() = stub {
        val login = postJson("/v1/auth/password/login", """{"email":"${Store.SEED_EMAIL}","password":"${Store.SEED_PASSWORD}","deviceId":"dev-r"}""").json()
        registerRestoreKey(login.s("accessToken"), "rk-r", "dev-r")
        val body = """{"refreshToken":"${login.s("refreshToken")}"}"""
        assertEquals(HttpStatusCode.NoContent, postJson("/v1/auth/logout", body).status)
        assertEquals(HttpStatusCode.NoContent, postJson("/v1/auth/logout", body).status) // 2 回目も 204
        assertEquals(0, client.get("/stub/admin/state").json()["credentials"]!!.jsonArray.size)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/me") { header("Authorization", "Bearer ${login.s("accessToken")}") }.status)
        assertEquals(HttpStatusCode.Unauthorized, postJson("/v1/auth/logout", "").status)
    }

    @Test fun `refresh token logout revokes only that session but the device restore key even after expiry`() = stub {
        val old = postJson("/v1/auth/password/login", """{"email":"${Store.SEED_EMAIL}","password":"${Store.SEED_PASSWORD}","deviceId":"dev-q"}""").json()
        registerRestoreKey(old.s("accessToken"), "rk-q", "dev-q")
        // 回転済み（＝古い）トークンでも持ち主は分かる
        val rotated = postJson("/v1/auth/refresh", """{"refreshToken":"${old.s("refreshToken")}"}""").json()
        val fresh = loginDemo("dev-q") // 同じ端末でサインインし直した新しいセッション
        assertEquals(HttpStatusCode.NoContent, postJson("/v1/auth/logout", """{"refreshToken":"${old.s("refreshToken")}"}""").status)
        assertEquals(0, client.get("/stub/admin/state").json()["credentials"]!!.jsonArray.size)
        assertEquals(HttpStatusCode.OK, client.get("/v1/me") { header("Authorization", "Bearer $fresh") }.status) // 新しいセッションは残る
        assertEquals(HttpStatusCode.OK, client.get("/v1/me") { header("Authorization", "Bearer ${rotated.s("accessToken")}") }.status)
    }

    @Test fun `logout on a device that used a migrated key revokes that key when it has none of its own`() = stub {
        registerRestoreKey(loginDemo("dev-a"), "rk-a", "dev-a")
        val ch = postJson("/v1/webauthn/authentication/options", "").json().s("challenge")
        val b = postJson("/v1/webauthn/authentication/verify", """{"authenticationResponseJson":${quoted(fakeCredentialJson("rk-a", ch))},"deviceId":"dev-b"}""").json()
        assertEquals(HttpStatusCode.NoContent, postJson("/v1/auth/logout", "", token = b.s("accessToken")).status)
        assertEquals(0, client.get("/stub/admin/state").json()["credentials"]!!.jsonArray.size)
    }

    @Test fun `malformed logout body is a bad request and empty fingerprint list is rejected`() = stub {
        assertEquals(HttpStatusCode.BadRequest, postJson("/v1/auth/logout", """{"refreshToken":123}""").status)
        assertEquals(HttpStatusCode.BadRequest, postJson("/v1/auth/logout", """{"refresh""").status)
        kotlin.test.assertFailsWith<IllegalArgumentException> { StubConfig.fromEnv(mapOf("ANDROID_CERT_SHA256" to " , ")) }
    }
}
