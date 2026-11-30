package stub

import com.webauthn4j.WebAuthnManager
import com.webauthn4j.converter.exception.DataConversionException
import com.webauthn4j.credential.CredentialRecord
import com.webauthn4j.credential.CredentialRecordImpl
import com.webauthn4j.data.AuthenticationParameters
import com.webauthn4j.data.PublicKeyCredentialParameters
import com.webauthn4j.data.PublicKeyCredentialType
import com.webauthn4j.data.RegistrationParameters
import com.webauthn4j.data.attestation.statement.COSEAlgorithmIdentifier
import com.webauthn4j.data.client.Origin
import com.webauthn4j.data.client.challenge.DefaultChallenge
import com.webauthn4j.server.ServerProperty
import com.webauthn4j.verifier.exception.VerificationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * WebAuthn の verify モード（webauthn4j）。
 *
 * - origin は `https://<rpId>` と、署名証明書ごとの `android:apk-key-hash:<SHA-256 の Base64URL>` を許可する
 *   （Credential Manager 経由のアプリからの要求は後者になる）。
 * - 復元キーは Android が userVerification を discouraged に上書きし、UI なしで作成・取得されるため UV・UP を要求しない。
 *   パスキーは UV と UP を要求する。
 * - 構成証明（attestation）は "none" で要求しているので検証しない（createNonStrictWebAuthnManager）。
 * - 登録した資格情報（公開鍵・カウンタ・BE/BS フラグ）は webauthn4j の CredentialRecord のまま
 *   メモリに置く。本番では attestedCredentialData（CBOR）、signCount、フラグを永続化する。
 */
class RealWebAuthnVerifier(private val config: StubConfig) : WebAuthnVerifier {
    private val manager = WebAuthnManager.createNonStrictWebAuthnManager()
    private val mock = MockWebAuthnVerifier()

    /** 許可する origin。構築時に計算するので、フィンガープリントの形式の誤りは起動時に分かる。 */
    val origins: Set<Origin> = buildSet {
        add(Origin.create("https://${config.rpId}"))
        config.androidCertFingerprints.forEach { add(Origin.create(androidOrigin(it))) }
    }

    private val pubKeyCredParams = listOf(
        PublicKeyCredentialParameters(PublicKeyCredentialType.PUBLIC_KEY, COSEAlgorithmIdentifier.ES256),
        PublicKeyCredentialParameters(PublicKeyCredentialType.PUBLIC_KEY, COSEAlgorithmIdentifier.RS256),
    )

    /** verify モードでは clientDataJSON が壊れていたら invalid_request（mock は null を返して素通りさせる）。 */
    override fun challengeOf(responseJson: String): String? {
        val obj = try {
            lenientJson.parseToJsonElement(responseJson).jsonObject
        } catch (e: Exception) {
            throw ApiException(400, "invalid_request", "JSON を解析できません")
        }
        val cd = ((obj["response"] as? JsonObject)?.get("clientDataJSON") as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: throw ApiException(400, "invalid_request", "response.clientDataJSON がありません")
        return try {
            (lenientJson.parseToJsonElement(String(B64.decode(cd))).jsonObject["challenge"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        } catch (e: Exception) {
            throw ApiException(400, "invalid_request", "clientDataJSON を解析できません")
        } ?: throw ApiException(400, "invalid_request", "clientDataJSON に challenge がありません")
    }

    override fun verifyRegistration(responseJson: String, expectedChallenge: String?, kind: CredentialKind): VerifiedRegistration {
        val challenge = expectedChallenge ?: throw ApiException(400, "verification_failed", "challenge がありません")
        val strict = kind == CredentialKind.PASSKEY
        val data = try {
            manager.verifyRegistrationResponseJSON(
                responseJson,
                RegistrationParameters(server(challenge), pubKeyCredParams, strict, strict),
            )
        } catch (e: DataConversionException) {
            throw ApiException(400, "invalid_request", "registrationResponseJson を解析できません")
        } catch (e: VerificationException) {
            throw ApiException(400, "verification_failed", "登録の検証に失敗しました（${e.javaClass.simpleName}: ${e.message}）")
        }
        val authData = data.attestationObject!!.authenticatorData
        val attested = authData.attestedCredentialData
            ?: throw ApiException(400, "verification_failed", "attestedCredentialData がありません")
        val record = CredentialRecordImpl(data.attestationObject!!, data.collectedClientData!!, data.clientExtensions, data.transports)
        return VerifiedRegistration(B64.encode(attested.credentialId), record, authData.signCount, challenge)
    }

    /** challenge は厳密に取り出す（壊れた clientDataJSON は登録と同じく invalid_request）。 */
    override fun parseAssertion(responseJson: String): ParsedAssertion =
        mock.parseAssertion(responseJson).copy(challenge = challengeOf(responseJson))

    override fun verifyAssertion(responseJson: String, credential: StoredCredential, expectedChallenge: String): Long {
        val record = credential.record as? CredentialRecord
            ?: throw ApiException(404, "unknown_credential", "このクレデンシャルは mock モードで登録されたため検証できません。作り直してください")
        val strict = credential.kind == CredentialKind.PASSKEY
        val data = try {
            manager.verifyAuthenticationResponseJSON(
                responseJson,
                AuthenticationParameters(server(expectedChallenge), record, null, strict, strict),
            )
        } catch (e: DataConversionException) {
            throw ApiException(400, "invalid_request", "authenticationResponseJson を解析できません")
        } catch (e: VerificationException) {
            throw ApiException(400, "verification_failed", "署名の検証に失敗しました（${e.javaClass.simpleName}: ${e.message}）")
        }
        val count = data.authenticatorData!!.signCount
        record.counter = count
        record.setBackedUp(data.authenticatorData!!.isFlagBS)
        return count
    }

    private fun server(challenge: String) =
        ServerProperty(origins, config.rpId, DefaultChallenge(challenge))

    companion object {
        /** SHA-256 フィンガープリント（`AA:BB:...` または `aabb...`）を Android アプリの origin にする。 */
        fun androidOrigin(sha256Fingerprint: String): String {
            val bytes = StubConfig.normalizeFingerprint(sha256Fingerprint).split(':').map { it.toInt(16).toByte() }.toByteArray()
            return "android:apk-key-hash:" + B64.encode(bytes)
        }
    }
}
