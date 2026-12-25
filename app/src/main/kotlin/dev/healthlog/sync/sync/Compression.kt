package dev.healthlog.sync.sync

import dev.healthlog.sync.api.ApiException

/**
 * Whether the batches of a run go out compressed: [on] for a server that takes
 * it, until something on the way turns out to spoil the compressed body. The
 * batch then goes once more as it is, and when that works so do the rest.
 */
class Compression(private var on: Boolean) {
    suspend fun <T> send(request: suspend (gzip: Boolean) -> T): T {
        if (on) {
            try {
                return request(true)
            } catch (e: ApiException.Failed) {
                if (e.code != 400 && e.code != 415) throw e
            }
        }
        return request(false).also { on = false }
    }
}
