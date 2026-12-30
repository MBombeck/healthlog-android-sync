package dev.healthlog.sync

import android.os.Looper
import androidx.work.Configuration
import androidx.work.WorkManager
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PairExchangeTest {
    private val app = RuntimeEnvironment.getApplication() as SyncApp

    @Before
    fun workManager() {
        if (!WorkManager.isInitialized()) WorkManager.initialize(app, Configuration.Builder().build())
    }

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
    fun `a code typed the way HealthLog shows it goes out as it is, and a mistyped one is called not valid`() = runBlocking {
        assumeTrue(BuildConfig.DEBUG)
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"data":{"features":["health-connect.sync"]}}"""))
            server.enqueue(MockResponse().setResponseCode(422).setBody("""{"data":null,"error":"Invalid"}"""))
            assertEquals(SyncApp.PairResult.CodeInvalid, app.exchange(server.url("/").toString(), " Hcp_ 01AB\u00a023cd "))
            server.takeRequest()
            assertTrue(""""code":"hcp_01ab23cd"""" in server.takeRequest().body.readUtf8())
        }
    }

    @Test
    fun `disconnecting drops an attempt that is still at work`() {
        assumeTrue(BuildConfig.DEBUG)
        val main = shadowOf(Looper.getMainLooper())
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"data":{"features":[]}}""").setHeadersDelay(500, TimeUnit.MILLISECONDS))
            app.pair(server.url("/").toString(), "hcp_1")
            main.idle()
            assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
            assertTrue(app.attempt.value!!.atWork)

            runBlocking { app.disconnect() }
            // The server answers after that; nobody waits for it any more.
            repeat(20) {
                Thread.sleep(50)
                main.idle()
                assertNull(app.attempt.value)
            }
        }
        assertFalse(runBlocking { app.appState.status.first() }.paired)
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
