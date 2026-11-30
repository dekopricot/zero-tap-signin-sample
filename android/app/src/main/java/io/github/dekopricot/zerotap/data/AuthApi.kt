package io.github.dekopricot.zerotap.data

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

interface AuthApi {
    suspend fun passwordLogin(email: String, password: String, deviceId: String): ApiResult<SessionResponse>
    suspend fun passwordSignup(email: String, password: String, deviceId: String): ApiResult<SessionResponse>
    /** サーバ発行の使い捨て nonce（Google サインインの前に毎回取る）。 */
    suspend fun googleNonce(): ApiResult<String>
    suspend fun google(idToken: String, nonce: String?, deviceId: String): ApiResult<SessionResponse>
    suspend fun refresh(refreshToken: String): ApiResult<SessionResponse>
    suspend fun logout(accessToken: String): ApiResult<Unit>
    /** refresh トークンでのログアウト（トークンを回転させず、何度送ってもよい）。オフライン中のサインアウトのやり直し用。 */
    suspend fun logoutWithRefreshToken(refreshToken: String): ApiResult<Unit>
    suspend fun me(accessToken: String): ApiResult<UserDto>

    // ---- WebAuthn（復元キー／パスキー）。オプションはそのまま Credential Manager の requestJson に渡すので文字列で返す ----
    suspend fun registrationOptions(accessToken: String, kind: String, deviceId: String): ApiResult<String>
    suspend fun registrationVerify(accessToken: String, kind: String, deviceId: String, registrationResponseJson: String): ApiResult<Unit>
    /** この端末の復元キーがサーバに登録済みか（サーバ側の失効に気づくため）。 */
    suspend fun restoreKeyRegistered(accessToken: String): ApiResult<Boolean>
    /** 未認証で呼べる（新端末はユーザーを知らない）。 */
    suspend fun authenticationOptions(kind: String?): ApiResult<String>
    suspend fun authenticationVerify(authenticationResponseJson: String, deviceId: String, kind: String?): ApiResult<SessionResponse>
}

/** スタブ（api/openapi.yaml）の HTTP クライアント。 */
class OkHttpAuthApi(
    private val baseUrl: String,
    private val scenario: () -> String? = { null },
    client: OkHttpClient? = null,
) : AuthApi {
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }
    private val jsonType = "application/json".toMediaType()
    private val http = client ?: OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    override suspend fun passwordLogin(email: String, password: String, deviceId: String) =
        post<SessionResponse>("/v1/auth/password/login", json.encodeToString(PasswordLoginBody(email, password, deviceId)))

    override suspend fun passwordSignup(email: String, password: String, deviceId: String) =
        post<SessionResponse>("/v1/auth/password/signup", json.encodeToString(PasswordSignupBody(email, password, deviceId)))

    override suspend fun googleNonce(): ApiResult<String> =
        when (val r = post<GoogleNonceResponse>("/v1/auth/google/nonce", "{}")) {
            is ApiResult.Success -> ApiResult.Success(r.value.nonce, r.status)
            is ApiResult.Failure -> r
            is ApiResult.NetworkError -> r
        }

    override suspend fun google(idToken: String, nonce: String?, deviceId: String) =
        post<SessionResponse>("/v1/auth/google", json.encodeToString(GoogleBody(idToken, deviceId, nonce)))

    override suspend fun refresh(refreshToken: String) =
        post<SessionResponse>("/v1/auth/refresh", json.encodeToString(RefreshBody(refreshToken)))

    override suspend fun logout(accessToken: String): ApiResult<Unit> =
        call(null) { request("/v1/auth/logout", accessToken).post("".toRequestBody(jsonType)).build() }

    override suspend fun logoutWithRefreshToken(refreshToken: String): ApiResult<Unit> =
        call(null) { request("/v1/auth/logout", null).post(json.encodeToString(LogoutBody(refreshToken)).toRequestBody(jsonType)).build() }

    override suspend fun me(accessToken: String): ApiResult<UserDto> =
        call(serializer()) { request("/v1/me", accessToken).get().build() }

    override suspend fun registrationOptions(accessToken: String, kind: String, deviceId: String) =
        call(rawJson) { request("/v1/webauthn/registration/options", accessToken).post(json.encodeToString(RegistrationOptionsBody(kind, deviceId)).toRequestBody(jsonType)).build() }

    override suspend fun registrationVerify(accessToken: String, kind: String, deviceId: String, registrationResponseJson: String): ApiResult<Unit> =
        call(null) {
            request("/v1/webauthn/registration/verify", accessToken)
                .post(json.encodeToString(RegistrationVerifyBody(kind, deviceId, registrationResponseJson)).toRequestBody(jsonType)).build()
        }

    override suspend fun restoreKeyRegistered(accessToken: String): ApiResult<Boolean> =
        when (val r = call(serializer<RestoreKeyStatus>()) { request("/v1/webauthn/restore-key", accessToken).get().build() }) {
            is ApiResult.Success -> ApiResult.Success(r.value.registered, r.status)
            is ApiResult.Failure -> r
            is ApiResult.NetworkError -> r
        }

    override suspend fun authenticationOptions(kind: String?) =
        call(rawJson) { request("/v1/webauthn/authentication/options", null).post(json.encodeToString(AuthenticationOptionsBody(kind)).toRequestBody(jsonType)).build() }

    override suspend fun authenticationVerify(authenticationResponseJson: String, deviceId: String, kind: String?) =
        post<SessionResponse>("/v1/webauthn/authentication/verify", json.encodeToString(AuthenticationVerifyBody(authenticationResponseJson, deviceId, kind)))

    private suspend inline fun <reified T> post(path: String, body: String): ApiResult<T> =
        call(serializer()) { request(path, null).post(body.toRequestBody(jsonType)).build() }

    /** 本文を JSON オブジェクトとして検査だけして、文字列のまま返す。 */
    private val rawJson: KSerializer<String> = object : KSerializer<String> {
        override val descriptor = kotlinx.serialization.json.JsonObject.serializer().descriptor
        override fun serialize(encoder: kotlinx.serialization.encoding.Encoder, value: String) = error("not used")
        override fun deserialize(decoder: kotlinx.serialization.encoding.Decoder): String =
            (decoder as kotlinx.serialization.json.JsonDecoder).decodeJsonElement().let {
                if (it !is kotlinx.serialization.json.JsonObject) throw kotlinx.serialization.SerializationException("JSON オブジェクトではありません")
                it.toString()
            }
    }

    private fun request(path: String, accessToken: String?) = Request.Builder().url(baseUrl.trimEnd('/') + path).apply {
        accessToken?.let { header("Authorization", "Bearer $it") }
        scenario()?.let { header("X-Stub-Scenario", it) }
    }

    private suspend fun <T> call(deserializer: KSerializer<T>?, build: () -> Request): ApiResult<T> = withContext(Dispatchers.IO) {
        try {
            // URL の設定ミス（STUB_BASE_URL にスキームが無い等）でクラッシュさせない
            val req = try {
                build()
            } catch (e: IllegalArgumentException) {
                return@withContext ApiResult.NetworkError(e)
            }
            // コルーチンのキャンセルで HTTP 呼び出しも止める（サインアウト時に復元キーの登録を待たせない）。
            // enqueue は使わない（OkHttp のスレッドで IOException 以外が投げ直されるとアプリが落ちる）。
            val httpCall = http.newCall(req)
            // UNDISPATCHED: すぐに待機状態まで進める（開始前にキャンセルされて finally が走らないことを防ぐ）
            val canceller = launch(start = CoroutineStart.UNDISPATCHED) { try { awaitCancellation() } finally { httpCall.cancel() } }
            try {
                httpCall.execute().use { res -> handle(res, deserializer) }
            } finally {
                canceller.cancel()
            }
        } catch (e: IOException) {
            ApiResult.NetworkError(e)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> handle(res: Response, deserializer: KSerializer<T>?): ApiResult<T> {
        val text = res.body.string()
        if (!res.isSuccessful) {
            val err = runCatching { json.decodeFromString<ErrorResponse>(text).error }.getOrNull()
            return ApiResult.Failure(res.code, err?.code ?: "http_${res.code}", err?.message ?: "HTTP ${res.code}")
        }
        val value = if (deserializer == null) {
            Unit as T
        } else {
            try {
                json.decodeFromString(deserializer, text)
            } catch (e: kotlinx.serialization.SerializationException) {
                // 2xx だが契約と違う形: 通信エラーではなくサーバ側の問題として扱う
                return ApiResult.Failure(res.code, ErrorCodes.INVALID_RESPONSE, "応答の形式が不正です: ${e.message}")
            } catch (e: IllegalArgumentException) {
                return ApiResult.Failure(res.code, ErrorCodes.INVALID_RESPONSE, "応答の形式が不正です: ${e.message}")
            }
        }
        return ApiResult.Success(value, res.code)
    }
}
