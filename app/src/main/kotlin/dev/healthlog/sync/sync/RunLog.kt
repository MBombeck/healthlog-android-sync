package dev.healthlog.sync.sync

import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.ZoneId

/**
 * One run that sent something: when it ended, whether the first import was
 * still going, what went out and what the server did with it. Runs that found
 * nothing new are not kept; the status card says when the last one was.
 */
@Serializable
data class RunEntry(
    val at: Long,
    val firstImport: Boolean,
    val sent: Int,
    val stored: Long,
    val skipped: Map<String, Long> = emptyMap(),
    /** See [Tally.partial]. */
    val partial: Long = 0,
)

/**
 * The newest record the app sent from one app (a package writing to Health
 * Connect), and the local days it sent one for, as epoch days, the last
 * [RunLog.SOURCE_DAYS] of them.
 */
@Serializable
data class SourceSeen(val newest: Long, val days: List<Long> = emptyList())

object RunLog {
    /** Runs the history keeps. */
    const val MAX_RUNS = 30

    /** Days per app the regularity check looks back over. */
    const val SOURCE_DAYS = 14

    /** An app quiet this long, after writing regularly, is named on the status card. */
    const val QUIET_MS = 48 * 3_600_000L

    /** After this long the app is no longer in use, a watch that was replaced for instance, and is named no more. */
    const val FORGOTTEN_MS = 14 * 24 * 3_600_000L

    /** Days of the week before its newest record an app must have written on to count as regular. */
    const val REGULAR_DAYS = 4

    /** [entry] in front, the oldest beyond [MAX_RUNS] dropped. */
    fun append(runs: List<RunEntry>, entry: RunEntry): List<RunEntry> = (listOf(entry) + runs).take(MAX_RUNS)

    /**
     * [known] with the newest record per app from one run. A time in the
     * future (an app's clock, a planned entry) counts as [now].
     */
    fun mergeSources(known: Map<String, SourceSeen>, run: Map<String, Long>, now: Long, zone: ZoneId): Map<String, SourceSeen> {
        val out = known.toMutableMap()
        for ((pkg, at) in run) {
            val t = minOf(at, now)
            val prior = out[pkg]
            val newest = maxOf(t, prior?.newest ?: Long.MIN_VALUE)
            val day = epochDay(t, zone)
            val days = ((prior?.days.orEmpty()) + day).distinct().sorted()
                .filter { it > epochDay(newest, zone) - SOURCE_DAYS }
            out[pkg] = SourceSeen(newest, days)
        }
        return out
    }

    /**
     * Apps that wrote on at least [REGULAR_DAYS] of the seven days up to their
     * newest record and have sent nothing for [QUIET_MS]: the app may have
     * stopped writing to Health Connect. Not after [FORGOTTEN_MS] any more.
     * Longest quiet first.
     */
    fun quiet(known: Map<String, SourceSeen>, now: Long, zone: ZoneId): List<Pair<String, Long>> =
        known.filter { (_, seen) ->
            val last = epochDay(seen.newest, zone)
            now - seen.newest in QUIET_MS..<FORGOTTEN_MS && seen.days.count { it > last - 7 } >= REGULAR_DAYS
        }.map { it.key to it.value.newest }.sortedBy { it.second }

    private fun epochDay(at: Long, zone: ZoneId): Long = Instant.ofEpochMilli(at).atZone(zone).toLocalDate().toEpochDay()
}
