package stub

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jose.jwk.source.ImmutableJWKSet
import com.nimbusds.jose.proc.SecurityContext
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.time.Instant
import java.util.Date
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class GoogleVerifierTest {
    private val clientId = "web-client.apps.googleusercontent.com"
    private val key: RSAKey = RSAKeyGenerator(2048).keyID("k1").generate()
    private val otherKey: RSAKey = RSAKeyGenerator(2048).keyID("k1").generate()
    private val config = StubConfig(googleMode = Mode.VERIFY, googleWebClientId = clientId)
    private val verifier = RealGoogleIdTokenVerifier(config, ImmutableJWKSet<SecurityContext>(JWKSet(key.toPublicJWK())))

    private fun token(
        signWith: RSAKey = key,
        iss: String = "https://accounts.google.com",
        aud: String = clientId,
        exp: Instant = Instant.now().plusSeconds(3600),
        nonce: String? = "n-1",
        emailVerified: Boolean = true,
        email: String? = "Alice@Example.com",
    ): String {
        val claims = JWTClaimsSet.Builder()
            .issuer(iss).audience(aud).subject("google-sub-1")
            .issueTime(Date()).expirationTime(Date.from(exp))
            .apply { nonce?.let { claim("nonce", it) } }
            .apply { email?.let { claim("email", it) } }
            .claim("email_verified", emailVerified).claim("name", "Alice")
            .build()
        val jwt = SignedJWT(JWSHeader.Builder(JWSAlgorithm.RS256).keyID(signWith.keyID).type(JOSEObjectType.JWT).build(), claims)
        jwt.sign(RSASSASigner(signWith))
        return jwt.serialize()
    }

    private fun assertInvalid(t: String, nonce: String? = "n-1") {
        val e = assertFailsWith<ApiException> { verifier.verify(t, nonce) }
        assertEquals(401, e.status); assertEquals("invalid_id_token", e.code)
    }

    @Test fun `valid token is accepted and email is lowercased`() {
        val id = verifier.verify(token(), "n-1")
        assertEquals("google-sub-1", id.sub); assertEquals("alice@example.com", id.email)
    }

    @Test fun `both issuer spellings are accepted`() {
        verifier.verify(token(iss = "accounts.google.com"), "n-1")
    }

    @Test fun `forged signature is rejected`() = assertInvalid(token(signWith = otherKey))
    @Test fun `wrong issuer is rejected`() = assertInvalid(token(iss = "https://evil.example.com"))
    @Test fun `wrong audience is rejected`() = assertInvalid(token(aud = "other-client"))
    @Test fun `expired token is rejected`() = assertInvalid(token(exp = Instant.now().minusSeconds(3600)))
    @Test fun `nonce mismatch is rejected`() = assertInvalid(token(), nonce = "n-2")
    @Test fun `missing request nonce is rejected when token has one`() = assertInvalid(token(), nonce = null)
    @Test fun `unverified email is rejected`() = assertInvalid(token(emailVerified = false))
    @Test fun `missing email is rejected`() = assertInvalid(token(email = null))
    @Test fun `garbage is rejected`() = assertInvalid("not-a-jwt")

    @Test fun `token without nonce is rejected`() = assertInvalid(token(nonce = null), nonce = null)

    @Test fun `string email_verified is accepted and wrong claim type is a clean 401`() {
        val claims = JWTClaimsSet.Builder().issuer("https://accounts.google.com").audience(clientId).subject("s")
            .issueTime(Date()).expirationTime(Date.from(Instant.now().plusSeconds(600)))
            .claim("nonce", "n-1").claim("email", "a@example.com").claim("email_verified", "true").build()
        verifier.verify(sign(claims), "n-1")
        val bad = JWTClaimsSet.Builder(claims).claim("email", 123).build()
        assertInvalid(sign(bad))
    }

    @Test fun `jwks outage is a 503 not a token error`() {
        val down = RealGoogleIdTokenVerifier(config, jwkSource = { _, _ -> throw com.nimbusds.jose.KeySourceException("down") })
        val e = assertFailsWith<ApiException> { down.verify(token(), "n-1") }
        assertEquals(503, e.status)
    }

    private fun sign(claims: JWTClaimsSet, k: RSAKey = key): String =
        SignedJWT(JWSHeader.Builder(JWSAlgorithm.RS256).keyID(k.keyID).build(), claims).apply { sign(RSASSASigner(k)) }.serialize()

    @Test fun `endpoint uses one-time server nonces`() = testApplication {
        application { module(config, google = verifier) }
        suspend fun nonce(): String {
            val r = client.post("/v1/auth/google/nonce").bodyAsText()
            return lenientJson.parseToJsonElement(r).jsonObject["nonce"]!!.jsonPrimitive.content
        }
        suspend fun signIn(t: String, n: String?) = client.post("/v1/auth/google") {
            contentType(ContentType.Application.Json)
            setBody(if (n == null) """{"idToken":"$t","deviceId":"d"}""" else """{"idToken":"$t","nonce":"$n","deviceId":"d"}""")
        }
        val n1 = nonce()
        assertEquals(HttpStatusCode.Created, signIn(token(nonce = n1), n1).status)
        // 同じトークン・nonce の再送（リプレイ）は拒否
        assertEquals(HttpStatusCode.Unauthorized, signIn(token(nonce = n1), n1).status)
        // サーバが発行していない nonce は拒否
        assertEquals(HttpStatusCode.Unauthorized, signIn(token(nonce = "self-made"), "self-made").status)
        // verify モードでは nonce 必須
        assertEquals(HttpStatusCode.Unauthorized, signIn(token(nonce = null), null).status)
        val n2 = nonce()
        assertEquals(HttpStatusCode.OK, signIn(token(nonce = n2), n2).status)
        val n3 = nonce()
        assertEquals(HttpStatusCode.Unauthorized, signIn(token(signWith = otherKey, nonce = n3), n3).status)
    }

    @Test fun `nonce survives a temporary failure so the client can retry`() = testApplication {
        var down = true
        val flaky = RealGoogleIdTokenVerifier(config, jwkSource = { sel, ctx ->
            if (down) throw com.nimbusds.jose.KeySourceException("down") else sel.select(JWKSet(key.toPublicJWK()))
        })
        application { module(config, google = flaky) }
        val n = lenientJson.parseToJsonElement(client.post("/v1/auth/google/nonce").bodyAsText()).jsonObject["nonce"]!!.jsonPrimitive.content
        val body = """{"idToken":"${token(nonce = n)}","nonce":"$n","deviceId":"d"}"""
        assertEquals(HttpStatusCode.ServiceUnavailable, client.post("/v1/auth/google") { contentType(ContentType.Application.Json); setBody(body) }.status)
        down = false
        assertEquals(HttpStatusCode.Created, client.post("/v1/auth/google") { contentType(ContentType.Application.Json); setBody(body) }.status)
    }

    @Test fun `token signed with an unknown key id is a 401 even when keys are reachable`() {
        val stranger = RSAKeyGenerator(2048).keyID("unknown-kid").generate()
        assertInvalid(token(signWith = stranger))
    }

    @Test fun `verify mode requires a client id`() {
        assertFailsWith<IllegalArgumentException> { RealGoogleIdTokenVerifier(StubConfig(googleMode = Mode.VERIFY, googleWebClientId = "")) }
    }
}
