package stub

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.request.path
import io.ktor.server.response.respond
import kotlinx.coroutines.delay

/** ヘッダ X-Stub-Scenario で再現できる異常系。 */
enum class Scenario(val header: String) {
    EXPIRED_SESSION("expired_session"),
    UNKNOWN_CREDENTIAL("unknown_credential"),
    USER_NOT_FOUND("user_not_found"),
    ACCOUNT_LINK_REQUIRED("account_link_required"),
    SERVER_ERROR("server_error"),
    SLOW("slow");

    companion object {
        const val HEADER = "X-Stub-Scenario"
        fun of(call: ApplicationCall): Set<Scenario> =
            call.request.headers[HEADER].orEmpty().split(',').mapNotNull { v ->
                entries.firstOrNull { it.header == v.trim().lowercase() }
            }.toSet()
    }
}

fun ApplicationCall.hasScenario(s: Scenario) = s in Scenario.of(this)

/** 全 /v1 エンドポイントに効く server_error / slow を処理する。 */
fun scenarioPlugin(config: StubConfig) = createApplicationPlugin("StubScenario") {
    onCall { call ->
        if (!call.request.path().startsWith("/v1/")) return@onCall
        val s = Scenario.of(call)
        if (Scenario.SLOW in s) delay(config.slowDelayMillis)
        if (Scenario.SERVER_ERROR in s) {
            call.respond(HttpStatusCode.InternalServerError, ErrorResponse(ErrorBody("server_error", "シナリオ server_error")))
        }
    }
}
