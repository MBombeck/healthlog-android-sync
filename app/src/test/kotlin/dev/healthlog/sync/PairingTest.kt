package dev.healthlog.sync

import dev.healthlog.sync.api.ApiException
import dev.healthlog.sync.api.BatchRequest
import dev.healthlog.sync.api.HealthLogApi
import dev.healthlog.sync.api.PairRequest
import dev.healthlog.sync.api.PairingLink
import dev.healthlog.sync.api.Phase
import dev.healthlog.sync.api.VersionInfo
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

/** Against answers in the server's own shapes (OpenAPI, HealthLog 1.50.0). */
class PairingTest {
    private lateinit var server: MockWebServer
    private val api = HealthLogApi()
    private val code = "hcp_0123456789abcdef0123456789abcdef"
    private val request = PairRequest(
        code = code,
        installId = "6f1c2d3e-4a5b-4c6d-8e9f-0a1b2c3d4e5f",
        deviceModel = "Google Pixel 9",
        appVersion = "0.1.2",
    )

    @Before fun start() { server = MockWebServer().apply { start() } }
    @After fun stop() { server.shutdown() }

    @Test
    fun `pair posts exactly the documented fields and reads the envelope`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"data":{"token":"hlk_test","tokenExpiresAt":"2027-12-05T00:00:00.000Z",
                   "deviceId":"dev_1","server":{"version":"1.50.0"}},"error":null,"meta":{"requestId":"r1"}}""",
            ),
        )
        val response = api.pair(server.url("/"), request)

        assertEquals("hlk_test", response.token)
        assertEquals("2027-12-05T00:00:00.000Z", response.tokenExpiresAt)
        assertEquals("dev_1", response.deviceId)
        assertEquals("1.50.0", response.server?.version)

        val sent = server.takeRequest()
        assertEquals("POST", sent.method)
        assertEquals("/api/health-connect/pair", sent.path)
        val body = WireJson.parseToJsonElement(sent.body.readUtf8()).jsonObject
        assertEquals(setOf("code", "installId", "deviceModel", "appVersion"), body.keys)
        assertEquals(code, body["code"]!!.jsonPrimitive.content)
        assertTrue(Regex("^[A-Za-z0-9_-]{16,128}$").matches(body["installId"]!!.jsonPrimitive.content))
        assertNull(sent.getHeader("Authorization"))
    }

    @Test
    fun `pair works under a path prefix`() = runTest {
        server.enqueue(MockResponse().setBody("""{"data":{"token":"t","tokenExpiresAt":"x","deviceId":"d","server":{"version":"1.50.0"}},"error":null}"""))
        api.pair(server.url("/healthlog/"), request)
        assertEquals("/healthlog/api/health-connect/pair", server.takeRequest().path)
    }

    @Test
    fun `the error envelope gives message and code`() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(409).setBody(
                """{"data":null,"error":"This install is paired with another account","meta":{"errorCode":"health-connect.pair.install_taken","requestId":"r"}}""",
            ),
        )
        try {
            api.pair(server.url("/"), request)
            fail("expected failure")
        } catch (e: ApiException.Failed) {
            assertEquals(409, e.code)
            assertEquals("health-connect.pair.install_taken", e.errorCode)
            assertEquals("This install is paired with another account", e.serverMessage)
        }
    }

    @Test
    fun `an unknown, expired or used code is 401`() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(401)
                .setBody("""{"data":null,"error":"Invalid code","meta":{"errorCode":"health-connect.pair.code_invalid"}}"""),
        )
        try {
            api.pair(server.url("/"), request)
            fail("expected failure")
        } catch (e: ApiException.Unauthorized) {
            // SyncApp turns this into "make a new code".
        }
    }

    @Test
    fun `401 on state means pair again`() = runTest {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"data":null,"error":"This device is no longer paired"}"""))
        try {
            api.state(server.url("/"), "revoked")
            fail("expected failure")
        } catch (e: ApiException.Unauthorized) {
            // expected
        }
        assertEquals("Bearer revoked", server.takeRequest().getHeader("Authorization"))
    }

    @Test
    fun `429 carries Retry-After and the batch a valid Idempotency-Key`() = runTest {
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "120"))
        try {
            api.batch(server.url("/"), "t", BatchRequest(phase = Phase.LIVE))
            fail("expected failure")
        } catch (e: ApiException.RetryLater) {
            assertEquals(120L, e.retryAfterSeconds)
        }
        val sent = server.takeRequest()
        assertTrue(Regex("^[A-Za-z0-9_\\-:.]{8,128}$").matches(sent.getHeader("Idempotency-Key")!!))
        val body = WireJson.parseToJsonElement(sent.body.readUtf8()).jsonObject
        assertEquals(setOf("phase", "records", "aggregates", "deletes"), body.keys)
    }

    @Test
    fun `state reads the server's answer`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"data":{"serverNow":"2026-11-28T09:00:00.000Z","tokenExpiresAt":"2027-11-28T09:00:00.000Z",
                   "wantedTypes":["WeightRecord","HeartRateRecord"],
                   "wantedAggregates":["STEPS_COUNT_TOTAL","ACTIVE_CALORIES_TOTAL","DISTANCE_TOTAL","HEART_RATE_BPM"],
                   "skipPackages":["com.withings.wiscale2"],"rawHeartRateDays":90,
                   "rawHeartRateFrom":"2026-08-30T09:00:00.000Z","historyFrom":null,
                   "types":{"WeightRecord":{"newestAt":null}},
                   "limits":{"maxItems":500,"maxSamples":5000,"maxBytes":4194304,"batchesPerMinute":60,
                             "backfillWindowDays":7,"maxInFlight":1}},"error":null}""",
            ),
        )
        val state = api.state(server.url("/"), "t")

        assertEquals(listOf("WeightRecord", "HeartRateRecord"), state.wantedTypes)
        assertTrue("HEART_RATE_BPM" in state.wantedAggregates)
        assertEquals(listOf("com.withings.wiscale2"), state.skipPackages)
        assertEquals("2026-08-30T09:00:00.000Z", state.rawHeartRateFrom)
        assertNull(state.historyFrom)
        assertEquals(5000, state.limits.maxSamples)
        assertEquals(60, state.limits.batchesPerMinute)
    }

    @Test
    fun `version lists the sync feature`() = runTest {
        server.enqueue(
            MockResponse().setBody("""{"data":{"version":"1.50.0","buildSha":null,"features":["health-connect.sync","x"]},"error":null}"""),
        )
        val v = api.version(server.url("/"))
        assertTrue(VersionInfo.SYNC_FEATURE in v.features)
        assertEquals("/api/version", server.takeRequest().path)
    }

    @Test
    fun `an older server without the feature is told apart`() = runTest {
        server.enqueue(MockResponse().setBody("""{"data":{"version":"1.49.2","features":["other"]},"error":null}"""))
        assertTrue(VersionInfo.SYNC_FEATURE !in api.version(server.url("/")).features)
    }

    @Test
    fun `pairing link from the QR code`() {
        val scheme = PairingLink.SCHEME
        val link = PairingLink.parse("$scheme://pair?server=https%3A%2F%2Fhealth.example.org&code=$code")
        assertEquals(PairingLink("https://health.example.org", code), link)
        assertEquals(
            PairingLink("https://health.example.org", code),
            PairingLink.parse("$scheme://pair?server=https://health.example.org&code=$code"),
        )
        assertNull(PairingLink.parse("https://health.example.org/pair?code=x"))
        assertNull(PairingLink.parse("$scheme://pair?server=https://x.org"))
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
