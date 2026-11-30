package io.github.dekopricot.zerotap.data

import kotlinx.serialization.Serializable

@Serializable
data class UserDto(
    val id: String,
    val email: String,
    val displayName: String,
    val hasPassword: Boolean = false,
    val googleLinked: Boolean = false,
)

@Serializable
data class SessionResponse(
    val accessToken: String,
    val refreshToken: String,
    val expiresIn: Long,
    val user: UserDto,
    val signInMethod: String? = null,
)

@Serializable data class GoogleNonceResponse(val nonce: String, val expiresIn: Long = 0)
@Serializable data class ErrorBody(val code: String, val message: String)
@Serializable data class ErrorResponse(val error: ErrorBody)

@Serializable internal data class PasswordLoginBody(val email: String, val password: String, val deviceId: String)
@Serializable internal data class PasswordSignupBody(val email: String, val password: String, val deviceId: String, val displayName: String? = null)
@Serializable internal data class GoogleBody(val idToken: String, val deviceId: String, val nonce: String? = null)
@Serializable internal data class RefreshBody(val refreshToken: String)
@Serializable internal data class LogoutBody(val refreshToken: String)
@Serializable internal data class RegistrationOptionsBody(val kind: String, val deviceId: String)
@Serializable internal data class RegistrationVerifyBody(val kind: String, val deviceId: String, val registrationResponseJson: String)
@Serializable internal data class AuthenticationOptionsBody(val kind: String? = null)
@Serializable internal data class AuthenticationVerifyBody(val authenticationResponseJson: String, val deviceId: String, val kind: String? = null)

@Serializable data class RestoreKeyStatus(val registered: Boolean, val expiresAt: String? = null)

/** WebAuthn の資格情報の種別（openapi.yaml の CredentialKind）。 */
object CredentialKinds {
    const val PASSKEY = "passkey"
    const val RESTORE_KEY = "restore_key"
}

/** API 呼び出しの結果。アプリは Failure.code（openapi.yaml の error.code）で分岐する。 */
sealed interface ApiResult<out T> {
    data class Success<T>(val value: T, val status: Int) : ApiResult<T>
    data class Failure(val status: Int, val code: String, val message: String) : ApiResult<Nothing>
    data class NetworkError(val cause: Throwable) : ApiResult<Nothing>
}

object ErrorCodes {
    const val INVALID_CREDENTIALS = "invalid_credentials"
    const val EMAIL_TAKEN = "email_taken"
    const val SESSION_EXPIRED = "session_expired"
    const val UNAUTHORIZED = "unauthorized"
    const val INVALID_ID_TOKEN = "invalid_id_token"
    const val ACCOUNT_LINK_REQUIRED = "account_link_required"
    const val USER_NOT_FOUND = "user_not_found"
    const val INVALID_NONCE = "invalid_nonce"
    const val UNKNOWN_CREDENTIAL = "unknown_credential"
    const val VERIFICATION_FAILED = "verification_failed"
    /** アプリ側で付ける: 2xx だが本文が契約どおりでない。 */
    const val INVALID_RESPONSE = "invalid_response"
}
