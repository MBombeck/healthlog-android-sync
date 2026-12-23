package dev.healthlog.sync

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PairExchangeTest {
    private val app = RuntimeEnvironment.getApplication() as SyncApp

    /** Robolectric has no Android keystore, so sealing the new token fails here as it can on a phone. */
    @Test
    fun `a token that cannot be sealed leaves the old connection as it was`() = runBlocking {
        // Plain HTTP to the test server is for debug builds only.
        assumeTrue(BuildConfig.DEBUG)
        val old = app.appState.savePairing("https://home.example.org/", "sealed")
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"data":{"features":["health-connect.sync"]}}"""))
            server.enqueue(MockResponse().setBody("""{"data":{"token":"hlk_new"}}"""))
            assertEquals(SyncApp.PairResult.Failed, app.exchange(server.url("/").toString(), "hcp_1"))
            assertEquals(2, server.requestCount)
        }
        assertEquals(old, app.appState.pairingId())
        assertEquals("https://home.example.org/", app.appState.status.first().server)
    }

    @Test
    fun `an attempt tells its problem only for the address and code it was about`() {
        val refused = SyncApp.PairAttempt("https://a.example", "1", SyncApp.PairResult.CodeInvalid)
        assertEquals(SyncApp.PairResult.CodeInvalid, refused.problem("https://a.example", "1"))
        assertNull(refused.problem("https://a.example", "2"))
        assertNull(refused.copy(result = SyncApp.PairResult.Ok).problem("https://a.example", "1"))
        assertNull(refused.copy(result = null).problem("https://a.example", "1"))
    }
}
