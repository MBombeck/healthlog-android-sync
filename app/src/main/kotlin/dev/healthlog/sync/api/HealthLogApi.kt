package dev.healthlog.sync.api

import dev.healthlog.sync.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.KSerializer
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import okhttp3.Response
import java.io.IOException
import java.security.MessageDigest
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.time.Duration
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.coroutines.resumeWithException

/** Why a call to the server did not succeed, in the terms the worker acts on. */
sealed class ApiException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    /** 401 from HealthLog itself: token revoked or expired. The user has to pair again. */
    class Unauthorized : ApiException("unauthorized")

    /** 429, 503 or another 5xx: try again later, after [retryAfterSeconds] if given. */
    class RetryLater(val code: Int, val retryAfterSeconds: Long?) : ApiException("retry later ($code)")

    /** No whole answer: no network, no server at the address, or a [certificate] this phone does not accept. */
    class Offline(cause: IOException) : ApiException(cause.message ?: "offline", cause) {
        val certificate: Boolean = isCertificateProblem(cause)
    }

    /** Any other non-2xx, with the server's `meta.errorCode` when it sent one. Not retried automatically. */
    class Failed(val code: Int, val serverMessage: String?, val errorCode: String? = null) :
        ApiException(serverMessage ?: errorCode ?: "HTTP $code")
}

/**
 * Whether [e] is about the certificate itself (expired, unknown authority,
 * another host name). A handshake that merely broke off is an SSLException
 * too, so the exception types above it do not decide. A server with several
 * addresses is tried on each, and OkHttp keeps the failures of the others as
 * suppressed ones: IPv4 may refuse the certificate and IPv6 the connection.
 */
private fun isCertificateProblem(e: Throwable, depth: Int = 0): Boolean =
    e is CertificateException || e is CertPathValidatorException || e is SSLPeerUnverifiedException ||
        (depth < 10 && (listOfNotNull(e.cause) + e.suppressed).any { isCertificateProblem(it, depth + 1) })

/** The server as the user should recognise it: the host in its ASCII form, and the port when it is not the usual one. */
fun HttpUrl.hostLabel(): String {
    // OkHttp leaves out the brackets of an IPv6 address, and a port would read as part of it.
    val name = if (':' in host) "[$host]" else host
    return if (port == HttpUrl.defaultPort(scheme)) name else "$name:$port"
}

class HealthLogApi(
    private val http: OkHttpClient = defaultClient(),
) {
    /** GET /api/version, public. */
    suspend fun version(server: HttpUrl): VersionInfo {
        val call = Request.Builder().url(server.resolve(VERSION)!!).get().build()
        return execute(call) { data(VersionInfo.serializer(), it) ?: VersionInfo() }
    }

    suspend fun pair(server: HttpUrl, request: PairRequest): PairResponse {
        val body = WireJson.encodeToString(PairRequest.serializer(), request)
        val call = Request.Builder()
            .url(server.resolve(PAIR)!!)
            .post(body.toRequestBody(JSON))
            .build()
        return execute(call) { data(PairResponse.serializer(), it) ?: throw ApiException.Failed(200, "empty pair answer") }
    }

    suspend fun state(server: HttpUrl, token: String): StateResponse {
        val call = Request.Builder()
            .url(server.resolve(STATE)!!)
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        return execute(call) { data(StateResponse.serializer(), it) ?: StateResponse() }
    }

    /**
     * [gzip] compresses the body, for a server that lists the `gzip`
     * capability; heart-rate JSON shrinks about tenfold. The idempotency key
     * is the hash of the JSON either way, so a retry hits the same answer.
     * [again] asks for a new one: the server would hand out the first answer
     * to the same key without trying to store anything. [asked] does the same
     * for as long as the server asks for something again, see
     * [StateResponse.rereadKeys]: it wants what it had answered before.
     */
    suspend fun batch(
        server: HttpUrl,
        token: String,
        request: BatchRequest,
        gzip: Boolean = false,
        again: Int? = null,
        asked: String = "",
    ): BatchResponse {
        val body = encodeBatch(request)
        val call = Request.Builder()
            .url(server.resolve(BATCH)!!)
            .header("Authorization", "Bearer $token")
            .header("Idempotency-Key", idempotencyKey(asked + body) + again?.let { ":$it" }.orEmpty())
            .apply {
                if (gzip) header("Content-Encoding", "gzip").post(gzipped(body).toRequestBody(JSON)) else post(body.toRequestBody(JSON))
            }
            .build()
        return execute(call) { data(BatchResponse.serializer(), it) ?: BatchResponse() }
    }

    private suspend fun <T> execute(request: Request, parse: (String) -> T): T = withContext(Dispatchers.IO) {
        val (response, text) = try {
            answer(http.newCall(request))
        } catch (e: IOException) {
            throw ApiException.Offline(e)
        }
        when {
            response.isSuccessful -> try {
                parse(text)
            } catch (e: IllegalArgumentException) {
                // A login page of something in front of HealthLog, for instance.
                throw ApiException.Failed(response.code, "not an answer from HealthLog")
            }
            response.code == 401 && isEnvelope(text) -> throw ApiException.Unauthorized()
            response.code == 429 || response.code >= 500 ->
                throw ApiException.RetryLater(response.code, retryAfterSeconds(response.header("Retry-After")))
            else -> serverError(text).let { e -> throw ApiException.Failed(response.code, e?.message, e?.code) }
        }
    }

    /** The answer with its body. Ends [call] when the caller is cancelled: a paused import must not wait out a slow server. */
    private suspend fun answer(call: Call): Pair<Response, String> = suspendCancellableCoroutine { waiting ->
        waiting.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = waiting.resumeWithException(e)

            // The body still comes over the network, so it belongs to the call.
            override fun onResponse(call: Call, response: Response) =
                waiting.resumeWith(runCatching { response.use { it to it.body.string() } })
        })
    }

    companion object {
        /** [json] as one gzip stream. */
        fun gzipped(json: String): ByteArray {
            val out = ByteArrayOutputStream()
            GZIPOutputStream(out).use { it.write(json.toByteArray(Charsets.UTF_8)) }
            return out.toByteArray()
        }

        const val VERSION = "api/version"
        const val PAIR = "api/health-connect/pair"
        const val STATE = "api/health-connect/state"
        const val BATCH = "api/health-connect/batch"
        private val JSON = "application/json; charset=utf-8".toMediaType()

        /** Which version is speaking, for the server's log and for a server that has outgrown it. */
        private val USER_AGENT = "HealthLogSync/${BuildConfig.VERSION_NAME}"

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .addInterceptor { it.proceed(it.request().newBuilder().header("User-Agent", USER_AGENT).build()) }
            // Health data and the pairing code go to the address the user
            // entered and to no other, whatever answers there.
            .followRedirects(false)
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()

        /** `Retry-After` as seconds or as an HTTP date; null when absent or unreadable. */
        fun retryAfterSeconds(value: String?, now: Instant = Instant.now()): Long? {
            val v = value?.trim().orEmpty()
            if (v.isEmpty()) return null
            v.toLongOrNull()?.let { return it.coerceAtLeast(0) }
            val at = runCatching { ZonedDateTime.parse(v, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant() }.getOrNull()
                ?: return null
            return Duration.between(now, at).seconds.coerceAtLeast(0)
        }

        /** The `data` of an answer envelope; null for an empty body or `data: null`. */
        fun <T> data(serializer: KSerializer<T>, body: String): T? {
            if (body.isBlank()) return null
            return WireJson.decodeFromString(Envelope.serializer(serializer), body).data
        }

        fun encodeBatch(request: BatchRequest): String =
            WireJson.encodeToString(BatchRequest.serializer(), request)

        /**
         * Derived from the body, so a batch that is sent again after a crash
         * carries the same key. The server dedupes by record id either way.
         */
        fun idempotencyKey(body: String): String =
            MessageDigest.getInstance("SHA-256").digest(body.toByteArray())
                .joinToString("") { "%02x".format(it) }

        /**
         * Normalises what the user typed or the QR code carried into a base
         * URL ending in "/". HTTPS only; plain HTTP is accepted in debug builds
         * for an emulator talking to a local server. A user name in front of
         * the host is refused, because `known.example@other.example` reads as
         * the wrong server, and so are a query and a fragment.
         */
        fun parseServer(input: String, allowHttp: Boolean): HttpUrl? {
            val trimmed = input.trim().trimEnd('/')
            if (trimmed.isEmpty()) return null
            val withScheme = if ("://" in trimmed) trimmed else "https://$trimmed"
            val url = "$withScheme/".toHttpUrlOrNull() ?: return null
            if (url.scheme != "https" && !(allowHttp && url.scheme == "http")) return null
            if (url.username.isNotEmpty() || url.password.isNotEmpty()) return null
            if (url.query != null || url.fragment != null) return null
            return url
        }
    }
}
