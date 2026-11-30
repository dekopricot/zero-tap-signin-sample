package io.github.dekopricot.zerotap.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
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
    suspend fun me(accessToken: String): ApiResult<UserDto>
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

    override suspend fun me(accessToken: String): ApiResult<UserDto> =
        call(serializer()) { request("/v1/me", accessToken).get().build() }

    private suspend inline fun <reified T> post(path: String, body: String): ApiResult<T> =
        call(serializer()) { request(path, null).post(body.toRequestBody(jsonType)).build() }

    private fun request(path: String, accessToken: String?) = Request.Builder().url(baseUrl.trimEnd('/') + path).apply {
        accessToken?.let { header("Authorization", "Bearer $it") }
        scenario()?.let { header("X-Stub-Scenario", it) }
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun <T> call(deserializer: KSerializer<T>?, build: () -> Request): ApiResult<T> = withContext(Dispatchers.IO) {
        try {
            // URL の設定ミス（STUB_BASE_URL にスキームが無い等）でクラッシュさせない
            val req = try {
                build()
            } catch (e: IllegalArgumentException) {
                return@withContext ApiResult.NetworkError(e)
            }
            http.newCall(req).execute().use { res ->
                val text = res.body.string()
                if (res.isSuccessful) {
                    val value = if (deserializer == null) {
                        Unit as T
                    } else {
                        try {
                            json.decodeFromString(deserializer, text)
                        } catch (e: kotlinx.serialization.SerializationException) {
                            // 2xx だが契約と違う形: 通信エラーではなくサーバ側の問題として扱う
                            return@withContext ApiResult.Failure(res.code, ErrorCodes.INVALID_RESPONSE, "応答の形式が不正です: ${e.message}")
                        } catch (e: IllegalArgumentException) {
                            return@withContext ApiResult.Failure(res.code, ErrorCodes.INVALID_RESPONSE, "応答の形式が不正です: ${e.message}")
                        }
                    }
                    ApiResult.Success(value, res.code)
                } else {
                    val err = runCatching { json.decodeFromString<ErrorResponse>(text).error }.getOrNull()
                    ApiResult.Failure(res.code, err?.code ?: "http_${res.code}", err?.message ?: "HTTP ${res.code}")
                }
            }
        } catch (e: IOException) {
            ApiResult.NetworkError(e)
        }
    }
}
