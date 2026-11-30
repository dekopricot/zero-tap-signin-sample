package stub

import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.application.log
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.receive
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.time.Instant
import java.time.temporal.ChronoUnit

fun main() {
    val config = StubConfig.fromEnv()
    embeddedServer(Netty, port = config.port, host = "0.0.0.0") { module(config) }.start(wait = true)
}

fun Application.module(
    config: StubConfig = StubConfig.fromEnv(),
    store: Store = Store(config),
    webAuthn: WebAuthnVerifier = if (config.webAuthnMode == Mode.MOCK) MockWebAuthnVerifier() else RealWebAuthnVerifier(config),
    google: GoogleIdTokenVerifier = if (config.googleMode == Mode.MOCK) MockGoogleIdTokenVerifier() else RealGoogleIdTokenVerifier(config),
) {
    install(ContentNegotiation) { json(lenientJson) }
    install(CallLogging)
    install(StatusPages) {
        exception<ApiException> { call, e ->
            call.respond(HttpStatusCode.fromValue(e.status), ErrorResponse(ErrorBody(e.code, e.message)))
        }
        exception<BadRequestException> { call, e ->
            call.respond(HttpStatusCode.BadRequest, ErrorResponse(ErrorBody("invalid_request", e.message ?: "不正なリクエスト")))
        }
    }
    install(scenarioPlugin(config))

    log.info("Stub server google=${config.googleMode} webauthn=${config.webAuthnMode} rpId=${config.rpId}")

    fun ApplicationCall.requireSession(): Session {
        if (hasScenario(Scenario.EXPIRED_SESSION)) throw ApiException(401, "session_expired", "シナリオ expired_session")
        val header = request.headers["Authorization"]
            ?: throw ApiException(401, "unauthorized", "Authorization ヘッダがありません")
        val parts = header.trim().split(Regex("\\s+"), limit = 2)
        if (parts.size != 2 || !parts[0].equals("Bearer", ignoreCase = true) || parts[1].isBlank()) {
            throw ApiException(401, "unauthorized", "Authorization ヘッダの形式が不正です（Bearer <token>）")
        }
        val s = store.findSession(parts[1].trim()) ?: throw ApiException(401, "session_expired", "セッションが無効または期限切れです")
        store.touchRestoreKeys(s)
        return s
    }

    fun sessionResponse(s: Session) =
        SessionResponse(s.accessToken, s.refreshToken, config.accessTokenTtlSeconds, store.users.getValue(s.userId).toDto(), s.method)

    fun requireDeviceId(id: String) {
        if (id.isBlank()) throw ApiException(400, "invalid_request", "deviceId は必須です")
    }

    /** 認証付き API の deviceId はセッションの端末と一致しなければならない（サインアウト時の失効漏れを防ぐ）。 */
    fun requireSameDevice(s: Session, id: String) {
        requireDeviceId(id)
        if (id != s.deviceId) throw ApiException(400, "invalid_request", "deviceId がセッションの端末と一致しません")
    }

    /** mock では challenge が取れなければ検証を省略。verify では必須。 */
    fun checkChallenge(challenge: String?, purpose: String, userId: String?) {
        if (challenge == null) {
            if (config.webAuthnMode == Mode.VERIFY) throw ApiException(400, "verification_failed", "challenge がありません")
            return
        }
        val c = store.consumeChallenge(challenge, purpose)
            ?: throw ApiException(400, "verification_failed", "challenge が無効または期限切れです")
        if (userId != null && c.userId != null && c.userId != userId) throw ApiException(400, "verification_failed", "challenge のユーザーが一致しません")
    }

    routing {
        get("/health") {
            call.respond(mapOf("status" to "ok", "googleMode" to config.googleMode.name.lowercase(), "webAuthnMode" to config.webAuthnMode.name.lowercase()))
        }

        get("/.well-known/assetlinks.json") {
            call.respond(buildJsonArray {
                addJsonObject {
                    putJsonArray("relation") {
                        add("delegate_permission/common.handle_all_urls")
                        add("delegate_permission/common.get_login_creds")
                    }
                    putJsonObject("target") {
                        put("namespace", "android_app")
                        put("package_name", config.androidPackageName)
                        putJsonArray("sha256_cert_fingerprints") { config.androidCertFingerprints.forEach { add(it) } }
                    }
                }
            })
        }

        route("/v1") {
            // ---- メール＋パスワード ----
            post("/auth/password/signup") {
                val req = call.receive<PasswordSignupRequest>()
                requireDeviceId(req.deviceId)
                if (!req.email.contains('@') || req.password.length < 8) throw ApiException(400, "invalid_request", "メールまたはパスワード（8文字以上）が不正です")
                if (store.findByEmail(req.email) != null) throw ApiException(409, "email_taken", "このメールアドレスは登録済みです")
                val u = store.createUser(req.email, req.password, req.displayName ?: req.email.substringBefore('@'))
                call.respond(HttpStatusCode.Created, sessionResponse(store.issueSession(u.id, req.deviceId, SignInMethod.PASSWORD)))
            }
            post("/auth/password/login") {
                val req = call.receive<PasswordLoginRequest>()
                requireDeviceId(req.deviceId)
                val u = store.findByEmail(req.email)?.takeIf { store.checkPassword(it, req.password) }
                    ?: throw ApiException(401, "invalid_credentials", "メールアドレスまたはパスワードが違います")
                call.respond(sessionResponse(store.issueSession(u.id, req.deviceId, SignInMethod.PASSWORD)))
            }

            // ---- Google ----
            // Google の nonce はサーバが発行し、使い捨てにする（ID トークンの再利用防止）
            post("/auth/google/nonce") {
                val c = store.newChallenge(null, Store.GOOGLE_NONCE)
                call.respond(GoogleNonceResponse(c.value, config.challengeTtlSeconds))
            }
            post("/auth/google") {
                val req = call.receive<GoogleSignInRequest>()
                requireDeviceId(req.deviceId)
                fun invalidNonce() = ApiException(401, "invalid_nonce", "nonce が無効・期限切れ・使用済みです。取得し直してください")
                if (req.nonce != null) {
                    store.peekChallenge(req.nonce, Store.GOOGLE_NONCE) ?: throw invalidNonce()
                } else if (config.googleMode == Mode.VERIFY) {
                    throw ApiException(401, "invalid_nonce", "nonce は必須です（/v1/auth/google/nonce で取得）")
                }
                if (call.hasScenario(Scenario.USER_NOT_FOUND)) throw ApiException(404, "user_not_found", "シナリオ user_not_found")
                if (call.hasScenario(Scenario.ACCOUNT_LINK_REQUIRED)) throw ApiException(409, "account_link_required", "シナリオ account_link_required")
                val g = google.verify(req.idToken, req.nonce)
                // 検証に成功してから消費する（503 などの一時的な失敗なら同じ nonce で再試行できる）。同時送信の 2 回目はここで弾く。
                if (req.nonce != null) store.consumeChallenge(req.nonce, Store.GOOGLE_NONCE) ?: throw invalidNonce()
                store.findByGoogleSub(g.sub)?.let { u ->
                    return@post call.respond(sessionResponse(store.issueSession(u.id, req.deviceId, SignInMethod.GOOGLE)))
                }
                if (store.findByEmail(g.email) != null) {
                    throw ApiException(409, "account_link_required", "同じメールアドレスのアカウントがあります。パスワードでサインインしてから連携してください")
                }
                if (!config.googleAutoSignup) throw ApiException(404, "user_not_found", "未登録の Google アカウントです")
                val u = store.createUser(g.email, null, g.name ?: g.email.substringBefore('@'), googleSub = g.sub)
                call.respond(HttpStatusCode.Created, sessionResponse(store.issueSession(u.id, req.deviceId, SignInMethod.GOOGLE)))
            }

            // ---- WebAuthn（パスキー／復元キー） ----
            route("/webauthn") {
                post("/registration/options") {
                    val s = call.requireSession()
                    val req = call.receive<RegistrationOptionsRequest>()
                    requireSameDevice(s, req.deviceId)
                    val u = store.users.getValue(s.userId)
                    val ch = store.newChallenge(u.id, "registration:${req.kind}")
                    call.respond(
                        RegistrationOptionsResponse(
                            challenge = ch.value,
                            rp = RpEntity(config.rpId, config.rpName),
                            user = UserEntity(u.userHandle, u.email, u.displayName),
                            pubKeyCredParams = listOf(PubKeyCredParam(alg = -7), PubKeyCredParam(alg = -257)),
                            timeout = 60_000,
                            attestation = "none",
                            // 復元キーは何も除外しない。アプリごとに 1 つで作成すると置き換わり、サーバも同じ deviceId なら置き換える。
                            // 他端末のキー（バックアップで移ってきたもの）を除外すると新端末が自分用のキーを作れず、
                            // この端末のキーを除外すると登録応答を受け取り損ねたときに作り直せなくなる。
                            excludeCredentials = if (req.kind == CredentialKind.PASSKEY) {
                                store.credentialsOf(u.id, req.kind).map { CredentialDescriptor(it.id) }
                            } else {
                                emptyList()
                            },
                            authenticatorSelection = AuthenticatorSelection("required", true, "required"),
                        )
                    )
                }
                post("/registration/verify") {
                    val s = call.requireSession()
                    val req = call.receive<RegistrationVerifyRequest>()
                    requireSameDevice(s, req.deviceId)
                    // challenge を先に消費してから署名を検証する（失敗しても同じ challenge は再利用させない）
                    val challenge = webAuthn.challengeOf(req.registrationResponseJson)
                    checkChallenge(challenge, "registration:${req.kind}", s.userId)
                    val v = webAuthn.verifyRegistration(req.registrationResponseJson, challenge, req.kind)
                    val now = Instant.now()
                    val cred = StoredCredential(
                        id = v.credentialId, userId = s.userId, kind = req.kind, deviceId = req.deviceId,
                        record = v.record, signCount = v.signCount, createdAt = now, lastUsedAt = null,
                        expiresAt = if (req.kind == CredentialKind.RESTORE_KEY) now.plus(config.restoreKeyTtlDays, ChronoUnit.DAYS) else null,
                    )
                    // 検証中にログアウトされていたら保存しない（ログアウトと排他にして、失効させたキーを復活させない）
                    store.saveCredentialIfSessionActive(cred, s.accessToken)
                    call.respond(HttpStatusCode.Created, CredentialInfo(cred.id, cred.kind, cred.deviceId, cred.createdAt.toString()))
                }
                // この端末（セッションの deviceId）の復元キーがサーバに登録済みか。アプリはサインイン中もこれで確かめ、
                // 失効していれば作り直す（端末のフラグだけを信じると、サーバ側の失効に気づけない）。
                get("/restore-key") {
                    val s = call.requireSession()
                    val key = store.credentialsOf(s.userId, CredentialKind.RESTORE_KEY).firstOrNull { it.deviceId == s.deviceId }
                    call.respond(RestoreKeyStatus(key != null, key?.expiresAt?.toString()))
                }
                post("/authentication/options") {
                    // 未認証で呼べる（新端末はユーザーを知らない）。本文は任意なので読まない。
                    val ch = store.newChallenge(null, "authentication")
                    call.respond(AuthenticationOptionsResponse(ch.value, config.rpId, emptyList(), "preferred", 60_000))
                }
                post("/authentication/verify") {
                    val req = call.receive<AuthenticationVerifyRequest>()
                    requireDeviceId(req.deviceId)
                    if (call.hasScenario(Scenario.UNKNOWN_CREDENTIAL)) throw ApiException(404, "unknown_credential", "シナリオ unknown_credential")
                    val a = webAuthn.parseAssertion(req.authenticationResponseJson)
                    val cred = store.findCredential(a.credentialId)
                        ?: throw ApiException(404, "unknown_credential", "未登録または失効済みのクレデンシャルです")
                    if (req.kind != null && req.kind != cred.kind) throw ApiException(400, "verification_failed", "kind が登録済みクレデンシャルの種別と一致しません")
                    val u = store.users.getValue(cred.userId)
                    if (a.userHandle != null && a.userHandle != u.userHandle) throw ApiException(400, "verification_failed", "userHandle が一致しません")
                    checkChallenge(a.challenge, "authentication", null)
                    cred.signCount = webAuthn.verifyAssertion(req.authenticationResponseJson, cred, a.challenge ?: "")
                    val now = Instant.now()
                    cred.lastUsedAt = now
                    if (cred.kind == CredentialKind.RESTORE_KEY) cred.expiresAt = now.plus(config.restoreKeyTtlDays, ChronoUnit.DAYS)
                    val method = if (cred.kind == CredentialKind.RESTORE_KEY) SignInMethod.RESTORE_KEY else SignInMethod.PASSKEY
                    call.respond(sessionResponse(store.issueSession(u.id, req.deviceId, method, cred.id)))
                }
            }

            // ---- セッション ----
            post("/auth/refresh") {
                if (call.hasScenario(Scenario.EXPIRED_SESSION)) throw ApiException(401, "session_expired", "シナリオ expired_session")
                val req = call.receive<RefreshRequest>()
                val s = store.refresh(req.refreshToken) ?: throw ApiException(401, "session_expired", "refreshToken が無効です")
                call.respond(sessionResponse(s))
            }
            post("/auth/logout") {
                // Authorization があればそのセッション。無ければ本文の refreshToken（アクセストークンが切れた後や、
                // オフライン中のサインアウトを後からやり直すとき用。refresh と違ってトークンを回転させない）。
                // 該当するセッションが無くても 204（何度送ってもよい）。
                if (call.request.headers["Authorization"] != null) {
                    store.revoke(call.requireSession())
                } else {
                    val text = call.receiveText()
                    if (text.isBlank()) throw ApiException(401, "unauthorized", "Authorization ヘッダか本文の refreshToken が必要です")
                    val req = try {
                        lenientJson.decodeFromString<LogoutRequest>(text)
                    } catch (e: kotlinx.serialization.SerializationException) {
                        throw ApiException(400, "invalid_request", "本文は {\"refreshToken\": \"...\"} の形式です")
                    } catch (e: IllegalArgumentException) {
                        throw ApiException(400, "invalid_request", "本文は {\"refreshToken\": \"...\"} の形式です")
                    }
                    store.revokeByRefreshToken(req.refreshToken)
                }
                call.respond(HttpStatusCode.NoContent)
            }
            get("/me") {
                call.respond(store.users.getValue(call.requireSession().userId).toDto())
            }
            post("/devices/push-token") {
                val s = call.requireSession()
                val req = call.receive<PushTokenRequest>()
                requireSameDevice(s, req.deviceId)
                if (req.token.isBlank()) throw ApiException(400, "invalid_request", "token は必須です")
                store.registerPushToken(s.userId, s.deviceId, req.token)
                call.respond(HttpStatusCode.NoContent)
            }
        }

        // ---- スタブ専用 ----
        route("/stub/admin") {
            get("/state") {
                call.respond(buildJsonObject {
                    put("googleMode", config.googleMode.name.lowercase())
                    put("webAuthnMode", config.webAuthnMode.name.lowercase())
                    putJsonArray("users") {
                        store.users.values.forEach { u ->
                            addJsonObject {
                                put("id", u.id); put("email", u.email); put("userHandle", u.userHandle)
                                put("hasPassword", u.passwordHash != null); put("googleSub", u.googleSub)
                            }
                        }
                    }
                    putJsonArray("credentials") {
                        store.credentials.values.forEach { c ->
                            addJsonObject {
                                put("id", c.id); put("userId", c.userId); put("kind", c.kind.name.lowercase())
                                put("deviceId", c.deviceId); put("signCount", c.signCount)
                                put("createdAt", c.createdAt.toString()); put("lastUsedAt", c.lastUsedAt?.toString())
                                put("expiresAt", c.expiresAt?.toString())
                            }
                        }
                    }
                    put("refreshableSessions", store.refreshableSessionCount())
                    put("accessValidSessions", store.accessValidSessionCount())
                    put("pushTokens", store.pushTokens.size)
                })
            }
            post("/reset") {
                store.reset()
                call.respond(HttpStatusCode.NoContent)
            }
            // 復元キーだけをサーバ側で失効させる（TTL 切れ・他端末からのサインアウト等の再現。ユーザーは残す）
            post("/revoke-restore-keys") {
                store.credentials.values.removeIf { it.kind == CredentialKind.RESTORE_KEY }
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }
}
