package dev.healthlog.sync.api

import java.net.URI
import java.net.URLDecoder

/**
 * The pairing link the web app shows as a QR code:
 * `healthlog-sync://pair?server=<base url>&code=<one-time code>`, as the server builds it.
 * The system camera opens it, so the app needs no camera code of its own.
 */
data class PairingLink(val server: String, val code: String) {
    companion object {
        const val SCHEME = "healthlog-sync"

        fun parse(link: String): PairingLink? {
            val uri = runCatching { URI(link.trim()) }.getOrNull() ?: return null
            if (!uri.scheme.equals(SCHEME, ignoreCase = true) || uri.host != "pair") return null
            val params = uri.rawQuery.orEmpty().split('&')
                .mapNotNull { part ->
                    val i = part.indexOf('=')
                    if (i <= 0) null else part.substring(0, i) to URLDecoder.decode(part.substring(i + 1), "UTF-8")
                }
                .toMap()
            val server = params["server"]?.takeIf { it.isNotBlank() } ?: return null
            val code = params["code"]?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return PairingLink(server, code)
        }
    }
}
