package dev.healthlog.sync.sync

import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One run at a time, whichever request started it. A run that finds another at
 * work ends instead of waiting for it: Android counts a job that waits as one
 * that runs, and puts an app with more than ten long ones in a day into its
 * strictest bucket. The first import would have collected them by the hour.
 */
class Turn {
    private val lock = Mutex()
    private val asked = AtomicBoolean()

    @Volatile
    private var atWork: Job? = null

    /**
     * Runs [work], or returns null at once when another run is at work. With
     * [ask] something may have changed that the run at work has not seen: it
     * calls its [again] when it is done.
     */
    suspend fun <T : Any> take(ask: Boolean, again: suspend () -> Unit, work: suspend () -> T): T? {
        if (!lock.tryLock()) {
            if (!ask) return null
            asked.set(true)
            // The other one may have ended before it could see that.
            if (!lock.tryLock()) return null
        }
        // This run reads everything afresh, whoever asked for it.
        asked.set(false)
        try {
            return coroutineScope {
                atWork = coroutineContext.job
                work()
            }
        } finally {
            atWork = null
            lock.unlock()
            if (asked.getAndSet(false)) withContext(NonCancellable) { again() }
        }
    }

    /**
     * Ends the work of the run at work, which gets a [kotlinx.coroutines.CancellationException]
     * without being cancelled itself. What was asked of it meanwhile is dropped,
     * or the end of this run would start the next.
     */
    fun stop() {
        asked.set(false)
        atWork?.cancel()
    }
}
