package stub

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
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import kotlin.test.Test
import kotlin.test.assertEquals

/** WEBAUTHN_MODE=verify（webauthn4j）を、ソフトウェアの認証器で作った本物の署名で確かめる。 */
class WebAuthnVerifyTest {
    private val fp = StubConfig.DEBUG_KEYSTORE_SHA256
    private val config = StubConfig(webAuthnMode = Mode.VERIFY, googleMode = Mode.MOCK, androidCertFingerprints = listOf(fp))
    private val appOrigin = RealWebAuthnVerifier.androidOrigin(fp)

    /** Credential Manager（Google パスワードマネージャー）の代わり。P-256 / ES256、構成証明は none。 */
    private class SoftAuthenticator(val rpId: String) {
        private val keys = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val credentialId = B64.decode(B64.random(16))
        var signCount = 0
        var userHandle: String? = null

        private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)
        private fun flags(uv: Boolean, up: Boolean, at: Boolean) =
            ((if (up) 0x01 else 0) or (if (uv) 0x04 else 0) or 0x08 or 0x10 or (if (at) 0x40 else 0)).toByte()

        private fun authData(uv: Boolean, up: Boolean, attested: ByteArray?) = ByteArrayOutputStream().apply {
            write(sha256(rpId.toByteArray()))
            write(byteArrayOf(flags(uv, up, attested != null)))
            write(ByteBuffer.allocate(4).putInt(signCount).array())
            attested?.let { write(it) }
        }.toByteArray()

        private fun coord(v: BigInteger): ByteArray = v.toByteArray().let { b ->
            if (b.size == 32) b else if (b.size > 32) b.copyOfRange(b.size - 32, b.size) else ByteArray(32 - b.size) + b
        }

        private fun coseKey(): ByteArray {
            val w = (keys.public as ECPublicKey).w
            return byteArrayOf(0xA5.toByte(), 0x01, 0x02, 0x03, 0x26, 0x20, 0x01, 0x21, 0x58, 0x20) + coord(w.affineX) +
                byteArrayOf(0x22, 0x58, 0x20) + coord(w.affineY)
        }

        private fun cborText(s: String) = byteArrayOf((0x60 + s.length).toByte()) + s.toByteArray()
        private fun cborBytes(b: ByteArray) = when {
            b.size < 24 -> byteArrayOf((0x40 + b.size).toByte()) + b
            b.size < 256 -> byteArrayOf(0x58, b.size.toByte()) + b
            else -> byteArrayOf(0x59, (b.size shr 8).toByte(), b.size.toByte()) + b
        }

        private fun clientData(type: String, challenge: String, origin: String) =
            """{"type":"$type","challenge":"$challenge","origin":"$origin","crossOrigin":false}""".toByteArray()

        fun register(challenge: String, origin: String, uv: Boolean): String {
            val attested = ByteArray(16) + byteArrayOf(0, credentialId.size.toByte()) + credentialId + coseKey()
            val attObj = byteArrayOf(0xA3.toByte()) + cborText("fmt") + cborText("none") + cborText("attStmt") + byteArrayOf(0xA0.toByte()) +
                cborText("authData") + cborBytes(authData(uv, up = uv, attested = attested))
            val id = B64.encode(credentialId)
            return buildJsonObject {
                put("id", id); put("rawId", id); put("type", "public-key"); put("authenticatorAttachment", "platform")
                putJsonObject("response") {
                    put("clientDataJSON", B64.encode(clientData("webauthn.create", challenge, origin)))
                    put("attestationObject", B64.encode(attObj))
                    putJsonArray("transports") { add(kotlinx.serialization.json.JsonPrimitive("internal")) }
                }
                putJsonObject("clientExtensionResults") {}
            }.toString()
        }

        fun assert(challenge: String, origin: String, uv: Boolean, tamper: Boolean = false): String {
            signCount++
            val ad = authData(uv, up = uv, attested = null)
            val cd = clientData("webauthn.get", challenge, origin)
            val sig = Signature.getInstance("SHA256withECDSA").apply { initSign(keys.private); update(ad); update(sha256(cd)) }.sign()
            if (tamper) sig[sig.size - 1] = (sig[sig.size - 1].toInt() xor 1).toByte()
            val id = B64.encode(credentialId)
            return buildJsonObject {
                put("id", id); put("rawId", id); put("type", "public-key")
                putJsonObject("response") {
                    put("clientDataJSON", B64.encode(cd))
                    put("authenticatorData", B64.encode(ad))
                    put("signature", B64.encode(sig))
                    userHandle?.let { put("userHandle", it) }
                }
                putJsonObject("clientExtensionResults") {}
            }.toString()
        }
    }

    private fun stub(block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        application { module(config) }
        block()
    }

    private suspend fun ApplicationTestBuilder.postJson(path: String, body: String, token: String? = null): HttpResponse =
        client.post(path) {
            contentType(ContentType.Application.Json)
            setBody(body)
            token?.let { header("Authorization", "Bearer $it") }
        }

    private suspend fun HttpResponse.json(): JsonObject = lenientJson.parseToJsonElement(bodyAsText()).jsonObject
    private fun JsonObject.s(k: String) = this[k]!!.jsonPrimitive.content
    private suspend fun HttpResponse.code() = json()["error"]!!.jsonObject.s("code")
    private fun q(s: String) = lenientJson.encodeToString(kotlinx.serialization.json.JsonPrimitive(s))

    private suspend fun ApplicationTestBuilder.login(deviceId: String): String =
        postJson("/v1/auth/password/login", """{"email":"${Store.SEED_EMAIL}","password":"${Store.SEED_PASSWORD}","deviceId":"$deviceId"}""").json().s("accessToken")

    /** 登録まで済ませた認証器を返す。 */
    private suspend fun ApplicationTestBuilder.register(kind: String, uv: Boolean, deviceId: String = "dev-1", origin: String = appOrigin): Pair<SoftAuthenticator, HttpResponse> {
        val token = login(deviceId)
        val opts = postJson("/v1/webauthn/registration/options", """{"kind":"$kind","deviceId":"$deviceId"}""", token).json()
        val auth = SoftAuthenticator(opts["rp"]!!.jsonObject.s("id")).apply { userHandle = opts["user"]!!.jsonObject.s("id") }
        val res = postJson(
            "/v1/webauthn/registration/verify",
            """{"kind":"$kind","deviceId":"$deviceId","registrationResponseJson":${q(auth.register(opts.s("challenge"), origin, uv))}}""",
            token,
        )
        return auth to res
    }

    private suspend fun ApplicationTestBuilder.signIn(auth: SoftAuthenticator, kind: String, uv: Boolean, deviceId: String = "dev-2", origin: String = appOrigin, tamper: Boolean = false): HttpResponse {
        val challenge = postJson("/v1/webauthn/authentication/options", "{}").json().s("challenge")
        return postJson(
            "/v1/webauthn/authentication/verify",
            """{"kind":"$kind","deviceId":"$deviceId","authenticationResponseJson":${q(auth.assert(challenge, origin, uv, tamper))}}""",
        )
    }

    @Test fun `restore key without user verification registers and signs in`() = stub {
        val (auth, reg) = register("restore_key", uv = false)
        assertEquals(HttpStatusCode.Created, reg.status, reg.bodyAsText())
        val res = signIn(auth, "restore_key", uv = false)
        assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
        assertEquals("restore_key", res.json().s("signInMethod"))
        // 2 回目も通る（カウンタが進む）
        assertEquals(HttpStatusCode.OK, signIn(auth, "restore_key", uv = false).status)
    }

    @Test fun `passkey requires user verification`() = stub {
        val (_, noUv) = register("passkey", uv = false)
        assertEquals(HttpStatusCode.BadRequest, noUv.status)
        assertEquals("verification_failed", noUv.code())

        val (auth, reg) = register("passkey", uv = true)
        assertEquals(HttpStatusCode.Created, reg.status, reg.bodyAsText())
        assertEquals("verification_failed", signIn(auth, "passkey", uv = false).code())
        val ok = signIn(auth, "passkey", uv = true)
        assertEquals(HttpStatusCode.OK, ok.status, ok.bodyAsText())
        assertEquals("passkey", ok.json().s("signInMethod"))
    }

    @Test fun `bad signature, foreign origin and reused challenge are rejected`() = stub {
        val (auth, _) = register("restore_key", uv = false)
        assertEquals("verification_failed", signIn(auth, "restore_key", uv = false, tamper = true).code())
        assertEquals("verification_failed", signIn(auth, "restore_key", uv = false, origin = "android:apk-key-hash:AAAA").code())

        val (_, badOrigin) = register("restore_key", uv = false, deviceId = "dev-3", origin = "https://evil.example")
        assertEquals("verification_failed", badOrigin.code())

        // 同じ challenge の再利用（リプレイ）は 2 回目で弾く
        val challenge = postJson("/v1/webauthn/authentication/options", "{}").json().s("challenge")
        val body = """{"kind":"restore_key","deviceId":"dev-2","authenticationResponseJson":${q(auth.assert(challenge, appOrigin, uv = false))}}"""
        assertEquals(HttpStatusCode.OK, postJson("/v1/webauthn/authentication/verify", body).status)
        assertEquals("verification_failed", postJson("/v1/webauthn/authentication/verify", body).code())
    }

    @Test fun `web origin of the rp is also accepted`() = stub {
        val (auth, reg) = register("passkey", uv = true, origin = "https://${config.rpId}")
        assertEquals(HttpStatusCode.Created, reg.status, reg.bodyAsText())
        assertEquals(HttpStatusCode.OK, signIn(auth, "passkey", uv = true, origin = "https://${config.rpId}").status)
    }

    @Test fun `broken clientDataJSON is an invalid request`() = stub {
        val token = login("dev-1")
        val res = postJson(
            "/v1/webauthn/registration/verify",
            """{"kind":"restore_key","deviceId":"dev-1","registrationResponseJson":${q("""{"id":"x","response":{"clientDataJSON":"!!"}}""")}}""",
            token,
        )
        assertEquals("invalid_request", res.code())
        // 文字列でない値も 500 ではなく 400
        for (bad in listOf("""{"response":{"clientDataJSON":{}}}""", """{"id":{},"response":{"clientDataJSON":"e30"}}""")) {
            val r1 = postJson("/v1/webauthn/registration/verify", """{"kind":"restore_key","deviceId":"dev-1","registrationResponseJson":${q(bad)}}""", token)
            assertEquals(HttpStatusCode.BadRequest, r1.status, r1.bodyAsText())
            val r2 = postJson("/v1/webauthn/authentication/verify", """{"deviceId":"dev-1","authenticationResponseJson":${q(bad)}}""")
            assertEquals(HttpStatusCode.BadRequest, r2.status, r2.bodyAsText())
        }
    }

    @Test fun `android origin is derived from the certificate fingerprint`() {
        assertEquals(RealWebAuthnVerifier.androidOrigin(fp.replace(":", "").lowercase()), appOrigin)
        kotlin.test.assertFailsWith<IllegalArgumentException> { RealWebAuthnVerifier(config.copy(androidCertFingerprints = listOf("AA:BB"))) }
        assertEquals("android:apk-key-hash:sPfmPPk_CuuWrcd_m6P1U3k9DNMAxC7FWRe0IjxyTMc", appOrigin)
    }

    @Test fun `admin revoke makes restore keys unknown but keeps passkeys`() = stub {
        val (restore, _) = register("restore_key", uv = false)
        val (passkey, _) = register("passkey", uv = true, deviceId = "dev-9")
        assertEquals(HttpStatusCode.NoContent, postJson("/stub/admin/revoke-restore-keys", "").status)
        val gone = signIn(restore, "restore_key", uv = false)
        assertEquals(HttpStatusCode.NotFound, gone.status)
        assertEquals("unknown_credential", gone.code())
        assertEquals(HttpStatusCode.OK, signIn(passkey, "passkey", uv = true).status)
    }
}
