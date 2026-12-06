package dev.healthlog.sync.screen

import dev.healthlog.sync.api.WireAggregate
import dev.healthlog.sync.api.WireApp
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

/** One usage event, reduced to what the day totals need. Times are epoch milliseconds. */
data class UsageEvent(val time: Long, val kind: Kind, val pkg: String = "", val cls: String = "") {
    enum class Kind {
        /** An activity came to the front (`ACTIVITY_RESUMED`, `MOVE_TO_FOREGROUND` before Android 10). */
        RESUMED,

        /** It left the front (`ACTIVITY_PAUSED`, `MOVE_TO_BACKGROUND`). */
        PAUSED,

        /** The screen went off or the phone shut down: nothing is in front any more. */
        SCREEN_OFF,

        /** The keyguard went away (`KEYGUARD_HIDDEN`). */
        UNLOCK,
    }
}

/** What the phone knows about an app: its name, if it can see it, and one of [ScreenTimeDays.CATEGORIES]. */
data class AppInfo(val label: String?, val category: String)

/**
 * Days of phone use from Android's usage events, as `SCREEN_TIME_DAY` items.
 *
 * An app is in front from its first resumed activity to the pause of its
 * last one. The time is split at local midnight in the phone's zone, so a day
 * that changes the clock is 23 or 25 hours long. An app still in front when
 * the events end (its process was killed, or the events stop at now) counts
 * up to the end of the day it came to the front, and today up to now.
 * Launchers, the system UI and this app are left out.
 */
object ScreenTimeDays {
    /** The closed set of category keys the server takes. */
    val CATEGORIES = listOf(
        "game", "audio", "video", "image", "social", "news", "maps", "productivity", "accessibility", "other",
    )

    const val MAX_APPS = 200
    const val MAX_MINUTES = 1_440
    const val MAX_EVENING_MINUTES = 180
    const val MAX_UNLOCKS = 5_000
    val EVENING_FROM: LocalTime = LocalTime.of(21, 0)

    /** The always-present system UI, never counted as use. */
    const val SYSTEM_UI = "com.android.systemui"

    /** `ApplicationInfo.category` to a key of [CATEGORIES]; undefined and unknown codes are "other". */
    fun category(code: Int): String = when (code) {
        0 -> "game" // CATEGORY_GAME
        1 -> "audio" // CATEGORY_AUDIO
        2 -> "video" // CATEGORY_VIDEO
        3 -> "image" // CATEGORY_IMAGE
        4 -> "social" // CATEGORY_SOCIAL
        5 -> "news" // CATEGORY_NEWS
        6 -> "maps" // CATEGORY_MAPS
        7 -> "productivity" // CATEGORY_PRODUCTIVITY
        8 -> "accessibility" // CATEGORY_ACCESSIBILITY, Android 12
        else -> "other"
    }

    private data class Session(val pkg: String, val start: Long, val end: Long)

    /**
     * One item per day of [days] up to today. A day without a single event is
     * left out: Android has no record of it any more, or the phone was off,
     * and a 0 would overwrite what the server may already hold. [appLevel]
     * adds the per-app list; without it no package or app name is in the item.
     */
    fun compute(
        events: List<UsageEvent>,
        days: List<LocalDate>,
        zone: ZoneId,
        now: Instant,
        excluded: Set<String>,
        appInfo: (String) -> AppInfo,
        appLevel: Boolean,
        computedAt: String = now.toString(),
    ): List<WireAggregate> {
        val nowMs = now.toEpochMilli()
        val today = now.atZone(zone).toLocalDate()
        val sorted = events.sortedBy { it.time }
        val sessions = sessions(sorted, excluded, zone, nowMs)
        return days.filter { it <= today }.mapNotNull { day ->
            val start = day.atStartOfDay(zone).toInstant().toEpochMilli()
            val dayEnd = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            val end = minOf(dayEnd, nowMs)
            val evening = ZonedDateTime.of(day, EVENING_FROM, zone).toInstant().toEpochMilli()

            val perApp = mutableMapOf<String, Long>()
            var eveningMs = 0L
            for (s in sessions) {
                val ms = overlap(s, start, end)
                if (ms > 0) perApp[s.pkg] = (perApp[s.pkg] ?: 0L) + ms
                eveningMs += overlap(s, evening, end)
            }
            val inDay = sorted.filter { it.time in start until end }
            if (inDay.isEmpty() && perApp.isEmpty()) return@mapNotNull null

            val categoryMs = mutableMapOf<String, Long>()
            perApp.forEach { (pkg, ms) ->
                val c = appInfo(pkg).category.takeIf { it in CATEGORIES } ?: "other"
                categoryMs[c] = (categoryMs[c] ?: 0L) + ms
            }
            val categories = CATEGORIES.mapNotNull { c ->
                val m = minutes(categoryMs[c] ?: 0L).coerceIn(0, MAX_MINUTES)
                if (m > 0) c to m else null
            }.toMap()
            val apps = if (!appLevel) null else perApp.entries
                .filter { it.value >= 60_000L }
                .sortedByDescending { it.value }
                .take(MAX_APPS)
                .map { (pkg, ms) ->
                    val info = appInfo(pkg)
                    WireApp(
                        packageName = pkg,
                        label = info.label?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_LABEL) ?: pkg,
                        category = info.category.takeIf { it in CATEGORIES } ?: "other",
                        minutes = minutes(ms).coerceIn(1, MAX_MINUTES),
                    )
                }
            WireAggregate(
                metric = WireAggregate.SCREEN_TIME,
                day = day.toString(),
                partial = day == today,
                computedAt = computedAt,
                totalMinutes = minutes(perApp.values.sum()).coerceIn(0, MAX_MINUTES),
                eveningMinutes = minutes(eveningMs).coerceIn(0, MAX_EVENING_MINUTES),
                unlocks = inDay.count { it.kind == UsageEvent.Kind.UNLOCK }.coerceIn(0, MAX_UNLOCKS),
                categories = categories,
                appLevel = appLevel,
                apps = apps,
            )
        }
    }

    /** Labels are what the app calls itself; a few are absurdly long. */
    private const val MAX_LABEL = 100

    private fun minutes(ms: Long): Int = Math.round(ms / 60_000.0).toInt()

    private fun overlap(s: Session, from: Long, to: Long): Long = maxOf(0L, minOf(s.end, to) - maxOf(s.start, from))

    /**
     * Time in front per app. Activities are tracked by class, so moving
     * between two screens of one app (the next resumes after the last one
     * paused, or before) is one stretch.
     */
    private fun sessions(sorted: List<UsageEvent>, excluded: Set<String>, zone: ZoneId, nowMs: Long): List<Session> {
        val out = mutableListOf<Session>()
        val open = mutableMapOf<String, Pair<Long, MutableSet<String>>>()
        fun close(pkg: String, at: Long) {
            val (start, _) = open.remove(pkg) ?: return
            if (at > start) out += Session(pkg, start, at)
        }
        for (e in sorted) {
            when (e.kind) {
                UsageEvent.Kind.RESUMED -> {
                    if (e.pkg.isEmpty() || e.pkg in excluded) continue
                    val cur = open[e.pkg]
                    if (cur == null) open[e.pkg] = e.time to mutableSetOf(e.cls) else cur.second += e.cls
                }
                UsageEvent.Kind.PAUSED -> {
                    val cur = open[e.pkg] ?: continue
                    cur.second -= e.cls
                    if (cur.second.isEmpty()) close(e.pkg, e.time)
                }
                UsageEvent.Kind.SCREEN_OFF -> open.keys.toList().forEach { close(it, e.time) }
                UsageEvent.Kind.UNLOCK -> Unit
            }
        }
        // Never paused: up to the end of the local day it began, or now.
        for (pkg in open.keys.toList()) {
            val start = open.getValue(pkg).first
            val day = Instant.ofEpochMilli(start).atZone(zone).toLocalDate()
            close(pkg, minOf(day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli(), nowMs))
        }
        return out
    }
}
