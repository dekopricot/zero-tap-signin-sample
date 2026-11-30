package stub

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

val lenientJson = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true }

/** registrationResponseJson を検証した結果。 */
data class VerifiedRegistration(val credentialId: String, val publicKey: ByteArray?, val signCount: Long, val challenge: String?)

/** authenticationResponseJson を検証する前に取り出す値。 */
data class ParsedAssertion(val credentialId: String, val userHandle: String?, val challenge: String?)

data class GoogleIdentity(val sub: String, val email: String, val name: String?)

interface WebAuthnVerifier {
    fun verifyRegistration(responseJson: String, expectedChallenge: String?, kind: CredentialKind): VerifiedRegistration
    fun parseAssertion(responseJson: String): ParsedAssertion
    /** 署名検証。復元キーでは UV=false を許容すること。成功時は新しい signCount。 */
    fun verifyAssertion(responseJson: String, credential: StoredCredential, expectedChallenge: String): Long
}

interface GoogleIdTokenVerifier {
    fun verify(idToken: String, nonce: String?): GoogleIdentity
}

/** WebAuthn の JSON から値を取り出すだけで、署名は検証しない（mock モード）。 */
class MockWebAuthnVerifier : WebAuthnVerifier {
    override fun verifyRegistration(responseJson: String, expectedChallenge: String?, kind: CredentialKind): VerifiedRegistration {
        val obj = parse(responseJson)
        val id = obj.str("id") ?: obj.str("rawId") ?: throw ApiException(400, "invalid_request", "registrationResponseJson に id がありません")
        return VerifiedRegistration(id, null, 0, clientDataChallenge(obj))
    }

    override fun parseAssertion(responseJson: String): ParsedAssertion {
        val obj = parse(responseJson)
        val id = obj.str("id") ?: obj.str("rawId") ?: throw ApiException(400, "invalid_request", "authenticationResponseJson に id がありません")
        val handle = (obj["response"] as? JsonObject)?.str("userHandle")
        return ParsedAssertion(id, handle, clientDataChallenge(obj))
    }

    override fun verifyAssertion(responseJson: String, credential: StoredCredential, expectedChallenge: String): Long =
        credential.signCount + 1

    private fun parse(s: String): JsonObject = try {
        lenientJson.parseToJsonElement(s).jsonObject
    } catch (e: Exception) {
        throw ApiException(400, "invalid_request", "JSON を解析できません")
    }

    private fun JsonObject.str(k: String) = (this[k])?.jsonPrimitive?.content

    /** response.clientDataJSON（Base64URL）から challenge を取り出す。無ければ null。 */
    private fun clientDataChallenge(obj: JsonObject): String? = try {
        val cd = (obj["response"] as? JsonObject)?.str("clientDataJSON") ?: return null
        lenientJson.parseToJsonElement(String(B64.decode(cd))).jsonObject.str("challenge")
    } catch (e: Exception) { null }
}

/**
 * ID トークンの署名を検証せずペイロードだけ読む（mock モード）。
 * `mock:<email>` という文字列も受け付ける（アプリ側で Google を使わずに UI を作るとき用）。
 */
class MockGoogleIdTokenVerifier : GoogleIdTokenVerifier {
    override fun verify(idToken: String, nonce: String?): GoogleIdentity {
        if (idToken.startsWith("mock:")) {
            val email = idToken.removePrefix("mock:").ifBlank { "google-user@example.com" }.lowercase()
            return GoogleIdentity("mock-sub-$email", email, email.substringBefore('@'))
        }
        val parts = idToken.split('.')
        if (parts.size != 3) throw ApiException(401, "invalid_id_token", "ID トークンの形式が不正です")
        val payload = try {
            lenientJson.parseToJsonElement(String(B64.decode(parts[1]))).jsonObject
        } catch (e: Exception) {
            throw ApiException(401, "invalid_id_token", "ID トークンを解析できません")
        }
        val sub = payload["sub"]?.jsonPrimitive?.content ?: throw ApiException(401, "invalid_id_token", "sub がありません")
        val email = payload["email"]?.jsonPrimitive?.content ?: "$sub@google.example"
        return GoogleIdentity(sub, email, payload["name"]?.jsonPrimitive?.content)
    }
}

/** verify モード（M3 で webauthn4j / google-api-client を使って実装予定）。 */
class NotImplementedWebAuthnVerifier : WebAuthnVerifier {
    private fun ni(): Nothing = throw ApiException(501, "not_implemented", "verify モードの WebAuthn 検証は M3 で実装予定です")
    override fun verifyRegistration(responseJson: String, expectedChallenge: String?, kind: CredentialKind) = ni()
    override fun parseAssertion(responseJson: String) = ni()
    override fun verifyAssertion(responseJson: String, credential: StoredCredential, expectedChallenge: String) = ni()
}

class NotImplementedGoogleIdTokenVerifier : GoogleIdTokenVerifier {
    override fun verify(idToken: String, nonce: String?): GoogleIdentity =
        throw ApiException(501, "not_implemented", "verify モードの ID トークン検証は M3 で実装予定です")
}
