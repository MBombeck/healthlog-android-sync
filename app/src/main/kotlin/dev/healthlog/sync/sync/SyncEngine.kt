package dev.healthlog.sync.sync

import dev.healthlog.sync.api.ApiException
import dev.healthlog.sync.api.BatchResponse
import dev.healthlog.sync.api.Phase
import dev.healthlog.sync.api.StateResponse
import dev.healthlog.sync.api.WireAggregate
import dev.healthlog.sync.api.WireRecord
import dev.healthlog.sync.health.HealthConnectSource
import dev.healthlog.sync.health.HealthSource
import dev.healthlog.sync.health.RecordKind
import dev.healthlog.sync.health.RecordEncoder
import dev.healthlog.sync.health.RecordKinds
import dev.healthlog.sync.health.SourceRecord
import dev.healthlog.sync.screen.ScreenTimeSource
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.IdentityHashMap
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive

data class RunResult(
    val records: Int,
    val aggregates: Int,
    val deletes: Int,
    /** Some backfill is left because the run hit its deadline. */
    val backfillPending: Boolean,
    /** Items the server refused one by one and that were dropped, see [RefusalBrake]. */
    val dropped: Int = 0,
    /** A change log was not read to its end because the run hit its deadline. */
    val changesPending: Boolean = false,
    /** What the server did with everything the run sent, live and first import together. */
    val answered: Tally = Tally(),
    /** Per app that wrote to Health Connect, the newest record the run sent from it, in epoch milliseconds. */
    val sources: Map<String, Long> = emptyMap(),
) {
    /** Work is left that a follow-up run should pick up soon. */
    val pending: Boolean get() = backfillPending || changesPending
}

/**
 * One sync run over the given types:
 *
 * 1. A type without a change token gets one first, before anything is read,
 *    so nothing written during the backfill is missed.
 * 2. The change log is drained page by page. The new token is stored only
 *    after the server accepted the batch. An expired token (unused for 30
 *    days) leads to a full read since the last good sync, then a fresh token.
 * 3. The history is read newest first in windows of the server's
 *    `backfillWindowDays` (a week) down to the oldest record (or the server's
 *    history limit), taking turns: every pass gives each unfinished type one
 *    window, so the latest week of every type is on the server before any
 *    type goes further back. The types share batches, so a type with a few
 *    records a week does not cost a request of its own. A type's progress is
 *    stored once the server has accepted the batch that carried its records,
 *    page by page, so a run that stops resumes where it was and a failed
 *    batch moves no type past what it held.
 *
 * Summed types go out as day totals. Heart rate older than the server's raw
 * window goes out as hourly means. A day the change log emptied of hydration
 * goes out as 0 ([RecordKind.clearsEmptyDays]).
 *
 * A type the server no longer lists starts over: its progress is forgotten,
 * so once the server lists it again its history is read from the beginning
 * ([forgetUnlisted]).
 *
 * [onBackfillPass] is told after every pass how many of the run's types have
 * their history complete, for the status screen.
 *
 * Days of phone use ([screenTime]) go out after the change logs, only when
 * the server lists `SCREEN_TIME_DAY` and the user allowed usage access; see
 * [sendScreenTime].
 *
 * [send] returns the server's answer, or null when there is none to read.
 * What it says about the backfill's items is counted per type ([Tally]) and
 * stored with the type's progress, so the count and the position move together:
 * a stored position counts exactly the records read before it. A batch can end
 * inside a type's pages; the answers to the records after the position wait
 * for the position that covers them, and are lost with it when a later batch
 * fails, because the next run sends those records again. A record sent in
 * parts counts once.
 */
class SyncEngine(
    private val source: HealthSource,
    private val store: SyncStore,
    private val send: suspend (Batch) -> BatchResponse?,
    private val clock: () -> Instant = Instant::now,
    private val zone: ZoneId = ZoneId.systemDefault(),
    private val onBackfillPass: suspend (done: Int, total: Int) -> Unit = { _, _ -> },
    private val screenTime: ScreenTimeSource? = null,
) {
    private var sentRecords = 0
    private var sentAggregates = 0
    private var sentDeletes = 0

    /**
     * The backfill's position per type, ahead of the store: what has been read
     * and handed to the batcher. The store follows once the server has the
     * records ([advance]).
     */
    private val working = mutableMapOf<String, TypeState>()

    /** The server's answer to each backfill item sent in this run, by the item itself, until [advance] counts it. */
    private val answered = IdentityHashMap<Any, Tally>()

    /** Per type, the backfill's records handed to the batcher since its last [advance], each as its parts. */
    private val handed = mutableMapOf<String, MutableList<List<Any>>>()

    /** Per type, what the run counted up to the position last given to the store, added to the stored counts there. */
    private val counted = mutableMapOf<String, Tally>()

    /** The run's answers and newest record per app, for [RunResult.answered] and [RunResult.sources]. */
    private var runAnswered = Tally()
    private val runSources = mutableMapOf<String, Long>()

    /**
     * [history] says whether the user allowed reading further back than 30
     * days; without it a read that reaches further is refused by Health Connect.
     */
    suspend fun run(kinds: List<RecordKind>, server: StateResponse, deadline: Instant, history: Boolean = true): RunResult {
        sentRecords = 0; sentAggregates = 0; sentDeletes = 0
        working.clear()
        answered.clear()
        handed.clear()
        counted.clear()
        runAnswered = Tally()
        runSources.clear()
        forgetUnlisted(server)
        healNutrition(server)
        rereadWorkouts(server)
        val skip = server.skipPackages.toSet()
        val brake = RefusalBrake({ batch ->
            // The one place that decides whether maker and model, and how a
            // record came about with a session's text, go out: a server that
            // does not announce them refuses the unknown key.
            val origin = if (server.takesOrigin) batch else batch.withoutOrigin()
            val detail = if (server.takesDetail) origin else origin.withoutDetail()
            val answer = send(if (server.takesWorkoutDetail) detail else detail.withoutWorkoutDetail())
            if (answer != null) {
                val each = Tally.each(batch, answer)
                each.forEach { (_, one) -> runAnswered += one }
                if (batch.phase == Phase.BACKFILL) each.forEach { (item, one) -> answered[item] = one }
            }
            for (record in batch.records) {
                val pkg = record.dataOrigin ?: continue
                val at = newestTime(record) ?: continue
                if (at > (runSources[pkg] ?: Long.MIN_VALUE)) runSources[pkg] = at
            }
            sentRecords += batch.records.size
            sentAggregates += batch.aggregates.size
            sentDeletes += batch.deletes.size
        })
        val batcher = Batcher(server.limits, brake::send)
        val ctx = Ctx(batcher, skip, server, deadline, history, brake::send)
        // Change logs first for every type, so recent data is never stuck
        // behind a long backfill.
        var changesPending = false
        for (kind in kinds) {
            ensureToken(kind)
            if (!drainChanges(kind, ctx)) {
                changesPending = true
                break
            }
        }
        ctx.batcher.flush()
        sendScreenTime(ctx)
        ctx.batcher.phase = Phase.BACKFILL
        // Out of time in the change logs: the types behind have no token yet,
        // and history is never read before the token is taken.
        val backfillPending = if (changesPending) {
            kinds.any { !store.load(it.name).backfillDone }
        } else {
            backfill(kinds, ctx)
        }
        return RunResult(
            sentRecords, sentAggregates, sentDeletes, backfillPending, brake.dropped, changesPending,
            runAnswered, runSources.toMap(),
        )
    }

    /** When a record ends, or was taken; null for a time that does not parse. */
    private fun newestTime(record: WireRecord): Long? =
        (record.endTime ?: record.time ?: record.startTime)?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }

    private class Ctx(
        val batcher: Batcher,
        val skip: Set<String>,
        val server: StateResponse,
        val deadline: Instant,
        val history: Boolean,
        /** The run's way to the server, past the [RefusalBrake]. */
        val send: suspend (Batch) -> Unit,
    )

    /**
     * Forgets token, cursor and progress of every type [server] does not list.
     * The server leaves a type out while its module is off, and a batch sent
     * then is answered `skipped`; a history marked read in that time would
     * stay empty for good once the module is switched on. Forgotten, the type
     * is read from its beginning when it is listed again, like a new one; the
     * server keeps each record once by its id. [server] is always a parsed
     * answer: a failed state request ends the run before it starts. An answer
     * that lists nothing at all is not taken as the server dropping every type.
     */
    private suspend fun forgetUnlisted(server: StateResponse) {
        if (server.wantedTypes.isEmpty() && server.wantedAggregates.isEmpty()) return
        for (kind in RecordKinds.all) {
            if (RecordKinds.wanted(kind, server)) continue
            if (store.load(kind.name) != TypeState()) store.save(kind.name, TypeState())
        }
        // Screen time switched off in HealthLog: once it is on again, the
        // week Android still holds goes out again.
        if (WireAggregate.SCREEN_TIME !in server.wantedAggregates && store.load(SCREEN_TIME_STATE) != TypeState()) {
            store.save(SCREEN_TIME_STATE, TypeState())
        }
    }

    /**
     * Reads meals and water again from their beginning when their history was
     * imported while the server's nutrients module was off. A server before
     * HealthLog 1.50.1 asked for both even then, answered every one
     * `skipped` (`nutrients_module_off`), and the phone took the history as
     * read; switching the module on later changed nothing. A server that
     * lists the type now takes it, so a type whose stored answers name that
     * reason is read again, as is a history read before the app kept answers
     * at all ([TypeState.counted] false), once. The server keeps each record
     * once by its id, so a history read twice adds nothing.
     *
     * An older server lists the type with the module still off, and would
     * answer the second read the same way; [NUTRITION_HEAL_STATE] holds when
     * the last such read began, and the evidence alone starts another only
     * after [NUTRITION_HEAL_AGAIN].
     */
    private suspend fun healNutrition(server: StateResponse) {
        val mark = store.load(NUTRITION_HEAL_STATE)
        val now = clock().toEpochMilli()
        var healed = false
        for (name in NUTRITION_TYPES) {
            val kind = RecordKinds.byName(name) ?: continue
            if (!RecordKinds.wanted(kind, server)) continue
            val st = store.load(name)
            if (st == TypeState()) continue
            val refused = (st.skipped[NUTRIENTS_MODULE_OFF] ?: 0L) > 0L
            val unknown = !st.counted && st.backfillDone && !mark.backfillDone
            val again = mark.lastSyncedAt?.let { now - it >= NUTRITION_HEAL_AGAIN.toMillis() } ?: true
            if (unknown || (refused && again)) {
                store.save(name, TypeState())
                healed = true
            }
        }
        if (healed || !mark.backfillDone) {
            store.save(
                NUTRITION_HEAL_STATE,
                mark.copy(backfillDone = true, lastSyncedAt = if (healed) now else mark.lastSyncedAt),
            )
        }
    }

    /**
     * Reads the workout history again, once, when the server first takes a
     * session's sums, curve and route (`workout-detail`, HealthLog 1.51).
     * Sessions sent before went out bare, and Health Connect hands a session
     * over again only when it changes, so without this they would keep only
     * their sport and times. The server finds each stored session by its id
     * and fills in the detail. [WORKOUT_DETAIL_STATE] remembers that it ran.
     */
    private suspend fun rereadWorkouts(server: StateResponse) {
        if (!server.takesWorkoutDetail) return
        if (store.load(WORKOUT_DETAIL_STATE).backfillDone) return
        if (store.load(RecordEncoder.EXERCISE) != TypeState()) store.save(RecordEncoder.EXERCISE, TypeState())
        store.save(WORKOUT_DETAIL_STATE, TypeState(backfillDone = true))
    }

    /**
     * Days of phone use: every day since the last one the server has whole,
     * at most [SCREEN_TIME_DAYS] back, which is about what Android keeps, and
     * today as `partial`. Today goes out on every run and the server
     * overwrites it. The day the server has whole moves once it answered, like
     * a change token. Switching app names on or off sends the whole week
     * again, so no day keeps names the user took back.
     *
     * Nothing at all for a server that does not list `SCREEN_TIME_DAY` (1.50
     * and older, or the module off), or without usage access.
     *
     * The days go in a batch of their own, so a server that refuses them
     * holds back neither the change logs nor the first import; the next run
     * sends them again.
     */
    private suspend fun sendScreenTime(ctx: Ctx) {
        val source = screenTime ?: return
        if (WireAggregate.SCREEN_TIME !in ctx.server.wantedAggregates || !source.granted()) return
        val now = clock()
        val today = now.atZone(zone).toLocalDate()
        val appLevel = source.appLevel()
        val st = store.load(SCREEN_TIME_STATE)
        val whole = st.completeThrough?.let { runCatching { LocalDate.parse(it) }.getOrNull() }?.takeIf { st.appLevel == appLevel }
        var first = today.minusDays(SCREEN_TIME_DAYS)
        if (whole != null && whole >= first) first = whole.plusDays(1)
        // A clock set back must still send today.
        if (first > today) first = today
        val days = generateSequence(first) { it.plusDays(1) }.takeWhile { it <= today }.toList()
        val items = source.days(days, zone, now, appLevel)
        val batcher = Batcher(ctx.server.limits, ctx.send)
        val done = today.minusDays(1)
        try {
            items.forEach { batcher.add(it) }
            batcher.afterSent { store.save(SCREEN_TIME_STATE, st.copy(completeThrough = done.toString(), appLevel = appLevel)) }
            batcher.flush()
        } catch (e: ApiException.Failed) {
            if (e.code !in RefusalBrake.SPLITTABLE) throw e
        }
    }

    private suspend fun ensureToken(kind: RecordKind) {
        val st = store.load(kind.name)
        if (st.changesToken != null) return
        val token = source.changesToken(kind)
        val now = clock()
        store.save(
            kind.name,
            st.copy(
                changesToken = token,
                lastSyncedAt = now.toEpochMilli(),
                backfillCursor = st.backfillCursor ?: startOfDay(now.plus(Duration.ofDays(1))).toEpochMilli(),
            ),
        )
    }

    /** @return false when the run's time was up before the change log was read to its end. */
    private suspend fun drainChanges(kind: RecordKind, ctx: Ctx): Boolean {
        var st = store.load(kind.name)
        var token = st.changesToken ?: return true
        while (true) {
            val page = source.changes(kind, token)
            val now = clock()
            if (page.expired) {
                val fresh = source.changesToken(kind)
                var since = Instant.ofEpochMilli(st.lastSyncedAt ?: now.toEpochMilli()).minus(Duration.ofHours(1))
                // Without the history permission Health Connect refuses a read
                // that reaches further back than 30 days. The fresh token would
                // then never be stored and the type would stay stuck for good.
                if (!ctx.history) {
                    val reach = now.minus(REACH_WITHOUT_HISTORY)
                    // Day totals are asked from the start of a local day, so
                    // they begin with the first day that lies inside the reach.
                    if (since < reach) since = if (kind.summed) startOfDay(reach.plus(Duration.ofDays(1))) else reach
                }
                readRange(kind, ctx, since, now)
                ctx.batcher.flush()
                store.save(kind.name, st.copy(changesToken = fresh, lastSyncedAt = now.toEpochMilli()))
                return true
            }
            if (kind.summed) {
                val days = page.upserts.flatMap { localDays(it.wire, zone) }.toMutableSet()
                // A deletion carries only the id, so the day it touched is
                // unknown; recount the last week, which covers nearly all edits.
                if (page.deletions.isNotEmpty()) {
                    val today = now.atZone(zone).toLocalDate()
                    (0L..6L).forEach { days += today.minusDays(it) }
                }
                for (run in contiguousRuns(days)) {
                    dayTotals(kind, run.first(), run.last(), clearEmpty = true).forEach { ctx.batcher.add(it) }
                }
            } else {
                page.upserts.filter { it.wire.dataOrigin !in ctx.skip }.forEach { ctx.batcher.add(detailed(it, ctx)) }
                page.deletions.forEach { ctx.batcher.delete(it) }
            }
            ctx.batcher.flush()
            st = st.copy(
                changesToken = page.nextToken,
                lastSyncedAt = if (page.hasMore) st.lastSyncedAt else now.toEpochMilli(),
            )
            store.save(kind.name, st)
            token = page.nextToken
            if (!page.hasMore) return true
            // A long change log (weeks without a run) must not run into
            // WorkManager's ten minutes. The token is stored per page, so the
            // next run carries on from here.
            if (clock() >= ctx.deadline) return false
        }
    }

    private enum class Step { DONE, MORE, OUT_OF_TIME }

    /**
     * The history of all types, taking turns: each pass reads one window of
     * every type that is not done, newest first. Reading one type to the
     * beginning before the next starts left the latest days of the later
     * types empty for hours.
     *
     * @return true when some backfill is left.
     */
    private suspend fun backfill(kinds: List<RecordKind>, ctx: Ctx): Boolean {
        var open = kinds.filter { !store.load(it.name).backfillDone }
        while (open.isNotEmpty()) {
            val next = mutableListOf<RecordKind>()
            for (kind in open) {
                when (backfillWindow(kind, ctx)) {
                    Step.DONE -> Unit
                    Step.MORE -> next += kind
                    Step.OUT_OF_TIME -> {
                        ctx.batcher.flush()
                        return true
                    }
                }
            }
            // One partial batch per pass at most, and the stored progress
            // catches up with the pass before the status screen hears of it.
            ctx.batcher.flush()
            onBackfillPass(kinds.size - next.size, kinds.size)
            open = next
        }
        return false
    }

    /** The backfill's own position of [kind]: ahead of the store while records wait in the batcher. */
    private suspend fun current(kind: RecordKind): TypeState = working[kind.name] ?: store.load(kind.name)

    /**
     * Moves [kind]'s position to [st] now, and in the store once the server
     * has every record read before it, counting the answers to the records
     * handed since the last position and no others.
     */
    private suspend fun advance(kind: RecordKind, ctx: Ctx, st: TypeState) {
        working[kind.name] = st
        val records = handed.remove(kind.name).orEmpty()
        ctx.batcher.afterSent {
            val sum = records.mapNotNull { parts -> Tally.once(parts.mapNotNull { answered.remove(it) }) }
                .fold(counted[kind.name] ?: Tally(), Tally::plus)
            counted[kind.name] = sum
            store.save(kind.name, st.counting(sum))
        }
    }

    /** An exercise session with its sums and heart-rate curve, for a server that takes them; anything else as it is. */
    private suspend fun detailed(record: SourceRecord, ctx: Ctx): SourceRecord =
        if (record.wire.type == RecordEncoder.EXERCISE && ctx.server.takesWorkoutDetail) source.workoutDetail(record) else record

    /** Hands [record] to the batcher; in the backfill, its parts are kept for [advance] to count. */
    private suspend fun hand(kind: RecordKind, ctx: Ctx, record: SourceRecord) {
        val parts = ctx.batcher.add(detailed(record, ctx))
        if (ctx.batcher.phase == Phase.BACKFILL) handed.getOrPut(kind.name) { mutableListOf() }.add(parts)
    }

    private suspend fun hand(kind: RecordKind, ctx: Ctx, aggregate: WireAggregate) {
        ctx.batcher.add(aggregate)
        if (ctx.batcher.phase == Phase.BACKFILL) handed.getOrPut(kind.name) { mutableListOf() }.add(listOf(aggregate))
    }

    /** One window of one type's history, from its stored cursor back. */
    private suspend fun backfillWindow(kind: RecordKind, ctx: Ctx): Step {
        var st = current(kind)
        if (st.backfillDone) return Step.DONE
        if (clock() >= ctx.deadline) return Step.OUT_OF_TIME
        val now = clock()

        if (st.backfillFloor == null) {
            val earliest = source.earliest(kind)
            if (earliest == null) {
                advance(kind, ctx, st.copy(backfillDone = true, backfillPageToken = null, counted = true))
                return Step.DONE
            }
            val limit = ctx.server.historyFrom?.let(Instant::parse)
            val floor = startOfDay(listOfNotNull(earliest, limit).max())
            // The backfill starts here, so its counts start here too.
            st = st.copy(backfillFloor = floor.toEpochMilli(), counted = true)
            advance(kind, ctx, st)
        }

        val floor = Instant.ofEpochMilli(st.backfillFloor!!)
        val rawHeartRateFrom = ctx.server.rawHeartRateFrom?.let(Instant::parse)
            ?: now.minus(Duration.ofDays(ctx.server.rawHeartRateDays.toLong()))
        val windowDays = ctx.server.limits.backfillWindowDays.coerceIn(1, 31).toLong()
        val cursor = Instant.ofEpochMilli(st.backfillCursor ?: startOfDay(now.plus(Duration.ofDays(1))).toEpochMilli())

        // Oxygen saturation before this goes out as hourly means, as heart rate does.
        val rawOxygenFrom = if (kind.isOxygen) ctx.server.hourlyOxygenBefore?.let(Instant::parse) else null
        val rawFrom = if (kind.isHeartRate) rawHeartRateFrom else rawOxygenFrom

        if (cursor > floor) {
            var start = maxOf(cursor.atZone(zone).minusDays(windowDays).toInstant(), floor)
            if (rawFrom != null && cursor > rawFrom && start < rawFrom) start = rawFrom
            // A half-read window resumes with the bounds its page token belongs to.
            if (st.backfillPageToken != null) st.backfillWindowStart?.let { start = Instant.ofEpochMilli(it) }

            // Raw pages count as they go; totals and hourly means with the window.
            val windowSent = when {
                kind.summed -> sendDays(kind, ctx, start, cursor)
                kind.isHeartRate && cursor <= rawHeartRateFrom ->
                    source.hourlyHeartRate(start, cursor).onEach { hand(kind, ctx, it) }.size
                rawOxygenFrom != null && cursor <= rawOxygenFrom ->
                    hourlyOxygen(kind, ctx, start, cursor).onEach { hand(kind, ctx, it) }.size
                else -> {
                    var pageToken = st.backfillPageToken
                    do {
                        val page = source.read(kind, start, cursor, pageToken)
                        val records = page.records.filter { it.wire.dataOrigin !in ctx.skip }
                        records.forEach { hand(kind, ctx, it) }
                        pageToken = page.nextPageToken
                        st = st.copy(
                            backfillPageToken = pageToken,
                            backfillWindowStart = start.toEpochMilli(),
                            backfillSent = st.backfillSent + records.size,
                        )
                        advance(kind, ctx, st)
                        if (pageToken != null && clock() >= ctx.deadline) return Step.OUT_OF_TIME
                    } while (pageToken != null)
                    0
                }
            }
            st = st.copy(
                backfillCursor = start.toEpochMilli(),
                backfillPageToken = null,
                backfillWindowStart = null,
                backfillSent = st.backfillSent + windowSent,
            )
            advance(kind, ctx, st)
            if (start > floor) return Step.MORE
        }
        advance(kind, ctx, st.copy(backfillDone = true, backfillPageToken = null))
        return Step.DONE
    }

    /**
     * Oxygen saturation in [start, end) as hourly mean, min and max, folded
     * here because Health Connect has no aggregate for it: the server keeps
     * these hours as such anyway, so sending every reading would only have it
     * fold them again. An hour is the local hour in the reading's own offset.
     */
    private suspend fun hourlyOxygen(kind: RecordKind, ctx: Ctx, start: Instant, end: Instant): List<WireAggregate> {
        class Hour(val local: LocalDateTime, val offset: Int, var sum: Double = 0.0, var n: Int = 0, var min: Double = Double.MAX_VALUE, var max: Double = -Double.MAX_VALUE)
        val hours = sortedMapOf<String, Hour>()
        var pageToken: String? = null
        do {
            val page = source.read(kind, start, end, pageToken)
            for (r in page.records) {
                if (r.wire.dataOrigin in ctx.skip) continue
                val pct = r.wire.fields?.get("percentage")?.jsonPrimitive?.doubleOrNull ?: continue
                val at = r.wire.time?.let(Instant::parse) ?: continue
                val offset = r.wire.zoneOffsetSeconds ?: zone.rules.getOffset(at).totalSeconds
                val local = LocalDateTime.ofEpochSecond(at.epochSecond, 0, ZoneOffset.ofTotalSeconds(offset)).truncatedTo(ChronoUnit.HOURS)
                val h = hours.getOrPut("$local/$offset") { Hour(local, offset) }
                h.sum += pct; h.n++; h.min = minOf(h.min, pct); h.max = maxOf(h.max, pct)
            }
            pageToken = page.nextPageToken
        } while (pageToken != null)
        return hours.values.map { WireAggregate.hourlyOxygen(it.local, it.offset, it.sum / it.n, it.min, it.max) }
    }

    /** Everything of one type in [start, end), used after a token expired. */
    private suspend fun readRange(kind: RecordKind, ctx: Ctx, start: Instant, end: Instant) {
        if (kind.summed) {
            sendDays(kind, ctx, start, end, clearEmpty = true)
            return
        }
        var pageToken: String? = null
        do {
            val page = source.read(kind, start, end, pageToken)
            page.records.filter { it.wire.dataOrigin !in ctx.skip }.forEach { ctx.batcher.add(detailed(it, ctx)) }
            pageToken = page.nextPageToken
        } while (pageToken != null)
    }

    /** @return how many day totals went to the batcher. */
    private suspend fun sendDays(kind: RecordKind, ctx: Ctx, start: Instant, end: Instant, clearEmpty: Boolean = false): Int {
        val from = start.atZone(zone).toLocalDate()
        val to = end.minusMillis(1).atZone(zone).toLocalDate()
        if (to < from) return 0
        return dayTotals(kind, from, to, clearEmpty).onEach { hand(kind, ctx, it) }.size
    }

    /**
     * Health Connect's day totals for [from, to]. With [clearEmpty], a type that
     * [clears empty days][RecordKind.clearsEmptyDays] also gets a 0 for every
     * day in the range that has no total, because a change emptied it.
     */
    private suspend fun dayTotals(kind: RecordKind, from: LocalDate, to: LocalDate, clearEmpty: Boolean): List<WireAggregate> {
        val totals = source.dailyTotals(kind, from, to)
        if (!clearEmpty || !kind.clearsEmptyDays) return totals
        val metric = HealthConnectSource.dailyMetric(kind)?.first ?: return totals
        return withEmptyDays(totals, metric, from, to, clock().toString())
    }

    private fun startOfDay(instant: Instant): Instant =
        instant.atZone(zone).toLocalDate().atStartOfDay(zone).toInstant()

    companion object {
        /** How far back Health Connect lets the app read without the history permission. */
        val REACH_WITHOUT_HISTORY: Duration = Duration.ofDays(30)

        /** Where the store keeps the screen-time position, next to the record types. */
        const val SCREEN_TIME_STATE = "ScreenTime"

        /** Where the store keeps that the workout history was read again for `workout-detail` ([rereadWorkouts]). */
        const val WORKOUT_DETAIL_STATE = "WorkoutDetail"

        /** Where the store keeps whether, and when, meals and water were last read again ([healNutrition]). */
        const val NUTRITION_HEAL_STATE = "NutritionHeal"

        /** The server's reason for a meal or water it did not take while the nutrients module was off. */
        const val NUTRIENTS_MODULE_OFF = "nutrients_module_off"

        /** The record types the nutrients module decides on. */
        val NUTRITION_TYPES = listOf("NutritionRecord", "HydrationRecord")

        /** How long a read again on the evidence of a refused answer waits for the next. */
        val NUTRITION_HEAL_AGAIN: Duration = Duration.ofDays(7)

        /** Completed days read back on the first run; Android keeps its usage events about a week. */
        const val SCREEN_TIME_DAYS = 7L

        /**
         * Local days a record touches, in the record's own offset when it has
         * one, else in [zone]. A span that ends exactly at midnight touches the
         * next day too; recounting it costs one more total, never a wrong one.
         */
        fun localDays(r: WireRecord, zone: ZoneId): List<LocalDate> {
            fun day(iso: String?, offset: Int?): LocalDate? {
                val t = iso?.let(Instant::parse) ?: return null
                val z: ZoneId = offset?.let { ZoneOffset.ofTotalSeconds(it) } ?: zone
                return t.atZone(z).toLocalDate()
            }
            val start = day(r.startTime ?: r.time, r.startZoneOffsetSeconds ?: r.zoneOffsetSeconds) ?: return emptyList()
            val end = day(r.endTime, r.endZoneOffsetSeconds) ?: start
            return generateSequence(start) { it.plusDays(1) }.takeWhile { it <= end }.take(400).toList()
        }

        /** [totals] plus a 0 of [metric] for each day in [from, to] that has none. */
        fun withEmptyDays(
            totals: List<WireAggregate>,
            metric: String,
            from: LocalDate,
            to: LocalDate,
            computedAt: String,
        ): List<WireAggregate> {
            val have = totals.mapNotNull { it.day }.toSet()
            val zeros = generateSequence(from) { it.plusDays(1) }.takeWhile { it <= to }
                .filter { it.toString() !in have }
                .map { WireAggregate.dayTotal(metric, it, 0.0, computedAt) }
                .toList()
            return totals + zeros
        }

        /** Sorted runs of consecutive days, so each run is one aggregate call. */
        fun contiguousRuns(days: Set<LocalDate>): List<List<LocalDate>> {
            val runs = mutableListOf<MutableList<LocalDate>>()
            for (d in days.sorted()) {
                val last = runs.lastOrNull()
                if (last != null && last.last().plusDays(1) == d) last += d else runs += mutableListOf(d)
            }
            return runs
        }
    }
}
