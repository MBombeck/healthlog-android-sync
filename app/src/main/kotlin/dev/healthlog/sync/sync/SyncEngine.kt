package dev.healthlog.sync.sync

import dev.healthlog.sync.api.ApiException
import dev.healthlog.sync.api.BatchResponse
import dev.healthlog.sync.api.Phase
import dev.healthlog.sync.api.StateResponse
import dev.healthlog.sync.api.WireAggregate
import dev.healthlog.sync.api.WireRecord
import dev.healthlog.sync.api.WireRoutePoint
import dev.healthlog.sync.health.HealthConnectErrors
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
import kotlinx.coroutines.CancellationException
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
    /** Health Connect is handing out GPS tracks and there are more to fetch. */
    val routesPending: Boolean = false,
    /** Types Health Connect could not read for a reason of their own; the run went on without them. */
    val unreadable: Set<String> = emptySet(),
    /** The server could not take the days of phone use just now; the run went on without them. */
    val screenTimeOpen: Boolean = false,
) {
    /** Work is left that a follow-up run should pick up soon. */
    val pending: Boolean get() = backfillPending || changesPending || routesPending
}

/**
 * One sync run over the given types:
 *
 * 1. A type without a change token gets one first, before anything is read,
 *    so nothing written during the backfill is missed.
 * 2. The change log is drained page by page. The types share batches, and a
 *    new token is stored only after the server accepted what was read before
 *    it. A summed type sends nothing until its log is read, so between its
 *    pages the token is stored with the days to count ([TypeState.daysToCount]).
 *    An expired token (unused for 30 days) is replaced by a fresh one, and
 *    the history is read again as in step 3, sending what was written since
 *    the last good sync.
 * 3. The history is read newest first in windows, the first one the server's
 *    `backfillWindowDays` (a week), down to the oldest record (or the server's
 *    history limit), taking turns: every pass gives each unfinished type one
 *    window, so the latest week of every type is on the server before any
 *    type goes further back. After a window that fit into one page the next
 *    is twice as long ([stretch]), because Health Connect meters reads and
 *    not records. The types share batches, so a type with a few records a
 *    week does not cost a request of its own. A type's progress is
 *    stored once the server has accepted the batch that carried its records,
 *    page by page, so a run that stops resumes where it was and a failed
 *    batch moves no type past what it held.
 *
 * A type Health Connect cannot read (one broken record is enough) is left out
 * of the run and named in [RunResult.unreadable]; the others go on. When Health
 * Connect stops answering altogether, what was read before still goes out.
 *
 * Summed types go out as day totals. Heart rate older than the server's raw
 * window goes out as hourly means. A deletion comes without its day, so the
 * last thirty days are counted again ([recountFrom]); a day without water is
 * cleared on the server ([dayTotals]). Neither these nor a history read a
 * second time touch what this phone does not know whole ([secondFloor]).
 *
 * A history read without the history permission is read further back once the
 * permission is there ([extendHistory]).
 *
 * A workout is looked at again for two days, because its heart rate, energy
 * and distance often reach Health Connect after it ([sendLateDetail]), and
 * its GPS track goes out when Health Connect hands it over ([sendOpenRoutes]).
 * [sharedRoutes] are the tracks the user gave for a single workout, by id;
 * one is taken out once the server has it.
 *
 * A type the server no longer lists starts over: its progress is forgotten,
 * so once the server lists it again its history is read from the beginning
 * ([forgetUnlisted]).
 *
 * A server that lost readings, or turned them away and wants them now, asks for
 * the type once more ([takeRereads]).
 *
 * [ledger] is what this phone sent for each day total and meal, which a
 * server that asks for it needs to make one smaller ([Replacing]).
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
    source: HealthSource,
    private val store: SyncStore,
    private val send: suspend (Batch) -> BatchResponse?,
    private val clock: () -> Instant = Instant::now,
    private val zone: ZoneId = ZoneId.systemDefault(),
    private val onBackfillPass: suspend (done: Int, total: Int) -> Unit = { _, _ -> },
    private val screenTime: ScreenTimeSource? = null,
    private val sharedRoutes: MutableMap<String, List<WireRoutePoint>> = mutableMapOf(),
    private val ledger: SentLedger = InMemorySentLedger(),
) {
    private val source: HealthSource = MarkedSource(source)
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

    /** Per type, how many of the server's windows its next one spans: doubled after each that fit into one page. */
    private val stretch = mutableMapOf<String, Int>()

    /** See [RunResult.unreadable]. */
    private val unreadable = mutableSetOf<String>()

    /** See [RunResult.screenTimeOpen]. */
    private var screenTimeOpen = false

    /** What the store holds under [WORKOUT_FOLLOW_STATE], and the sessions of the batch being filled. */
    private var followed = TypeState()
    private val sentSessions = mutableListOf<SourceRecord>()

    /**
     * [history] says whether the user allowed reading further back than 30
     * days; without it Health Connect refuses a read that reaches further, or
     * leaves the older records out without saying so. [workoutTypes] are the
     * types a workout's detail can be read from, see [rereadWorkouts].
     */
    suspend fun run(
        kinds: List<RecordKind>,
        server: StateResponse,
        deadline: Instant,
        history: Boolean = true,
        workoutTypes: Set<String> = emptySet(),
    ): RunResult {
        sentRecords = 0; sentAggregates = 0; sentDeletes = 0
        working.clear()
        answered.clear()
        handed.clear()
        counted.clear()
        runAnswered = Tally()
        runSources.clear()
        sentSessions.clear()
        stretch.clear()
        unreadable.clear()
        screenTimeOpen = false
        forgetUnlisted(server)
        settleHistories()
        takeRereads(kinds, server)
        healNutrition(server)
        rereadWorkouts(kinds, server, workoutTypes)
        followed = store.load(WORKOUT_FOLLOW_STATE)
        val started = clock()
        val skip = server.skipPackages.toSet()
        val replacing = Replacing(ledger, server, wholeFrom = if (history) null else firstWholeDay(started), send)
        val brake = RefusalBrake({ batch ->
            // The one place that decides whether maker and model, and how a
            // record came about with a session's text, go out: a server that
            // does not announce them refuses the unknown key.
            val origin = if (server.takesOrigin) batch else batch.withoutOrigin()
            val detail = if (server.takesDetail) origin else origin.withoutDetail()
            val answer = replacing.send(if (server.takesWorkoutDetail) detail else detail.withoutWorkoutDetail())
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
        val (changesPending, backfillPending, routesPending) = try {
            read(kinds, ctx, started)
        } catch (e: SourceFailed) {
            // What was read before is good, and so is the progress that goes with it.
            ctx.batcher.flush()
            throw e.error
        }
        return RunResult(
            sentRecords, sentAggregates, sentDeletes, backfillPending, brake.dropped, changesPending,
            runAnswered, runSources.toMap(), routesPending, unreadable.toSet(), screenTimeOpen,
        )
    }

    /** @return what is left over: changes, history, GPS tracks. */
    private suspend fun read(kinds: List<RecordKind>, ctx: Ctx, started: Instant): Triple<Boolean, Boolean, Boolean> {
        // Change logs first for every type, so recent data is never stuck
        // behind a long backfill.
        var changesPending = false
        for (kind in kinds) {
            val whole = apart(kind.name) {
                ensureToken(kind)
                drainChanges(kind, ctx)
            }
            if (whole == false) {
                changesPending = true
                break
            }
        }
        ctx.batcher.flush()
        if (!changesPending) apart(RecordEncoder.EXERCISE) { sendLateDetail(readable(kinds), ctx, started) }
        sendScreenTime(ctx, alone = kinds.isEmpty())
        extendHistory(kinds, ctx.history)
        ctx.batcher.phase = Phase.BACKFILL
        // Out of time in the change logs: the types behind have no token yet,
        // and history is never read before the token is taken.
        val backfillPending = if (changesPending) {
            kinds.any { !store.load(it.name).backfillDone }
        } else {
            backfill(kinds, ctx)
        }
        val routesPending = !changesPending && !backfillPending && apart(RecordEncoder.EXERCISE) { sendOpenRoutes(readable(kinds), ctx) } == true
        return Triple(changesPending, backfillPending, routesPending)
    }

    private fun readable(kinds: List<RecordKind>) = kinds.filter { it.name !in unreadable }

    /**
     * Runs [block], which reads [type]. When Health Connect cannot read just
     * this type, for instance because a record in it breaks its own rules, the
     * type is left out for this run and null comes back. A refused permission,
     * a spent quota or a Health Connect that does not answer concerns every
     * type and ends the run.
     */
    private suspend fun <T> apart(type: String, block: suspend () -> T): T? = try {
        block()
    } catch (e: SourceFailed) {
        if (e.error is SecurityException || HealthConnectErrors.classify(e.error) != null) throw e
        unreadable += type
        null
    }

    /** When a record ends, or was taken; null for a time that does not parse. */
    private fun newestTime(record: WireRecord): Long? =
        millis(record.endTime ?: record.time ?: record.startTime)

    /** [iso] in epoch milliseconds; null for a time that does not parse. */
    private fun millis(iso: String?): Long? = iso?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }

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
            if (store.load(kind.name) == TypeState()) continue
            store.save(kind.name, TypeState())
            ledger.forget(HealthConnectSource.dailyMetric(kind)?.first ?: kind.name)
        }
        // Screen time switched off in HealthLog: once it is on again, the
        // week Android still holds goes out again.
        if (WireAggregate.SCREEN_TIME !in server.wantedAggregates && store.load(SCREEN_TIME_STATE) != TypeState()) {
            store.save(SCREEN_TIME_STATE, TypeState())
        }
        if (RecordEncoder.EXERCISE !in server.wantedTypes && store.load(WORKOUT_FOLLOW_STATE) != TypeState()) {
            store.save(WORKOUT_FOLLOW_STATE, TypeState())
        }
    }

    /**
     * Opens the history of every type the server asks for again
     * ([StateResponse.rereads]), down to where it asks from. The change token
     * stays, and so does every other type.
     *
     * The request's key is stored in the same write that opens the history, so
     * a run that ends right after neither forgets the request nor takes it
     * twice, and the read goes on from its stored position like any other. A
     * type whose history is still being read is taken once that is done: a
     * server that asked with a new key every time could otherwise keep it from
     * ever ending. One that has not begun is about to be read as a whole
     * anyway. A type the app may not read keeps its request until it may.
     *
     * Of the days of phone use, all that Android still holds goes out again.
     */
    private suspend fun takeRereads(kinds: List<RecordKind>, server: StateResponse) {
        for (kind in kinds) {
            val asked = listOfNotNull(kind.name, HealthConnectSource.dailyMetric(kind)?.first).mapNotNull { server.rereads[it] }.filter { it.key.isNotEmpty() }
            if (asked.isEmpty()) continue
            val key = asked.joinToString(" ") { it.key }
            val st = store.load(kind.name)
            if (st.rereadKey == key) continue
            if (st.backfillDone) {
                // The whole history when one of them does not say from where.
                val from = asked.minOf { millis(it.from) ?: 0L }
                store.save(kind.name, st.again(dayAfter(clock())).copy(rereadKey = key, rereadFrom = from))
            } else if (st.backfillCursor == null) {
                store.save(kind.name, st.copy(rereadKey = key))
            }
        }
        val days = server.rereads[WireAggregate.SCREEN_TIME]?.takeIf { it.key.isNotEmpty() } ?: return
        val st = store.load(SCREEN_TIME_STATE)
        if (st.rereadKey != days.key) store.save(SCREEN_TIME_STATE, st.copy(completeThrough = null, rereadKey = days.key))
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
                store.save(name, st.again(dayAfter(clock())).uncounted())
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
     * session's sums, curve and route (`workout-detail`, HealthLog 1.51), and
     * once more whenever a type they are read from joins the [readable] ones:
     * the climb, say, which nobody is asked for before the server takes it, or
     * the heart rate after its group was off. Sessions sent before went out
     * without it, and Health Connect hands a session over again only when it
     * changes. The server finds each stored session by its id, fills in the
     * detail and keeps what a session does not mention. It also finds the
     * sessions whose GPS track is still to come. [WORKOUT_DETAIL_STATE]
     * remembers what could be read; a run without workouts leaves it alone.
     */
    private suspend fun rereadWorkouts(kinds: List<RecordKind>, server: StateResponse, readable: Set<String>) {
        if (!server.takesWorkoutDetail || kinds.none { it.name == RecordEncoder.EXERCISE }) return
        val mark = store.load(WORKOUT_DETAIL_STATE)
        val known = mark.detailTypes ?: readable
        if (!mark.backfillDone || !known.containsAll(readable)) {
            val st = store.load(RecordEncoder.EXERCISE)
            if (st != TypeState()) store.save(RecordEncoder.EXERCISE, st.again(dayAfter(clock())).uncounted())
        }
        val now = TypeState(backfillDone = true, detailTypes = readable)
        if (mark != now) store.save(WORKOUT_DETAIL_STATE, now)
    }

    /**
     * A history read before the app kept [TypeState.missingBelow] is taken as
     * read without the history permission, once: [extendHistory] then looks
     * for the oldest record and reads one day again. [HISTORY_STATE] remembers
     * that this was settled.
     */
    private suspend fun settleHistories() {
        if (store.load(HISTORY_STATE).backfillDone) return
        for (kind in RecordKinds.all) {
            val st = store.load(kind.name)
            // Not started yet: the backfill itself will keep track.
            if (st.missingBelow != null || (st.backfillFloor == null && !st.backfillDone)) continue
            // The oldest day was cut off at the hour the permission starts.
            val below = st.backfillFloor?.let { dayAfter(Instant.ofEpochMilli(it)) } ?: st.backfillCursor ?: continue
            store.save(kind.name, st.copy(missingBelow = below))
        }
        store.save(HISTORY_STATE, TypeState(backfillDone = true))
    }

    /**
     * Opens the history of every type that was read without the history
     * permission again once the permission is there, from where it may have
     * gaps ([TypeState.missingBelow]) down to the oldest record. A read after
     * an expired token that is still open covers that itself: it goes on where
     * it is, down to the oldest record there is now, and in full from there on.
     * A read the server asked for ends first.
     */
    private suspend fun extendHistory(kinds: List<RecordKind>, history: Boolean) {
        if (!history) return
        for (kind in kinds) {
            val st = store.load(kind.name)
            val below = st.missingBelow ?: continue
            if (st.rereadFrom != null) continue
            store.save(
                kind.name,
                if (st.modifiedSince != null) {
                    st.copy(backfillFloor = null)
                } else {
                    st.again(maxOf(below, st.backfillCursor ?: below)).copy(missingBelow = null)
                },
            )
        }
    }

    /**
     * Compares the workouts sent in the last [FOLLOW_FOR] with Health Connect
     * and sends those again whose sums or heart-rate curve have changed since.
     * Watches and the apps that pass their data on often write a session first
     * and what belongs to it later, which leaves the session itself unchanged
     * in the change log. At most [FOLLOW_PER_RUN] a run, the one not looked at
     * for longest first.
     */
    private suspend fun sendLateDetail(kinds: List<RecordKind>, ctx: Ctx, started: Instant) {
        val kind = kinds.firstOrNull { it.name == RecordEncoder.EXERCISE } ?: return
        if (!ctx.server.takesWorkoutDetail || followed.sessions.isEmpty()) return
        val now = clock()
        val recent = mutableMapOf<String, SourceRecord>()
        var pageToken: String? = null
        do {
            val page = source.read(kind, now.minus(FOLLOW_FOR), now, pageToken)
            page.records.filter { it.wire.dataOrigin !in ctx.skip }.forEach { recent[it.wire.id] = it }
            pageToken = page.nextPageToken
        } while (pageToken != null)

        // A session no longer there was deleted, or its two days are over.
        val sessions = followed.sessions.filterKeys { it in recent }.toMutableMap()
        val changed = mutableListOf<SourceRecord>()
        val due = sessions.entries.filter { it.value.checkedAt < started.toEpochMilli() }
            .sortedBy { it.value.checkedAt }.take(FOLLOW_PER_RUN).map { it.key to it.value.hash }
        for ((id, hash) in due) {
            if (clock() >= ctx.deadline) break
            val session = source.workoutDetail(recent.getValue(id))
            if (detailHash(session) == hash) {
                sessions[id] = SentSession(hash, now.toEpochMilli())
            } else {
                // A track held back went out before, or waits already: neither is news here.
                changed += if (session.routeWithheld) session.copy(routeWithheld = id in followed.openRoutes) else session
            }
        }
        follow(followed.copy(sessions = sessions))
        changed.forEach { addSession(it, ctx) }
        ctx.batcher.flush()
    }

    /**
     * Sends the workouts whose GPS track Health Connect held back when they
     * were read ([RecordEncoder.routeWithheld]), newest first and those the
     * user gave the track for before all others. The answer to the first one
     * says how it stands for the rest: while the app is not open, or tracks
     * are not allowed, it is held back again and the list waits. A session
     * leaves the list once the server has it with its track, when it turns
     * out to have none, or when it is gone from Health Connect.
     *
     * @return true when this run got every track it asked for and more are left.
     */
    private suspend fun sendOpenRoutes(kinds: List<RecordKind>, ctx: Ctx): Boolean {
        val kind = kinds.firstOrNull { it.name == RecordEncoder.EXERCISE } ?: return false
        if (!ctx.server.takesRoutes) return false
        var waits = false
        val gone = mutableSetOf<String>()
        val open = followed.openRoutes.entries.map { it.key to Instant.ofEpochMilli(it.value) }
            .sortedWith(compareBy<Pair<String, Instant>> { it.first !in sharedRoutes }.thenByDescending { it.second })
        for ((id, start) in open.take(ROUTES_PER_RUN)) {
            if (clock() >= ctx.deadline) break
            // Without the history permission an old session may only look gone.
            val old = !ctx.history && start < clock().minus(REACH_WITHOUT_HISTORY)
            val session = try {
                source.read(kind, start, start.plus(Duration.ofDays(1)), null).records.firstOrNull { it.wire.id == id }
            } catch (e: SourceFailed) {
                if (old && e.error is SecurityException) null else throw e
            }
            when {
                session == null && old -> {
                    waits = true
                    // One given by the user stands before newer ones; behind any other all are older still.
                    if (id !in sharedRoutes) break
                }
                session == null || session.wire.dataOrigin in ctx.skip -> gone += id
                session.routeWithheld && id !in sharedRoutes -> {
                    waits = true
                    break
                }
                else -> add(session, ctx)
            }
        }
        ctx.batcher.flush()
        follow(followed.copy(openRoutes = followed.openRoutes - gone))
        return !waits && followed.openRoutes.isNotEmpty()
    }

    /** Stores what is known about the workouts sent, when it changed. */
    private suspend fun follow(st: TypeState) {
        if (st == followed) return
        followed = st
        store.save(WORKOUT_FOLLOW_STATE, st)
    }

    /** What a session went with, apart from its track, which comes and goes with where it was read. */
    private fun detailHash(session: SourceRecord): Int = session.wire.copy(route = null).hashCode()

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
     * The days go in a batch of their own, so a server that refuses them, or
     * fails on them, holds back neither the change logs nor the first import;
     * the next run sends them again. A server that asks for fewer requests
     * (429) means every batch and ends the run, and so does any failure when
     * the days are all the run has to send ([alone]).
     */
    private suspend fun sendScreenTime(ctx: Ctx, alone: Boolean) {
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
        } catch (e: ApiException.RetryLater) {
            if (alone || e.code == 429) throw e
            screenTimeOpen = true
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
                backfillCursor = st.backfillCursor ?: dayAfter(now),
            ),
        )
    }

    /** @return false when the run's time was up before the change log was read to its end. */
    private suspend fun drainChanges(kind: RecordKind, ctx: Ctx): Boolean {
        var st = store.load(kind.name)
        var token = st.changesToken ?: return true
        val days = st.daysToCount.mapTo(mutableSetOf(), LocalDate::parse)
        while (true) {
            val page = source.changes(kind, token)
            val now = clock()
            if (page.expired) {
                // What changed in the gap can carry any measuring time, so the
                // history is read again, with the backfill's windows, stored
                // position and deadline. The fresh token is taken first and
                // stored together with the open history: a run that ends in
                // between loses neither. A first import that was not done yet
                // starts over, because its position says nothing about the gap.
                val since = if (st.backfillDone) {
                    (st.lastSyncedAt ?: now.toEpochMilli()) - Duration.ofHours(1).toMillis()
                } else {
                    st.modifiedSince
                }
                val open = st.again(dayAfter(now)).copy(
                    changesToken = source.changesToken(kind),
                    lastSyncedAt = now.toEpochMilli(),
                    modifiedSince = since,
                    // Reading the history counts every day again.
                    daysToCount = emptySet(),
                )
                store.save(kind.name, if (since == null) open.uncounted() else open)
                return true
            }
            if (kind.summed) {
                days += page.upserts.flatMap { localDays(it.wire, zone) }
                // A deletion carries only the id, so the day it touched is unknown.
                if (page.deletions.isNotEmpty()) recountFrom(kind, st, now)?.let { days += daysFrom(it, dayOf(now)) }
            } else {
                // Deletions first: a record that replaces another at the same
                // time must not meet the old one when a page fills two batches.
                // A record can be deleted and written again under its own id
                // (a revised night). HealthLog before 1.51 would delete the new
                // version as well, so there only the new version goes out.
                val again = if (ctx.server.takesDayTotalReplaces) emptySet() else page.upserts.mapTo(mutableSetOf()) { it.wire.id }
                page.deletions.filter { it !in again }.forEach { ctx.batcher.delete(it) }
                page.upserts.filter { it.wire.dataOrigin !in ctx.skip }.forEach { add(it, ctx) }
            }
            // Counted with the days of the log, which alone can empty one. Asked before the log moves on.
            val also = if (!kind.summed || page.hasMore) emptyList() else finishedDays(kind, st, now) + daysForLedger(kind, ctx, st, now)
            st = st.copy(
                changesToken = page.nextToken,
                lastSyncedAt = if (page.hasMore) st.lastSyncedAt else now.toEpochMilli(),
                daysToCount = days.mapTo(mutableSetOf(), LocalDate::toString),
            )
            token = page.nextToken
            val read = st
            if (!kind.summed) {
                ctx.batcher.afterSent { store.save(kind.name, read) }
                // The next page can bring a record of this one again, and one
                // batch must not hold it twice.
                if (page.hasMore) ctx.batcher.flush()
            }
            // A long change log (weeks without a run) must not run into
            // WorkManager's ten minutes. The next run carries on from here.
            if (page.hasMore && clock() < ctx.deadline) {
                if (kind.summed) store.save(kind.name, read)
                continue
            }
            // The pages of a long log mostly touch the same days, so a summed
            // type is counted once, at the end.
            if (kind.summed) {
                for (run in contiguousRuns(days + also)) {
                    dayTotals(kind, ctx, run.first(), run.last(), clearFrom = run.first(), changed = days).forEach { ctx.batcher.add(it) }
                }
                if (!page.hasMore && ctx.server.takesDayTotalReplaces) {
                    ctx.batcher.afterSent { store.save(ledgerMark(kind), TypeState(backfillDone = true)) }
                }
                ctx.batcher.afterSent { store.save(kind.name, read.copy(daysToCount = emptySet())) }
            }
            return !page.hasMore
        }
    }

    /**
     * The days that ended since the last sync, for a type that has a total
     * without a record ([RecordKind.totalWithoutRecords]): no change says that
     * such a day is over, and what went out for it before was only its morning.
     */
    private suspend fun finishedDays(kind: RecordKind, st: TypeState, now: Instant): List<LocalDate> {
        val since = st.lastSyncedAt?.let { dayOf(Instant.ofEpochMilli(it)) } ?: return emptyList()
        if (!kind.totalWithoutRecords || since >= dayOf(now)) return emptyList()
        val first = recountFrom(kind, st, now) ?: return emptyList()
        return daysFrom(maxOf(since, first), dayOf(now).minusDays(1))
    }

    /**
     * The last thirty days, once, when the server first asks what a total
     * replaces: what an earlier version of the app sent is not in the [ledger],
     * and a day the phone does not know as its own could never get smaller. A
     * history that is still being read brings its days by itself.
     */
    private suspend fun daysForLedger(kind: RecordKind, ctx: Ctx, st: TypeState, now: Instant): List<LocalDate> {
        if (!ctx.server.takesDayTotalReplaces || store.load(ledgerMark(kind)).backfillDone) return emptyList()
        return recountFrom(kind, st, now)?.let { daysFrom(it, dayOf(now)) }.orEmpty()
    }

    private fun ledgerMark(kind: RecordKind) = "$LEDGER_STATE/${kind.name}"

    private fun daysFrom(first: LocalDate, last: LocalDate): List<LocalDate> =
        generateSequence(first) { it.plusDays(1) }.takeWhile { it <= last }.toList()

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
        var open = readable(kinds).filter { !store.load(it.name).backfillDone }
        while (open.isNotEmpty()) {
            val next = mutableListOf<RecordKind>()
            for (kind in open) {
                when (apart(kind.name) { backfillWindow(kind, ctx) }) {
                    Step.DONE, null -> Unit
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
            onBackfillPass(kinds.size - next.size - unreadable.size, kinds.size)
            open = next
        }
        return false
    }

    /** The backfill's own position of [kind]: ahead of the store while records wait in the batcher. */
    private suspend fun current(kind: RecordKind): TypeState = working[kind.name] ?: store.load(kind.name)

    /**
     * Moves [kind]'s position to [st] now, and in the store once the server
     * has every record read before it, counting the answers to the records
     * handed since the last position and no others. What is read again after an
     * expired token stands in for the change log, and what the server asked for
     * again was counted the first time; neither is [count]ed.
     */
    private suspend fun advance(kind: RecordKind, ctx: Ctx, st: TypeState, count: Boolean = true) {
        working[kind.name] = st
        val records = handed.remove(kind.name).orEmpty()
        ctx.batcher.afterSent {
            val answers = records.mapNotNull { parts -> Tally.once(parts.mapNotNull { answered.remove(it) }) }
            if (count) counted[kind.name] = answers.fold(counted[kind.name] ?: Tally(), Tally::plus)
            store.save(kind.name, st.counting(counted[kind.name]))
        }
    }

    /** Every record goes to the batcher here: an exercise session with its sums and heart-rate curve, for a server that takes them. */
    private suspend fun add(record: SourceRecord, ctx: Ctx): List<WireRecord> =
        if (record.wire.type == RecordEncoder.EXERCISE && ctx.server.takesWorkoutDetail) {
            addSession(source.workoutDetail(record), ctx)
        } else {
            ctx.batcher.add(record)
        }

    /**
     * Hands a session with its detail to the batcher. Once the server has it,
     * [noteSent] remembers what it went with and whether its track is still to
     * come. A track leaves the phone only for a server that says it keeps
     * them ([StateResponse.takesRoutes]); until then the workout stays on the
     * list.
     */
    private suspend fun addSession(full: SourceRecord, ctx: Ctx): List<WireRecord> {
        val shared = sharedRoutes[full.wire.id]
        val session = when {
            !ctx.server.takesRoutes -> if (full.wire.route == null) full else full.withRoute(null)
            full.routeWithheld && shared != null -> full.withRoute(shared)
            else -> full
        }
        val parts = ctx.batcher.add(session)
        if (sentSessions.isEmpty()) ctx.batcher.afterSent { noteSent() }
        sentSessions += session
        return parts
    }

    private suspend fun noteSent() {
        val now = clock()
        val sessions = followed.sessions.toMutableMap()
        val routes = followed.openRoutes.toMutableMap()
        for (session in sentSessions) {
            val id = session.wire.id
            val start = session.wire.startTime?.let(Instant::parse) ?: continue
            if (start >= now.minus(FOLLOW_FOR)) sessions[id] = SentSession(detailHash(session), now.toEpochMilli())
            if (session.routeWithheld) routes[id] = start.toEpochMilli() else routes -= id
            if (session.wire.route != null) sharedRoutes.remove(id)
        }
        sentSessions.clear()
        follow(followed.copy(sessions = sessions, openRoutes = routes))
    }

    /** Hands [record] to the batcher; in the backfill, its parts are kept for [advance] to count. */
    private suspend fun hand(kind: RecordKind, ctx: Ctx, record: SourceRecord) {
        val parts = add(record, ctx)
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
        val cursor = Instant.ofEpochMilli(st.backfillCursor ?: dayAfter(now))
        val asked = st.rereadFrom
        // Health Connect leaves older records out without a word.
        val whole = minOf(cursor, firstWholeDay(now).atStartOfDay(zone).toInstant()).toEpochMilli()
        if (!ctx.history && (asked == null || asked < whole)) {
            st = st.copy(missingBelow = maxOf(whole, st.missingBelow ?: whole))
        }

        val again = st.modifiedSince
        // As far back from the gap as a deletion is followed in the change log.
        // Not for a server that asks what a total replaces: there only a change
        // Health Connect reported empties a day, see [emptiedDays].
        val clearFrom = if (again != null && kind.clearsEmptyDays && !ctx.server.takesDayTotalReplaces) firstWholeDay(Instant.ofEpochMilli(again)) else null

        if (st.backfillFloor == null) {
            val earliest = source.earliest(kind).let { if (kind.summed) secondFloor(st, it, clearFrom, now) else it }
            // A backfill that starts here counts from here.
            st = st.copy(counted = st.counted || st.backfillSent == 0L)
            if (earliest == null) {
                advance(
                    kind, ctx,
                    st.copy(backfillDone = true, backfillFloor = startOfDay(now).toEpochMilli(), backfillPageToken = null, modifiedSince = null, rereadFrom = null),
                )
                return Step.DONE
            }
            val limit = ctx.server.historyFrom?.let(Instant::parse)
            val floor = startOfDay(listOfNotNull(earliest, limit, asked?.let(Instant::ofEpochMilli)).max()).toEpochMilli()
            // A whole read that ends further back starts this phone's history there.
            st = st.copy(backfillFloor = floor, ownFrom = st.ownFrom?.takeIf { again != null || it <= floor })
            advance(kind, ctx, st)
        }
        // From here down the first read may have left gaps, so everything goes out, not only what is new.
        val missing = st.missingBelow?.takeIf { again != null && ctx.history }?.let(Instant::ofEpochMilli)
        val since = again?.takeIf { missing == null || cursor > missing }
        val counts = since == null && asked == null

        // A second read without the history permission stops where Health
        // Connect may refuse it, and at a whole day for totals: half of one
        // would replace the whole total the server has.
        val reach = when {
            ctx.history || (again == null && asked == null) -> Instant.MIN
            kind.summed -> firstWholeDay(now).atStartOfDay(zone).toInstant()
            else -> now.minus(REACH_WITHOUT_HISTORY)
        }
        val floor = maxOf(Instant.ofEpochMilli(st.backfillFloor!!), reach)
        val rawHeartRateFrom = ctx.server.rawHeartRateFrom?.let(Instant::parse)
            ?: now.minus(Duration.ofDays(ctx.server.rawHeartRateDays.toLong()))
        val windowDays = ctx.server.limits.backfillWindowDays.coerceIn(1, 31).toLong()
        // Oxygen saturation before this goes out as hourly means, as heart rate does.
        val rawOxygenFrom = if (kind.isOxygen) ctx.server.hourlyOxygenBefore?.let(Instant::parse) else null
        val rawFrom = if (kind.isHeartRate) rawHeartRateFrom else rawOxygenFrom

        if (cursor > floor) {
            val hourly = rawFrom != null && cursor <= rawFrom
            val wide = stretch[kind.name] ?: 1
            var start = maxOf(cursor.atZone(zone).minusDays(minOf(windowDays * wide, longest(kind, hourly))).toInstant(), floor)
            if (rawFrom != null && cursor > rawFrom && start < rawFrom) start = rawFrom
            if (missing != null && cursor > missing && start < missing) start = missing
            // A half-read window resumes with the bounds its page token belongs to.
            val resumed = st.backfillPageToken != null
            if (resumed) st.backfillWindowStart?.let { start = Instant.ofEpochMilli(it) }

            var pages = 1
            // Raw pages count as they go; totals and hourly means with the window.
            val windowSent = when {
                kind.summed -> sendDays(kind, ctx, start, cursor, clearFrom)
                kind.isHeartRate && cursor <= rawHeartRateFrom ->
                    source.hourlyHeartRate(start, cursor).onEach { hand(kind, ctx, it) }.size
                rawOxygenFrom != null && cursor <= rawOxygenFrom ->
                    hourlyOxygen(kind, ctx, start, cursor).onEach { hand(kind, ctx, it) }.size
                else -> {
                    var pageToken = st.backfillPageToken
                    do {
                        val page = source.read(kind, start, cursor, pageToken)
                        val records = page.records.filter { it.wire.dataOrigin !in ctx.skip && writtenSince(it, since) }
                        records.forEach { hand(kind, ctx, it) }
                        pageToken = page.nextPageToken
                        st = st.copy(
                            backfillPageToken = pageToken,
                            backfillWindowStart = start.toEpochMilli(),
                            backfillSent = st.backfillSent + if (counts) records.size else 0,
                        )
                        advance(kind, ctx, st, count = counts)
                        if (pageToken != null) {
                            pages++
                            if (clock() >= ctx.deadline) return Step.OUT_OF_TIME
                            // Longer than the server asked for and full after all:
                            // the other types get their turn between the pages.
                            if (wide > 1) return Step.MORE
                        }
                    } while (pageToken != null)
                    0
                }
            }
            stretch[kind.name] = if (resumed || pages > 1) 1 else minOf(wide * 2, MAX_STRETCH)
            st = st.copy(
                backfillCursor = start.toEpochMilli(),
                backfillPageToken = null,
                backfillWindowStart = null,
                backfillSent = st.backfillSent + if (counts) windowSent else 0,
            )
            advance(kind, ctx, st, count = counts)
            if (start > floor) return Step.MORE
        }
        advance(
            kind, ctx,
            st.copy(
                backfillDone = true, backfillPageToken = null, modifiedSince = null, rereadFrom = null,
                missingBelow = st.missingBelow.takeIf { missing == null },
            ),
        )
        return Step.DONE
    }

    /**
     * The longest window of [kind] in days. What is read in one go, with no
     * look at the deadline in between, has to stay short. Of the hourly means,
     * half a year of heart rate is as many hours as Health Connect sums up in
     * one answer, and oxygen comes reading by reading. Each workout of a page
     * is two more reads.
     */
    private fun longest(kind: RecordKind, hourly: Boolean): Long = when {
        kind.name == RecordEncoder.EXERCISE -> 31
        !hourly -> 364
        kind.isHeartRate -> 182
        else -> 31
    }

    /** Whether Health Connect took [record] in, new or changed, at or after [since]. A record that does not say counts. */
    private fun writtenSince(record: SourceRecord, since: Long?): Boolean {
        val at = millis(record.wire.lastModified)
        return since == null || at == null || at <= 0 || at >= since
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

    /** @return how many day totals went to the batcher. */
    private suspend fun sendDays(kind: RecordKind, ctx: Ctx, start: Instant, end: Instant, clearFrom: LocalDate?): Int {
        val from = start.atZone(zone).toLocalDate()
        val to = end.minusMillis(1).atZone(zone).toLocalDate()
        if (to < from) return 0
        return dayTotals(kind, ctx, from, to, clearFrom).onEach { hand(kind, ctx, it) }.size
    }

    /**
     * The first day counted again after a deletion, whose own day is not known:
     * thirty days back, which is what the app may read without the history
     * permission, but no day from before this phone's history, nor one that
     * has a total without having a record. Null when there is none.
     */
    private suspend fun recountFrom(kind: RecordKind, st: TypeState, now: Instant): LocalDate? {
        val own = dayOf(Instant.ofEpochMilli(st.ownStart ?: return null))
        val first = if (kind.totalWithoutRecords) dayOf(source.earliest(kind) ?: return null) else own
        return maxOf(firstWholeDay(now), own, first)
    }

    /**
     * How far down a summed type is read, with [earliest] the oldest record
     * there is now: the first time to there, a second time with care. Null
     * when there is nothing to read.
     *
     * Health Connect can delete by age ([KEPT_FOR]), at an hour in the middle of
     * a day. When this phone's history once started before [earliest] and that
     * lies so far back, its day may be cut in half: the total the server has is
     * the better one, so reading ends with the day after. What is gone from
     * before was not deleted by the user, so it is not cleared either.
     *
     * With [clearFrom], the days without a record down to there are read too,
     * within the same limits.
     */
    private fun secondFloor(st: TypeState, earliest: Instant?, clearFrom: LocalDate?, now: Instant): Instant? {
        val own = dayOf(Instant.ofEpochMilli(st.ownFrom ?: return earliest))
        val kept = dayOf(now.minus(KEPT_FOR)).plusDays(1)
        val first = earliest?.let(::dayOf)
        val lost = first == null || first > own
        val whole = if (first != null && lost && first < kept) first.plusDays(1) else first
        val emptied = clearFrom?.let { listOfNotNull(it, own, if (lost) minOf(whole ?: kept, kept) else null).max() }
        return listOfNotNull(whole, emptied).minOrNull()?.atStartOfDay(zone)?.toInstant()
    }

    /**
     * Health Connect's day totals for [from, to]. For a type that
     * [RecordKind.clearsEmptyDays], every day of them from [clearFrom] on that
     * has no total goes out as 0, because a change emptied it. A day the app
     * may not read only looks empty and is never cleared, nor is one from
     * before this phone's history: that total came from another phone.
     */
    private suspend fun dayTotals(
        kind: RecordKind, ctx: Ctx, from: LocalDate, to: LocalDate, clearFrom: LocalDate?, changed: Set<LocalDate> = emptySet(),
    ): List<WireAggregate> {
        val totals = source.dailyTotals(kind, from, to)
        val asksWhatIsReplaced = ctx.server.takesDayTotalReplaces
        if (clearFrom == null || !(kind.clearsEmptyDays || asksWhatIsReplaced)) return totals
        val metric = HealthConnectSource.dailyMetric(kind)?.first ?: return totals
        val own = dayOf(Instant.ofEpochMilli(current(kind).ownStart ?: return totals))
        val readable = if (ctx.history) null else firstWholeDay(clock())
        val first = listOfNotNull(from, clearFrom, own, readable).max()
        if (!asksWhatIsReplaced) return withEmptyDays(totals, metric, first, to, clock().toString())
        return totals + emptiedDays(kind, metric, changed.filter { it in first..to }, totals.mapNotNull { it.day }.toSet())
    }

    /**
     * A 0 of [metric] for each of [days], which the change log touched, that
     * this phone sent a total for and that has nothing left in Health Connect,
     * neither a total ([have]) nor a record. It takes the total back.
     */
    private suspend fun emptiedDays(kind: RecordKind, metric: String, days: List<LocalDate>, have: Set<String>): List<WireAggregate> {
        return ledger.load(metric, days.map(LocalDate::toString))
            .filter { (day, sent) -> day !in have && (sent.open + listOfNotNull(sent.acked)).any { it.toDouble() != 0.0 } }
            .keys.sorted().map(LocalDate::parse)
            .filter { source.isEmpty(kind, it) }
            .map { WireAggregate.dayTotal(metric, it, 0.0, clock().toString()) }
    }

    private fun dayOf(instant: Instant): LocalDate = instant.atZone(zone).toLocalDate()

    private fun startOfDay(instant: Instant): Instant = dayOf(instant).atStartOfDay(zone).toInstant()

    /** The start of the local day after [instant]'s, in epoch milliseconds. */
    private fun dayAfter(instant: Instant): Long =
        dayOf(instant).plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()

    /** The first local day that is readable as a whole without the history permission: thirty days back. */
    private fun firstWholeDay(now: Instant): LocalDate = dayOf(now.minus(REACH_WITHOUT_HISTORY)).plusDays(1)

    companion object {
        /** How far back Health Connect lets the app read without the history permission. */
        val REACH_WITHOUT_HISTORY: Duration = Duration.ofDays(30)

        /** The shortest time after which Health Connect's own clean-up deletes records, when the user switched it on. */
        val KEPT_FOR: Duration = Duration.ofDays(90)

        /** Where the store keeps the screen-time position, next to the record types. */
        const val SCREEN_TIME_STATE = "ScreenTime"

        /**
         * Where the store keeps that the workout history was read again for
         * `workout-detail`, and from which types ([rereadWorkouts]). Named anew when the app began to
         * keep a list of open GPS tracks, so a history read before that is read
         * once more to fill it.
         */
        const val WORKOUT_DETAIL_STATE = "WorkoutRoutes"

        /** Where the store keeps the workouts sent lately and those whose GPS track is still to come. */
        const val WORKOUT_FOLLOW_STATE = "WorkoutFollow"

        /** Where the store keeps that histories read by an earlier app version were settled ([extendHistory]). */
        const val HISTORY_STATE = "History"

        /** Where the store keeps, per summed type, that its last days were counted for the ledger ([daysForLedger]). */
        const val LEDGER_STATE = "Ledger"

        /** A window grows to at most this many of the server's; what [longest] allows ends it before. */
        private const val MAX_STRETCH = 64

        /** How long after its start a workout is compared with Health Connect, and how many a run. */
        val FOLLOW_FOR: Duration = Duration.ofHours(48)
        const val FOLLOW_PER_RUN = 5

        /** Open GPS tracks a run fetches; each costs about eight of Health Connect's metered reads. */
        const val ROUTES_PER_RUN = 50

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

/** Health Connect could not do what a run asked of it, for the reason in [error]. */
private class SourceFailed(val error: Exception) : Exception(error)

/** [source], with every failure of its own marked, so it is told apart from one of the server or of the run. */
private class MarkedSource(private val source: HealthSource) : HealthSource {
    private suspend fun <T> marked(block: suspend () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw SourceFailed(e)
    }

    override suspend fun changesToken(kind: RecordKind) = marked { source.changesToken(kind) }
    override suspend fun changes(kind: RecordKind, token: String) = marked { source.changes(kind, token) }
    override suspend fun read(kind: RecordKind, start: Instant, end: Instant, pageToken: String?) =
        marked { source.read(kind, start, end, pageToken) }
    override suspend fun earliest(kind: RecordKind) = marked { source.earliest(kind) }
    override suspend fun dailyTotals(kind: RecordKind, from: LocalDate, to: LocalDate) = marked { source.dailyTotals(kind, from, to) }
    override suspend fun isEmpty(kind: RecordKind, day: LocalDate) = marked { source.isEmpty(kind, day) }
    override suspend fun hourlyHeartRate(start: Instant, end: Instant) = marked { source.hourlyHeartRate(start, end) }
    override suspend fun workoutDetail(session: SourceRecord) = marked { source.workoutDetail(session) }
}
