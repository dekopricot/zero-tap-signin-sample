package io.github.dekopricot.zerotap.data

import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class OkHttpAuthApiTest {
    private val server = MockWebServer()
    private lateinit var api: OkHttpAuthApi
    private var scenario: String? = null

    @Before fun setUp() {
        server.start()
        api = OkHttpAuthApi(server.url("/").toString(), scenario = { scenario })
    }

    @After fun tearDown() = server.close()

    private fun respond(code: Int, body: String) =
        server.enqueue(MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body).build())

    @Test fun `success is decoded and request carries deviceId`() = runTest {
        respond(200, """{"accessToken":"a","refreshToken":"r","expiresIn":3600,"user":{"id":"u","email":"e","displayName":"d"},"signInMethod":"password","extra":1}""")
        val r = api.passwordLogin("e", "p", "dev-1") as ApiResult.Success
        assertEquals("a", r.value.accessToken)
        val req = server.takeRequest()
        assertEquals("/v1/auth/password/login", req.url.encodedPath)
        assertTrue(req.body!!.utf8().contains("\"deviceId\":\"dev-1\""))
    }

    @Test fun `error body is mapped to code`() = runTest {
        respond(409, """{"error":{"code":"account_link_required","message":"m"}}""")
        val r = api.google("t", "n", "d") as ApiResult.Failure
        assertEquals(409, r.status); assertEquals("account_link_required", r.code)
    }

    @Test fun `non-json error falls back to http code`() = runTest {
        respond(502, "<html>bad gateway</html>")
        val r = api.me("at") as ApiResult.Failure
        assertEquals("http_502", r.code)
    }

    @Test fun `bearer token and scenario header are sent`() = runTest {
        scenario = "slow"
        respond(204, "")
        assertTrue(api.logout("tok") is ApiResult.Success)
        val req = server.takeRequest()
        assertEquals("Bearer tok", req.headers["Authorization"])
        assertEquals("slow", req.headers["X-Stub-Scenario"])
    }

    @Test fun `unexpected success body is a server-side failure not a network error`() = runTest {
        respond(200, """{"id":"u"}""")
        val r = api.me("at") as ApiResult.Failure
        assertEquals(ErrorCodes.INVALID_RESPONSE, r.code)
    }

    @Test fun `malformed base url does not crash`() = runTest {
        assertTrue(OkHttpAuthApi("localhost:8080").me("x") is ApiResult.NetworkError)
    }

    @Test fun `nonce endpoint returns the nonce`() = runTest {
        respond(200, """{"nonce":"abc","expiresIn":300}""")
        assertEquals("abc", (api.googleNonce() as ApiResult.Success).value)
        assertEquals("/v1/auth/google/nonce", server.takeRequest().url.encodedPath)
    }

    @Test fun `connection failure is a network error`() = runTest {
        val dead = OkHttpAuthApi("http://127.0.0.1:1")
        assertTrue(dead.me("x") is ApiResult.NetworkError)
    }
}
