package stub

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.KeySourceException
import com.nimbusds.jose.jwk.source.JWKSource
import com.nimbusds.jose.jwk.source.JWKSourceBuilder
import com.nimbusds.jose.util.DefaultResourceRetriever
import com.nimbusds.jose.proc.JWSVerificationKeySelector
import com.nimbusds.jose.proc.SecurityContext
import com.nimbusds.jwt.proc.DefaultJWTProcessor
import java.net.URI
import java.time.Instant
import java.util.Date

/**
 * Google ID トークンの実検証（verify モード）。
 * 署名（Google の JWKS, RS256）、iss、aud（Web クライアント ID）、exp/iat、nonce、email_verified を確認する。
 */
class RealGoogleIdTokenVerifier(
    private val config: StubConfig,
    private val jwkSource: JWKSource<SecurityContext> =
        JWKSourceBuilder.create<SecurityContext>(
            URI(config.googleJwksUrl).toURL(),
            // Nimbus の既定は 500ms。プロキシ越しでも取れるように延ばす。
            DefaultResourceRetriever(5_000, 5_000, 256 * 1024),
        )
            .retrying(true)
            // レート制限を切る: 有効なら JWKS 障害中に RateLimitReached が起き、障害（503）と不正トークン（401）を区別できなくなる。
            // 鍵はキャッシュされるので、未知の kid のときだけ再取得が走る。
            // 注意: 未知 kid のトークンを大量に送られると毎回再取得する。ローカル開発用スタブなので許容（本番では制限を入れる）。
            .rateLimited(false)
            .build(),
    private val now: () -> Instant = Instant::now,
) : GoogleIdTokenVerifier {

    init {
        require(config.googleWebClientId.isNotBlank()) { "GOOGLE_MODE=verify では GOOGLE_WEB_CLIENT_ID が必須です" }
    }

    private val processor = DefaultJWTProcessor<SecurityContext>().apply {
        jwsKeySelector = JWSVerificationKeySelector(JWSAlgorithm.RS256, jwkSource)
        // クレームは下で自前検証する（iss が 2 通りあるため）
        setJWTClaimsSetVerifier { _, _ -> }
    }

    override fun verify(idToken: String, nonce: String?): GoogleIdentity {
        val claims = try {
            processor.process(idToken, null)
        } catch (e: KeySourceException) {
            // Google の公開鍵が取れない（ネットワーク障害等）。トークンの問題ではないので 503。
            throw ApiException(503, "jwks_unavailable", "Google の公開鍵を取得できません（${e.message}）")
        } catch (e: Exception) {
            throw invalid("署名を検証できません（${e.javaClass.simpleName}）")
        }
        try {
            return checkClaims(claims, nonce)
        } catch (e: java.text.ParseException) {
            throw invalid("クレームの型が不正です（${e.message}）")
        }
    }

    private fun checkClaims(claims: com.nimbusds.jwt.JWTClaimsSet, nonce: String?): GoogleIdentity {
        if (claims.issuer !in ISSUERS) throw invalid("iss が不正です")
        if (config.googleWebClientId !in claims.audience) throw invalid("aud が Web クライアント ID と一致しません")
        val t = Date.from(now())
        val skew = config.googleClockSkewSeconds * 1000
        val exp = claims.expirationTime ?: throw invalid("exp がありません")
        if (exp.time + skew < t.time) throw invalid("ID トークンの期限切れです")
        claims.issueTime?.let { if (it.time - skew > t.time) throw invalid("iat が未来です") }
        // nonce はサーバ発行・使い捨て（呼び出し側で消費済み）。トークン側にも同じ値が必須。
        val tokenNonce = claims.getStringClaim("nonce")
        if (nonce == null || tokenNonce != nonce) throw invalid("nonce が一致しません")
        val sub = claims.subject ?: throw invalid("sub がありません")
        val email = claims.getStringClaim("email") ?: throw invalid("email がありません（scope に email が必要）")
        // email_verified は過去に文字列 "true" で来ることがあったので両方受け付ける
        val verified = when (val v = claims.getClaim("email_verified")) {
            is Boolean -> v
            is String -> v.equals("true", ignoreCase = true)
            else -> false
        }
        if (!verified) throw invalid("メールアドレスが未確認の Google アカウントです")
        return GoogleIdentity(sub, email.lowercase(), claims.getStringClaim("name"))
    }

    private fun invalid(msg: String) = ApiException(401, "invalid_id_token", msg)

    companion object {
        val ISSUERS = setOf("accounts.google.com", "https://accounts.google.com")
    }
}
