package stub

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class CredentialKind {
    @SerialName("passkey") PASSKEY,
    @SerialName("restore_key") RESTORE_KEY,
}

@Serializable
enum class SignInMethod {
    @SerialName("password") PASSWORD,
    @SerialName("google") GOOGLE,
    @SerialName("passkey") PASSKEY,
    @SerialName("restore_key") RESTORE_KEY,
}

@Serializable data class ErrorBody(val code: String, val message: String)
@Serializable data class ErrorResponse(val error: ErrorBody)

class ApiException(val status: Int, val code: String, override val message: String) : RuntimeException(message)

@Serializable
data class UserDto(
    val id: String,
    val email: String,
    val displayName: String,
    val hasPassword: Boolean,
    val googleLinked: Boolean,
)

@Serializable
data class SessionResponse(
    val accessToken: String,
    val refreshToken: String,
    val expiresIn: Long,
    val user: UserDto,
    val signInMethod: SignInMethod,
)

@Serializable data class PasswordSignupRequest(val email: String, val password: String, val deviceId: String, val displayName: String? = null)
@Serializable data class PasswordLoginRequest(val email: String, val password: String, val deviceId: String)
@Serializable data class RefreshRequest(val refreshToken: String)
@Serializable data class LogoutRequest(val refreshToken: String)
@Serializable data class GoogleNonceResponse(val nonce: String, val expiresIn: Long)
@Serializable data class GoogleSignInRequest(val idToken: String, val deviceId: String, val nonce: String? = null)
@Serializable data class PushTokenRequest(val deviceId: String, val token: String)

// ---- WebAuthn ----
@Serializable data class RegistrationOptionsRequest(val kind: CredentialKind, val deviceId: String)
@Serializable data class RegistrationVerifyRequest(val kind: CredentialKind, val deviceId: String, val registrationResponseJson: String)
@Serializable data class AuthenticationOptionsRequest(val kind: CredentialKind? = null)
@Serializable data class AuthenticationVerifyRequest(val authenticationResponseJson: String, val deviceId: String, val kind: CredentialKind? = null)

@Serializable data class RpEntity(val id: String, val name: String)
@Serializable data class UserEntity(val id: String, val name: String, val displayName: String)
@Serializable data class PubKeyCredParam(val type: String = "public-key", val alg: Int)
@Serializable data class CredentialDescriptor(val id: String, val type: String = "public-key")
@Serializable data class AuthenticatorSelection(val residentKey: String, val requireResidentKey: Boolean, val userVerification: String)

@Serializable
data class RegistrationOptionsResponse(
    val challenge: String,
    val rp: RpEntity,
    val user: UserEntity,
    val pubKeyCredParams: List<PubKeyCredParam>,
    val timeout: Long,
    val attestation: String,
    val excludeCredentials: List<CredentialDescriptor>,
    val authenticatorSelection: AuthenticatorSelection,
)

@Serializable
data class AuthenticationOptionsResponse(
    val challenge: String,
    val rpId: String,
    val allowCredentials: List<CredentialDescriptor>,
    val userVerification: String,
    val timeout: Long,
)

@Serializable data class RestoreKeyStatus(val registered: Boolean, val expiresAt: String? = null)

@Serializable
data class CredentialInfo(val id: String, val kind: CredentialKind, val deviceId: String, val createdAt: String)
