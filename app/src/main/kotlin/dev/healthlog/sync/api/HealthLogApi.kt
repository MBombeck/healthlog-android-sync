package dev.healthlog.sync.api

import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.KSerializer
import kotlinx.coroutines.withContext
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
import java.time.Duration
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

/** Why a call to the server did not succeed, in the terms the worker acts on. */
sealed class ApiException(message: String) : Exception(message) {
    /** 401: token revoked or expired. The user has to pair again. */
    class Unauthorized : ApiException("unauthorized")

    /** 429, 503 or another 5xx: try again later, after [retryAfterSeconds] if given. */
    class RetryLater(val code: Int, val retryAfterSeconds: Long?) : ApiException("retry later ($code)")

    /** Network failure before any response. */
    class Offline(cause: IOException) : ApiException(cause.message ?: "offline")

    /** Any other non-2xx, with the server's `meta.errorCode` when it sent one. Not retried automatically. */
    class Failed(val code: Int, val serverMessage: String?, val errorCode: String? = null) :
        ApiException(serverMessage ?: errorCode ?: "HTTP $code")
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
     */
    suspend fun batch(server: HttpUrl, token: String, request: BatchRequest, gzip: Boolean = false): BatchResponse {
        val body = encodeBatch(request)
        val builder = Request.Builder()
            .url(server.resolve(BATCH)!!)
            .header("Authorization", "Bearer $token")
            .header("Idempotency-Key", idempotencyKey(body))
        if (gzip) {
            builder.header("Content-Encoding", "gzip").post(gzipped(body).toRequestBody(JSON))
        } else {
            builder.post(body.toRequestBody(JSON))
        }
        val call = builder.build()
        return execute(call) { data(BatchResponse.serializer(), it) ?: BatchResponse() }
    }

    private suspend fun <T> execute(request: Request, parse: (String) -> T): T = withContext(Dispatchers.IO) {
        val response: Response = try {
            http.newCall(request).execute()
        } catch (e: IOException) {
            throw ApiException.Offline(e)
        }
        response.use {
            val text = it.body?.string().orEmpty()
            when {
                it.isSuccessful -> parse(text)
                it.code == 401 -> throw ApiException.Unauthorized()
                it.code == 429 || it.code >= 500 ->
                    throw ApiException.RetryLater(it.code, retryAfterSeconds(it.header("Retry-After")))
                else -> serverError(text).let { e -> throw ApiException.Failed(it.code, e?.message, e?.code) }
            }
        }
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

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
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
         * for an emulator talking to a local server.
         */
        fun parseServer(input: String, allowHttp: Boolean): HttpUrl? {
            val trimmed = input.trim().trimEnd('/')
            if (trimmed.isEmpty()) return null
            val withScheme = if ("://" in trimmed) trimmed else "https://$trimmed"
            val url = "$withScheme/".toHttpUrlOrNull() ?: return null
            if (url.scheme != "https" && !(allowHttp && url.scheme == "http")) return null
            return url
        }
    }
}
