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
    /** アプリ側で付ける: 2xx だが本文が契約どおりでない。 */
    const val INVALID_RESPONSE = "invalid_response"
}
