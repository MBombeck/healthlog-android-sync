package dev.healthlog.sync.sync

import dev.healthlog.sync.api.ApiException

/**
 * Keeps a run inside the requests a minute the server takes, and waits out a
 * short "come back later" on the spot. A run that ended there would lose more
 * than the wait: a first import with the app closed does not get its
 * foreground service back.
 *
 * All waits of a run together stay under [MOST_WAITING_MS], because WorkManager
 * stops a run in the background after ten minutes. A longer wait, or one
 * without a time, ends the run; see [SyncWorker.setback].
 */
class Pacer(
    requestsPerMinute: Int,
    private val clock: () -> Long = System::currentTimeMillis,
    private val sleep: suspend (Long) -> Unit,
) {
    // A tenth more than its share: the server counts its minute from when a
    // request arrives, and one that was slow to arrive starts that minute late.
    private val spacing = 66_000L / requestsPerMinute.coerceAtLeast(1)
    private var lastSent = 0L
    private var waited = 0L

    suspend fun <T> send(request: suspend () -> T): T {
        while (true) {
            // Never longer than that, also when the phone's clock was set back.
            val wait = minOf(lastSent + spacing - clock(), spacing)
            if (wait > 0) sleep(wait)
            lastSent = clock()
            try {
                return request()
            } catch (e: ApiException.RetryLater) {
                val asked = (e.retryAfterSeconds ?: throw e).coerceAtLeast(1) * 1_000
                if (waited + asked > MOST_WAITING_MS) throw e
                waited += asked
                sleep(asked)
            }
        }
    }

    companion object {
        const val MOST_WAITING_MS = 90_000L
    }
}
