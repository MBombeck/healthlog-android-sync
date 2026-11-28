package dev.healthlog.sync

import dev.healthlog.sync.api.ApiException
import dev.healthlog.sync.api.HealthLogApi
import dev.healthlog.sync.api.PairRequest
import dev.healthlog.sync.api.PairingLink
import dev.healthlog.sync.api.WireJson
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class PairingTest {
    private lateinit var server: MockWebServer
    private val api = HealthLogApi()
    private val request = PairRequest(code = "ABCD-1234", installId = "install-1", deviceModel = "Google Pixel 9", appVersion = "0.1.0")

    @Before fun start() { server = MockWebServer().apply { start() } }
    @After fun stop() { server.shutdown() }

    @Test
    fun `pair posts the code and parses the token`() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"token":"hl_test_token","tokenExpiresAt":"2027-12-05T00:00:00Z",
                   "server":{"version":"1.50.0","features":["health-connect.sync"]},"somethingNew":1}""",
            ),
        )
        val response = api.pair(server.url("/"), request)

        assertEquals("hl_test_token", response.token)
        assertEquals("2027-12-05T00:00:00Z", response.tokenExpiresAt)
        assertEquals("1.50.0", response.server?.version)
        assertEquals(listOf("health-connect.sync"), response.server?.features)

        val sent = server.takeRequest()
        assertEquals("POST", sent.method)
        assertEquals("/api/health-connect/pair", sent.path)
        val body = WireJson.parseToJsonElement(sent.body.readUtf8()).jsonObject
        assertEquals("ABCD-1234", body["code"]!!.jsonPrimitive.content)
        assertEquals("install-1", body["installId"]!!.jsonPrimitive.content)
        assertNull(sent.getHeader("Authorization"))
    }

    @Test
    fun `pair works under a path prefix`() = runTest {
        server.enqueue(MockResponse().setBody("""{"token":"t"}"""))
        api.pair(server.url("/healthlog/"), request)
        assertEquals("/healthlog/api/health-connect/pair", server.takeRequest().path)
    }

    @Test
    fun `an expired code is a plain failure with the server message`() = runTest {
        server.enqueue(MockResponse().setResponseCode(410).setBody("""{"error":{"code":"code_expired","message":"Code expired"}}"""))
        try {
            api.pair(server.url("/"), request)
            fail("expected failure")
        } catch (e: ApiException.Failed) {
            assertEquals(410, e.code)
            assertEquals("Code expired", e.serverMessage)
        }
    }

    @Test
    fun `401 means pair again`() = runTest {
        server.enqueue(MockResponse().setResponseCode(401))
        try {
            api.state(server.url("/"), "revoked")
            fail("expected failure")
        } catch (e: ApiException.Unauthorized) {
            // expected
        }
        assertEquals("Bearer revoked", server.takeRequest().getHeader("Authorization"))
    }

    @Test
    fun `429 carries Retry-After`() = runTest {
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "120"))
        try {
            api.batch(server.url("/"), "t", dev.healthlog.sync.api.BatchRequest(installId = "i", trigger = "manual"))
            fail("expected failure")
        } catch (e: ApiException.RetryLater) {
            assertEquals(120L, e.retryAfterSeconds)
        }
        assertTrue(server.takeRequest().getHeader("Idempotency-Key")!!.length == 64)
    }

    @Test
    fun `state parses leniently with defaults`() = runTest {
        server.enqueue(MockResponse().setBody("""{"skipPackages":["com.withings.wiscale2"],"backfill":{"heartRateDays":90}}"""))
        val state = api.state(server.url("/"), "t")
        assertNull(state.wantedTypes)
        assertEquals(listOf("com.withings.wiscale2"), state.skipPackages)
        assertNull(state.backfill.historyDays)
        assertEquals(500, state.limits.maxItems)
    }

    @Test
    fun `pairing link from the QR code`() {
        val link = PairingLink.parse("healthlog-sync://pair?server=https%3A%2F%2Fhealth.example.org&code=ABCD-1234")
        assertEquals(PairingLink("https://health.example.org", "ABCD-1234"), link)
        assertNull(PairingLink.parse("https://health.example.org/pair?code=x"))
        assertNull(PairingLink.parse("healthlog-sync://pair?server=https://x.org"))
    }

    @Test
    fun `server address is normalised and must be https`() {
        assertEquals("https://health.example.org/", HealthLogApi.parseServer("health.example.org", allowHttp = false).toString())
        assertEquals("https://health.example.org/hl/", HealthLogApi.parseServer(" https://health.example.org/hl/ ", allowHttp = false).toString())
        assertNull(HealthLogApi.parseServer("http://health.example.org", allowHttp = false))
        assertEquals("http://10.0.2.2:3000/", HealthLogApi.parseServer("http://10.0.2.2:3000", allowHttp = true).toString())
        assertNull(HealthLogApi.parseServer("", allowHttp = false))
    }
}
