package dev.healthlog.sync

import dev.healthlog.sync.api.ApiException
import dev.healthlog.sync.api.HealthLogApi
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

/** A call without an answer says why: the certificate, the server, or the phone's own network. */
class ConnectionErrorTest {
    private fun code(e: IOException, online: Boolean) = ApiException.Offline(e).let { SyncError.forConnection(it.certificate, online) }

    @Test
    fun `every failure to connect has a code of its own kind`() {
        val broken = listOf(
            UnknownHostException("healthlog.example.org"),
            ConnectException("Connection refused"),
            SocketTimeoutException("timeout"),
            // Broken off in the handshake: a certificate has nothing to do with it.
            SSLHandshakeException("connection closed"),
            IOException("unexpected end of stream"),
        )
        for (e in broken) {
            assertEquals("$e", SyncError.SERVER_UNREACHABLE, code(e, online = true))
            assertEquals("$e", SyncError.OFFLINE, code(e, online = false))
        }
        val certificate = listOf(
            // As Android wraps it.
            SSLHandshakeException("untrusted").apply { initCause(CertificateException(CertPathValidatorException("no anchor"))) },
            SSLHandshakeException("expired").apply { initCause(CertPathValidatorException("expired")) },
            SSLPeerUnverifiedException("Hostname not verified"),
        )
        for (e in certificate) assertEquals("$e", SyncError.CERTIFICATE, code(e, online = true))
    }

    private suspend fun failure(url: HttpUrl, client: OkHttpClient = HealthLogApi.defaultClient()): ApiException.Offline =
        runCatching { HealthLogApi(client).version(url) }.exceptionOrNull() as ApiException.Offline

    private fun assertCertificate(e: ApiException.Offline) = assertTrue(e.stackTraceToString(), e.certificate)

    private fun serving(certificate: HeldCertificate, block: suspend (MockWebServer) -> Unit) = runTest {
        MockWebServer().use { server ->
            server.useHttps(HandshakeCertificates.Builder().heldCertificate(certificate).build().sslSocketFactory(), false)
            server.enqueue(MockResponse().setBody("{}"))
            block(server)
        }
    }

    @Test
    fun `a self-signed certificate`() = serving(HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()) {
        assertCertificate(failure(it.url("/")))
    }

    @Test
    fun `an expired one and one for another name, from an authority the app trusts`() {
        val authority = HeldCertificate.Builder().certificateAuthority(0).build()
        val trusting = HandshakeCertificates.Builder().addTrustedCertificate(authority.certificate).build()
        val client = OkHttpClient.Builder().sslSocketFactory(trusting.sslSocketFactory(), trusting.trustManager).build()
        val day = TimeUnit.DAYS.toMillis(1)
        val expired = HeldCertificate.Builder().signedBy(authority).addSubjectAlternativeName("localhost")
            .validityInterval(System.currentTimeMillis() - 9 * day, System.currentTimeMillis() - day).build()
        serving(expired) { assertCertificate(failure(it.url("/"), client)) }
        val elsewhere = HeldCertificate.Builder().signedBy(authority).addSubjectAlternativeName("other.example").build()
        serving(elsewhere) { assertCertificate(failure(it.url("/"), client)) }
    }

    @Test
    fun `a server that is off is not a certificate problem`() = runTest {
        val url = MockWebServer().run { start(); url("/").also { shutdown() } }
        assertFalse(failure(url).certificate)
    }
}

/** When a lasting connection problem turns into a notification. */
class ConnectionNoticeTest {
    private val hour = 3_600_000L
    private var notified: String? = null
    private var stored: String? = null
    private var success: Long? = null

    /** What the worker does after a failed run: asks first, then stores the code. */
    private fun failedRun(code: String, now: Long): Boolean {
        val say = SyncError.shouldNotify(code, notified, stored, success, now)
        if (say) notified = code
        stored = code
        return say
    }

    private fun synced(at: Long) {
        notified = null
        stored = null
        success = at
    }

    @Test
    fun `a certificate is said when a second run meets it, once`() {
        assertFalse(failedRun(SyncError.CERTIFICATE, hour))
        // Another problem in between: the count starts over.
        assertFalse(failedRun(SyncError.OFFLINE, 2 * hour))
        assertFalse(failedRun(SyncError.CERTIFICATE, 3 * hour))
        assertTrue(failedRun(SyncError.CERTIFICATE, 4 * hour))
        assertFalse(failedRun(SyncError.CERTIFICATE, 5 * hour))
    }

    @Test
    fun `an unreachable server is said a day after the last sync, once per outage`() {
        synced(0)
        assertFalse(failedRun(SyncError.SERVER_UNREACHABLE, 23 * hour))
        assertTrue(failedRun(SyncError.SERVER_UNREACHABLE, 24 * hour))
        assertFalse(failedRun(SyncError.OFFLINE, 25 * hour))
        assertFalse(failedRun(SyncError.SERVER_UNREACHABLE, 26 * hour))
        synced(27 * hour)
        assertFalse(failedRun(SyncError.SERVER_UNREACHABLE, 28 * hour))
        assertTrue(failedRun(SyncError.SERVER_UNREACHABLE, 51 * hour))
    }
}
