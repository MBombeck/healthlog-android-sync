package dev.healthlog.sync

import dev.healthlog.sync.api.ApiException
import dev.healthlog.sync.api.BatchRequest
import dev.healthlog.sync.api.HealthLogApi
import dev.healthlog.sync.api.Phase
import dev.healthlog.sync.api.hostLabel
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** What the app takes for a server's address, and for an answer from it. */
class ServerAddressTest {
    private fun host(input: String) = HealthLogApi.parseServer(input, allowHttp = false)?.host

    @Test
    fun `an address that reads as another server than it names is refused`() {
        assertNull(host("https://healthlog.example.org@evil.example"))
        assertNull(host("https://healthlog.example.org:443@evil.example"))
        assertNull(host("healthlog.example.org@evil.example"))
        assertNull(host("https://evil.example?healthlog.example.org"))
        assertNull(host("https://evil.example/#healthlog.example.org"))
    }

    @Test
    fun `a look-alike in another alphabet shows its real name, port and path stay possible`() {
        // The first letter is Cyrillic.
        assertEquals("xn--pple-43d.example", host("https://аpple.example"))
        assertEquals("healthlog.example.org", host("https://healthlog.example.org:8443/hl/"))
    }

    @Test
    fun `the label names host and port, an IPv6 address in its brackets`() {
        fun label(input: String) = HealthLogApi.parseServer(input, allowHttp = false)?.hostLabel()
        assertEquals("healthlog.example.org", label("https://healthlog.example.org:443/hl"))
        assertEquals("healthlog.example.org:8443", label("https://healthlog.example.org:8443"))
        assertEquals("[fd00::1]:8443", label("https://[fd00::1]:8443"))
        assertEquals("[fd00::1]", label("https://[fd00::1]"))
    }

    @Test
    fun `a connection that breaks off inside the answer counts as no answer`() = runTest {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setBody("""{"data":{"version":"1.50.0"}}""").setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
            )
            val e = runCatching { HealthLogApi().version(server.url("/")) }.exceptionOrNull()
            assertEquals(ApiException.Offline::class.java, e?.javaClass)
        }
    }

    @Test
    fun `a page of something else is an answer, but not one from HealthLog`() = runTest {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("<html><title>Sign in</title></html>"))
            val e = runCatching { HealthLogApi().version(server.url("/")) }.exceptionOrNull()
            assertEquals(ApiException.Failed::class.java, e?.javaClass)
        }
    }

    @Test
    fun `only HealthLog itself can say that the phone is no longer paired`() = runTest {
        MockWebServer().use { server ->
            for (page in listOf("", "<html>Sign in</html>", """{"error":"unauthorized"}""", """{"status":"KO"}""")) {
                server.enqueue(MockResponse().setResponseCode(401).setBody(page))
                val e = runCatching { HealthLogApi().state(server.url("/"), "t") }.exceptionOrNull()
                assertEquals(page, 401, (e as? ApiException.Failed)?.code)
            }
            server.enqueue(MockResponse().setResponseCode(401).setBody("""{"data":null,"error":"This device is no longer paired"}"""))
            val e = runCatching { HealthLogApi().state(server.url("/"), "t") }.exceptionOrNull()
            assertEquals(ApiException.Unauthorized::class.java, e?.javaClass)
        }
    }

    @Test
    fun `health data follows no redirect to an address nobody entered`() = runTest {
        MockWebServer().use { elsewhere ->
            MockWebServer().use { server ->
                for (code in listOf(301, 302, 307, 308)) {
                    server.enqueue(MockResponse().setResponseCode(code).setHeader("Location", elsewhere.url("/api/health-connect/batch")))
                    val e = runCatching { HealthLogApi().batch(server.url("/"), "t", BatchRequest(Phase.LIVE)) }.exceptionOrNull()
                    assertEquals(code, (e as? ApiException.Failed)?.code)
                }
            }
            assertEquals(0, elsewhere.requestCount)
        }
    }

    @Test
    fun `every request says which version of the app sent it`() = runTest {
        MockWebServer().use { server ->
            repeat(3) { server.enqueue(MockResponse().setBody("""{"data":{}}""")) }
            val api = HealthLogApi()
            api.version(server.url("/"))
            api.state(server.url("/"), "t")
            api.batch(server.url("/"), "t", BatchRequest(Phase.LIVE))
            repeat(3) { assertEquals("HealthLogSync/${BuildConfig.VERSION_NAME}", server.takeRequest().getHeader("User-Agent")) }
        }
    }
}
