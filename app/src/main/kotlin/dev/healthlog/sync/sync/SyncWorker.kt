package dev.healthlog.sync.sync

import android.app.ActivityManager
import android.app.usage.UsageStatsManager
import android.util.Log
import android.content.Context
import android.net.ConnectivityManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import androidx.health.connect.client.HealthConnectClient
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import androidx.work.ForegroundInfo
import dev.healthlog.sync.AppState
import dev.healthlog.sync.SyncApp
import dev.healthlog.sync.SyncError
import dev.healthlog.sync.api.ApiException
import dev.healthlog.sync.api.BatchRequest
import dev.healthlog.sync.health.HealthConnectErrors
import dev.healthlog.sync.health.HealthConnectGate
import dev.healthlog.sync.health.HealthConnectFailure
import dev.healthlog.sync.health.HealthConnectSource
import dev.healthlog.sync.health.RecordKinds
import dev.healthlog.sync.screen.UsageAccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit

/** What a run reads: Health Connect and screen time, screen time alone, or nothing. */
enum class RunScope { ALL, SCREEN_TIME_ONLY, NOTHING }

/** [error] is what the run reports when it is done, or instead of running. */
data class RunPlan(val scope: RunScope, val error: String?)

/**
 * The sync work as WorkManager holds it. The hourly run is always queued and
 * says nothing by that; only the one-time runs do.
 */
data class Work(
    val running: Boolean = false,
    /** A one-time run waits, for its turn, its time or its network. */
    val queued: Boolean = false,
    /** One of them waits for neither an earlier run nor a set time. */
    val startsNow: Boolean = false,
    /** When a run that failed is tried again. */
    val retryAt: Long? = null,
) {
    companion object {
        fun of(hourly: List<WorkInfo>, oneTime: List<WorkInfo>): Work {
            val waiting = oneTime.filter { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }
            return Work(
                running = (hourly + oneTime).any { it.state == WorkInfo.State.RUNNING },
                queued = waiting.isNotEmpty(),
                startsNow = waiting.any { it.state == WorkInfo.State.ENQUEUED && it.runAttemptCount == 0 && it.initialDelayMillis == 0L },
                retryAt = (hourly + oneTime).filter { it.state == WorkInfo.State.ENQUEUED && it.runAttemptCount > 0 }
                    .minOfOrNull { it.nextScheduleTimeMillis },
            )
        }
    }
}

/** How a one-time run is asked for, which decides what becomes of the one that is there; see [SyncWorker.policy]. */
enum class Ask {
    /** A tap: now, unless a run is at work already. */
    NOW,

    /** The app came to the front: a run that is waiting or at work will do. */
    OPEN,

    /** A follow-up or a change: a run that starts after the one at work. */
    AFTER,
}

/** What stopped a run for now: the error it reports, and how long to wait when that is known. See [SyncWorker.setback]. */
data class Setback(val error: String, val waitSeconds: Long? = null)

class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    /** This run has the foreground service of the first import, and keeps it until it ends. */
    private var inForeground = false

    override suspend fun doWork(): Result = try {
        turn.take(
            // Asked for by the user, or because something has changed. The
            // others leave nothing undone: the run at work does it for them.
            ask = inputData.getString(KEY_TRIGGER) == TRIGGER_MANUAL,
            again = { syncAfterChange(applicationContext) },
            work = ::rounds,
        ) ?: Result.success()
    } catch (e: CancellationException) {
        // Stopped by Android this run is cancelled itself and starts again
        // later. Paused by the user only its work was, and it is done.
        currentCoroutineContext().ensureActive()
        Result.success()
    }

    /** One round, or as many as the first import takes while it is in the foreground. Each begins with what is new. */
    private suspend fun rounds(): Result {
        try {
            while (true) sync()?.let { return it }
        } catch (e: CancellationException) {
            // Android refuses the service for a day now, and WorkManager would not say so.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM && stopReason == WorkInfo.STOP_REASON_FOREGROUND_SERVICE_TIMEOUT) {
                withContext(NonCancellable) {
                    (applicationContext as SyncApp).appState.holdImport(System.currentTimeMillis() + FOREGROUND_REST.toMillis())
                }
            }
            throw e
        }
    }

    /** Expedited work runs as a foreground service before Android 12 and needs this. */
    override suspend fun getForegroundInfo(): ForegroundInfo = foregroundInfo()

    /** Thrown from the send path when what the run began with no longer holds, see [AppState.stillAllows]. */
    private class Superseded : Exception()

    /** @return null when there is more of the first import to do and this run can go on with it. */
    private suspend fun sync(): Result? {
        val app = applicationContext as SyncApp
        val state = app.appState
        val trigger = inputData.getString(KEY_TRIGGER) ?: TRIGGER_PERIODIC
        // The second is a pairing lost with a damaged file: no run has said so yet.
        if (state.dropOrphanedPairing() || state.lastError() == SyncError.RESTORED) {
            // Said first: this run is one of those that are cancelled.
            return fail(state, null, SyncError.RESTORED, Result.success()).also { cancelAll(applicationContext) }
        }
        val pairing = state.pairing()
            // Paired, but the keystore does not open the token just now.
            ?: return if (state.status.first().paired && retries(trigger, runAttemptCount)) Result.retry() else Result.success()
        val server = pairing.server.toHttpUrl()

        // Queued before "only Wi-Fi" was switched on: wait for Wi-Fi like the rest.
        if (state.wifiOnly() && applicationContext.getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered) {
            followUp(applicationContext, delaySeconds = 0)
            return Result.success()
        }
        if (trigger == TRIGGER_PERIODIC && !appInFront()) {
            state.recordBackgroundRun(applicationContext.getSystemService(UsageStatsManager::class.java).appStandbyBucket)
        }

        // Missing, too old, or without background and history reads: no run
        // at all, rather than one that quietly brings over only part of the data.
        HealthConnectGate.errorCode(HealthConnectGate.check(applicationContext))?.let { code ->
            return fail(state, pairing.id, code, Result.success())
        }
        val client = app.healthConnect()

        return try {
            var granted = client.permissionController.getGrantedPermissions()
            fun backgroundOk() = trigger == TRIGGER_MANUAL || RecordKinds.BACKGROUND in granted
            var status = state.status.first()
            fun planFor(kindsAllowed: Boolean, screenTime: Boolean): RunPlan {
                val anyAllowed = status.agreed &&
                    RecordKinds.anyAllowed(granted, RecordKinds.chosen(status.usefulTypes, status.groupsOff))
                return plan(
                    kindsAllowed, backgroundOk(), screenTime,
                    awaitsGrant = awaitsGrant(anyAllowed, status.lastSuccessAt),
                    accessLost = accessLost(anyAllowed, status.healthRead),
                )
            }
            val screenTime = UsageAccess.source(applicationContext) { state.screenTimeApps() }
            val usageAccess = screenTime?.granted() == true
            // Without background reading and without screen time there is
            // nothing to do, and no reason to ask the server.
            if (!backgroundOk() && !usageAccess) {
                return stop(state, pairing.id, planFor(kindsAllowed = false, screenTime = false))
            }
            val serverState = app.api.state(server, pairing.token)
            state.recordAnswer()
            // Again, because the server may take its time and the first run after
            // pairing goes on while the user chooses.
            granted = client.permissionController.getGrantedPermissions()
            state.recordOffer(pairing.id, serverState)
            status = state.status.first()
            // Types the user has not allowed are left out; the rest syncs.
            // Before the user has agreed there is nothing to read, and nothing
            // is missing either.
            val selection = RecordKinds.select(granted, serverState) {
                status.agreed && it.group !in status.groupsOff && RecordKinds.isAvailable(it, client.features)
            }
            val plan = planFor(kindsAllowed = selection.kinds.isNotEmpty(), screenTime = status.screenTimeWanted && usageAccess)
            if (plan.scope == RunScope.NOTHING) return stop(state, pairing.id, plan)
            // Screen time alone: Health Connect is not read in this run.
            val kinds = if (plan.scope == RunScope.ALL) selection.kinds else emptyList()

            // The run can read and has something to read: whatever an earlier
            // run reported is settled. Waiting for the end of the run would
            // leave "No data allowed" on the screen through a whole first import.
            // A run that ends with a problem of its own settles nothing, or it
            // would be news every hour.
            if (plan.error == null) {
                state.clearError()
                Notifier.clearProblem(applicationContext)
            }
            if (kinds.isNotEmpty()) state.recordImportTypes(pairing.id, kinds.map { it.name }.toSet())

            // A first import gets a foreground service when Android lets it, so
            // it keeps going when the app is closed and isn't cut at ten minutes.
            if (!inForeground && kinds.isNotEmpty()) {
                val wanted = foregroundWanted(
                    trigger, state.status.first().backfillPending, appInFront(),
                    unrestricted = applicationContext.getSystemService(PowerManager::class.java)
                        .isIgnoringBatteryOptimizations(applicationContext.packageName),
                    held = state.importHeld(),
                )
                inForeground = wanted && runInForeground()
            }
            val budget = if (inForeground) foregroundRound else runBudget

            // The server takes `batchesPerMinute`; spacing the batches keeps a
            // long backfill from running into its 429.
            val pacer = Pacer(serverState.limits.batchesPerMinute) { delay(it) }
            val compression = Compression(serverState.takesGzip)
            val store = ScopedSyncStore(app.syncStore, pairing.id)
            val off = status.groupsOff
            val engine = SyncEngine(
                source = HealthConnectSource(
                    client,
                    leftOut = RecordKinds.all.filter { it.group in off || it.readPermission !in granted }.map { it.type }.toSet(),
                ),
                store = store,
                send = { batch ->
                    val request = BatchRequest(batch.phase, batch.records, batch.aggregates, batch.deletes)
                    suspend fun answer(again: Int? = null) = compression.send { gzip ->
                        pacer.send {
                            // Data read for one pairing never goes out under another,
                            // and none of a group the user has switched off meanwhile.
                            if (!state.stillAllows(pairing.id, off)) throw Superseded()
                            app.api.batch(server, pairing.token, request, gzip, again, serverState.rereadKeys)
                        }
                    }
                    val response = answer().let { if (it.unwritten) answer(again = runAttemptCount) else it }
                    if (!response.settled(request)) throw ApiException.RetryLater(200, null)
                    // Not for ever: an item the server never manages to store
                    // must not hold back everything behind it.
                    if (response.unwritten && runAttemptCount < STORE_RETRIES) throw ApiException.RetryLater(200, null)
                    response
                },
                onBackfillPass = { done, total ->
                    if (state.pairingId() == pairing.id) state.recordBackfillProgress(done, total)
                },
                screenTime = screenTime,
                sharedRoutes = app.sharedRoutes,
                ledger = app.sent.of(pairing.id),
            )
            val result = engine.run(
                kinds, serverState,
                deadline = Instant.now().plus(budget),
                history = RecordKinds.HISTORY in granted,
                workoutTypes = selection.inWorkouts,
            )
            if (state.pairingId() != pairing.id) return Result.success()
            // Screen time went out, but Health Connect could not be read.
            plan.error?.let { return fail(state, pairing.id, it, Result.success()) }
            // Read before the success is written: a run that finished the
            // first import still counts as part of it in the history.
            val firstImport = kinds.isNotEmpty() && (state.status.first().backfillPending || result.backfillPending)
            state.recordSuccess(
                at = System.currentTimeMillis(),
                sent = result.records + result.aggregates + result.deletes,
                backfillPending = result.backfillPending,
                answered = result.answered,
                sources = result.sources,
                firstImport = firstImport,
                dropped = result.dropped + SkipGroup.notSaved(result.answered.skipped).toInt(),
                backfillDone = kinds.count { store.load(it.name).backfillDone },
                backfillTotal = kinds.size,
            )
            Notifier.clearProblem(applicationContext)
            // Everything else went out, but the screen must not call that all.
            leftOpen(result)?.let { fail(state, pairing.id, it, Result.success()) }
            // Said once per type, for instance when the server starts taking
            // hydration and the user had not allowed it; never again after that.
            if (state.claimMissingNotice(selection.missing, heard = Notifier.heard(applicationContext))) {
                Notifier.problem(applicationContext, SyncError.SOME_NOT_ALLOWED)
            }
            // Out of the foreground a closed app does not get back in without
            // the battery exemption, so the import goes on in this same run.
            if (inForeground && result.backfillPending) return null
            if (result.pending) followUp(applicationContext, delaySeconds = 60)
            Result.success()
        } catch (e: Superseded) {
            // The change has queued a run of its own.
            Result.success()
        } catch (e: ApiException.Unauthorized) {
            // Pairing again with the same server ends the old token; the
            // hourly run is the new pairing's by then.
            if (state.pairingId() == pairing.id) cancelPeriodic(applicationContext)
            fail(state, pairing.id, SyncError.UNAUTHORIZED, Result.failure())
        } catch (e: SecurityException) {
            // A permission was revoked while running, or the app left the
            // foreground without background reading. Progress up to the last
            // accepted batch is stored; the next run reads what is still allowed.
            fail(state, pairing.id, SyncError.forRefusedRead(backgroundGranted(client)), Result.success())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Asked now, because later the network may be another one.
            val online = Connectivity.now(applicationContext).online
            val setback = setback(e, online)
            if (setback != null) {
                waitOut(state, pairing.id, trigger, setback)
            } else {
                Log.w("SyncWorker", "The run ended", e)
                fail(state, pairing.id, reported(e, online), Result.failure())
            }
        }
    }

    /** The one way out for a run that can be tried again: its error is reported, and either a time is set or [retries] decides. */
    private suspend fun waitOut(state: AppState, pairingId: String, trigger: String, setback: Setback): Result {
        val result = when {
            setback.waitSeconds != null -> {
                followUp(applicationContext, setback.waitSeconds)
                Result.success()
            }
            retries(trigger, runAttemptCount) -> Result.retry()
            else -> Result.success()
        }
        return fail(state, pairingId, setback.error, result)
    }

    /** The one way a run reports a problem: stored for the screen, and notified when it is time; see [AppState.recordError]. */
    private suspend fun fail(state: AppState, pairingId: String?, code: String, result: Result): Result {
        if (state.recordError(code, pairingId, heard = Notifier.heard(applicationContext))) Notifier.problem(applicationContext, code)
        return result
    }

    /** Ends a run that has nothing to read, with the reason when there is one to tell. */
    private suspend fun stop(state: AppState, pairingId: String, plan: RunPlan): Result =
        if (plan.error == null) Result.success() else fail(state, pairingId, plan.error, Result.success())

    /** Asked again after a refused read, because the grant may have changed during the run. */
    private suspend fun backgroundGranted(client: HealthConnectClient): Boolean = try {
        RecordKinds.BACKGROUND in client.permissionController.getGrantedPermissions()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        true
    }

    private fun foregroundInfo(): ForegroundInfo {
        val notification = Notifier.progress(applicationContext)
        // Foreground service types exist from Android 10 on.
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(Notifier.PROGRESS_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(Notifier.PROGRESS_ID, notification)
        }
    }

    /** A visible activity, not merely a running foreground service. */
    private fun appInFront(): Boolean {
        val info = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(info)
        return info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }

    private suspend fun runInForeground(): Boolean = try {
        setForeground(foregroundInfo())
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // Not allowed from the background.
        false
    }

    companion object {
        const val KEY_TRIGGER = "trigger"
        const val TRIGGER_PERIODIC = "periodic"
        const val TRIGGER_MANUAL = "manual"
        const val TRIGGER_CONTINUE = "continue"

        private const val PERIODIC = "sync-periodic"
        private const val ONE_TIME = "sync-now"
        private const val CONTINUE = "sync-continue"

        /** WorkManager stops a worker after ten minutes; stay well inside. */
        internal var runBudget: Duration = Duration.ofMinutes(7)

        /**
         * One round in the foreground. Then the run looks at its settings and
         * at what is new before it goes on with the history, so a reading taken
         * during a long import does not wait for its end.
         */
        internal var foregroundRound: Duration = Duration.ofMinutes(45)

        /** Android 15 stops a dataSync service after six hours in a day; opening the app starts the count again. */
        private val FOREGROUND_REST: Duration = Duration.ofHours(24)

        /** Health Connect publishes no quota numbers; half an hour lets a background quota refill. */
        private val RATE_LIMIT_WAIT: Duration = Duration.ofMinutes(30)

        /** How often a run is tried again for an item the server could not store; as often as [retries] allows the hourly run. */
        private const val STORE_RETRIES = 2

        private val turn = Turn()

        /** What a run that got through could not bring over, null when nothing. */
        internal fun leftOpen(result: RunResult): String? = when {
            result.unreadable.isNotEmpty() && result.screenTimeOpen -> SyncError.SERVER_AND_HEALTH_CONNECT_BUSY
            result.unreadable.isNotEmpty() -> SyncError.HEALTH_CONNECT_BUSY
            result.screenTimeOpen -> SyncError.SERVER
            else -> null
        }

        /** "Only Wi-Fi" means any unmetered network, as WorkManager defines it. */
        fun networkType(wifiOnly: Boolean): NetworkType = if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED

        /**
         * Whether a run with a first import pending goes into a foreground
         * service: when the user started it, when the app is in front, or when
         * it is [unrestricted], because with the battery exemption Android lets
         * it start the service from the background too. Never while the import
         * is [held], see [AppState.holdImport].
         */
        fun foregroundWanted(trigger: String, backfillPending: Boolean, appInFront: Boolean, unrestricted: Boolean, held: Boolean): Boolean =
            backfillPending && !held && (trigger == TRIGGER_MANUAL || appInFront || unrestricted)

        /**
         * The user paused the first import in its notification. The service ends
         * at once and does not come back by itself; what is stored stays. Until
         * the user opens the app or syncs, only the hourly run is left, and it
         * takes one short step ([runBudget]) each time; see [followUp].
         */
        suspend fun pauseImport(context: Context) {
            (context.applicationContext as SyncApp).appState.holdImport()
            turn.stop()
            // Whatever waits behind it would go on where it stopped. What the
            // user changed goes out with the hourly run.
            cancelOneTime(context)
        }

        /** A run plans the next one. Not while the import is paused: one after the other, they would carry it on without a break. */
        private suspend fun followUp(context: Context, delaySeconds: Long) {
            if ((context.applicationContext as SyncApp).appState.importPaused()) return
            enqueue(context, TRIGGER_CONTINUE, Ask.AFTER, delaySeconds)
        }

        /** What [e] means for a run that may be tried again, [online] whether the phone has a network; null for anything waiting does not settle. */
        fun setback(e: Exception, online: Boolean): Setback? = when (e) {
            is ApiException.RetryLater -> Setback(SyncError.SERVER, e.retryAfterSeconds?.coerceIn(1, 6 * 3600))
            is ApiException.Offline -> Setback(SyncError.forConnection(e.certificate, online))
            // The same batch is still being processed under its key.
            is ApiException.Failed -> if (e.code == 409) Setback(SyncError.SERVER) else null
            else -> when (HealthConnectErrors.classify(e)) {
                // Retrying at once only burns more quota. Progress is stored
                // per page, so the next run picks up where this stopped.
                HealthConnectFailure.RATE_LIMITED -> Setback(SyncError.RATE_LIMITED, RATE_LIMIT_WAIT.seconds)
                HealthConnectFailure.TRANSIENT -> Setback(SyncError.HEALTH_CONNECT_BUSY)
                null -> null
            }
        }

        /** The code for a call to the server that ended with [e], in a run or for a screen; null when [e] comes from elsewhere. */
        fun problem(e: Exception, online: Boolean): String? = setback(e, online)?.error ?: when {
            e is ApiException.Unauthorized -> SyncError.UNAUTHORIZED
            e is ApiException.Failed && e.code == 426 -> SyncError.APP_TOO_OLD
            e is ApiException.Failed -> SyncError.SERVER_REFUSED
            else -> null
        }

        /**
         * What a run that ended with [e] reports. The calls to the server all
         * have a code of their own, so whatever is left comes from the phone.
         * Unsaid, the screen would go on showing the last success.
         */
        fun reported(e: Exception, online: Boolean): String = problem(e, online) ?: SyncError.HEALTH_CONNECT_BUSY

        /**
         * Whether a run that failed for now asks WorkManager for a retry.
         * [attempt] counts the retries before it. The wait doubles each time,
         * up to five hours, and for the hourly run it takes the place of the
         * hour: after two retries (15 and 30 minutes) that run ends instead,
         * and the next one comes with the hour.
         */
        fun retries(trigger: String, attempt: Int): Boolean = trigger != TRIGGER_PERIODIC || attempt < 2

        private suspend fun wifiOnly(context: Context): Boolean =
            (context.applicationContext as SyncApp).appState.wifiOnly()

        /**
         * Enqueues the hourly run. UPDATE keeps an existing schedule and only
         * replaces its spec, so calling this whenever the app is opened is
         * safe. After an app update [SyncReceiver] does it, so a new version's
         * constraints hold without that. WorkManager itself reschedules after a
         * reboot.
         */
        suspend fun schedulePeriodic(context: Context) {
            val request = PeriodicWorkRequestBuilder<SyncWorker>(1, TimeUnit.HOURS)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(networkType(wifiOnly(context)))
                        .setRequiresBatteryNotLow(true)
                        .build(),
                )
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
                .setInputData(workDataOf(KEY_TRIGGER to TRIGGER_PERIODIC))
                .build()
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, request)
        }

        /**
         * The user asked for a sync. [expedited] is for the first run after
         * pairing, and after choosing the data: it starts at once even when the
         * user leaves the app straight away, as long as Android's quota allows,
         * and as an ordinary run otherwise.
         */
        suspend fun syncNow(context: Context, expedited: Boolean = false) {
            (context.applicationContext as SyncApp).appState.releaseImport()
            enqueue(context, TRIGGER_MANUAL, Ask.NOW, delaySeconds = 0, expedited = expedited)
        }

        /** The app came to the front. */
        suspend fun syncOnOpen(context: Context) {
            (context.applicationContext as SyncApp).appState.releaseImport()
            enqueue(context, TRIGGER_MANUAL, Ask.OPEN, delaySeconds = 0)
        }

        /**
         * Something that changes what is sent (the choice of data, app names in
         * the screen time, a GPS track the user gave) came in: it goes out even
         * when a run started before. For [expedited] see [syncNow].
         */
        suspend fun syncAfterChange(context: Context, expedited: Boolean = false) =
            enqueue(context, TRIGGER_MANUAL, Ask.AFTER, delaySeconds = 0, expedited = expedited)

        /**
         * What a new one-time run does to those of its name, [there]. A run at
         * work is never cancelled: opening the app must not stop a first import
         * in its foreground service, and a follow-up run plans the next one
         * while it is still running itself. A run that failed and waits for its
         * retry, up to five hours, never holds a new one back: that wait was
         * for a server that may be back by now.
         */
        fun policy(ask: Ask, there: List<WorkInfo>): ExistingWorkPolicy {
            val open = there.filter { !it.state.isFinished }
            val running = open.any { it.state == WorkInfo.State.RUNNING }
            return when {
                open.isEmpty() -> ExistingWorkPolicy.REPLACE
                // One more behind the run at work is enough.
                running -> if (ask == Ask.AFTER && open.size == 1) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.KEEP
                ask == Ask.OPEN && open.none { it.runAttemptCount > 0 } -> ExistingWorkPolicy.KEEP
                else -> ExistingWorkPolicy.REPLACE
            }
        }

        /**
         * Whether the user has yet to choose data after pairing: nothing is
         * allowed and no run has ever succeeded. The screen asks for it then;
         * it is not a problem to report.
         */
        fun awaitsGrant(anyAllowed: Boolean, lastSuccessAt: Long?): Boolean = !anyAllowed && lastSuccessAt == null

        /**
         * Whether Health Connect was read before and nothing is allowed there
         * any more. Usage access is no Health Connect permission and outlasts
         * the others, so screen time that still goes out does not make up for it.
         */
        fun accessLost(anyAllowed: Boolean, healthRead: Boolean): Boolean = !anyAllowed && healthRead

        /**
         * Screen time needs neither a Health Connect type nor background
         * reading, so a user who allowed only usage access still gets it. What
         * is missing beside it is reported all the same; see [accessLost].
         */
        fun plan(
            kindsAllowed: Boolean,
            backgroundOk: Boolean,
            screenTime: Boolean,
            awaitsGrant: Boolean = false,
            accessLost: Boolean = false,
        ): RunPlan = when {
            kindsAllowed && backgroundOk -> RunPlan(RunScope.ALL, null)
            screenTime -> RunPlan(
                RunScope.SCREEN_TIME_ONLY,
                when {
                    kindsAllowed -> SyncError.NO_BACKGROUND
                    accessLost -> SyncError.NO_PERMISSION
                    else -> null
                },
            )
            awaitsGrant -> RunPlan(RunScope.NOTHING, null)
            accessLost -> RunPlan(RunScope.NOTHING, SyncError.NO_PERMISSION)
            !backgroundOk -> RunPlan(RunScope.NOTHING, SyncError.NO_BACKGROUND)
            else -> RunPlan(RunScope.NOTHING, SyncError.NO_PERMISSION)
        }

        /**
         * What the sync is doing, whichever request started it. Read from
         * WorkManager and not from a stored flag, which would stay set when the
         * process is killed in the middle of a run.
         */
        fun work(context: Context): Flow<Work> {
            val wm = WorkManager.getInstance(context)
            return combine(listOf(PERIODIC, ONE_TIME, CONTINUE).map(wm::getWorkInfosForUniqueWorkFlow)) { (hourly, now, next) ->
                Work.of(hourly, now + next)
            }.distinctUntilChanged()
        }

        /**
         * "Only Wi-Fi" was switched. The hourly run and the one-time runs that
         * wait take the new network at once; otherwise a run queued under the
         * old choice would go on waiting for Wi-Fi nobody asks for any more.
         */
        suspend fun networkChoiceChanged(context: Context) {
            schedulePeriodic(context)
            val wm = WorkManager.getInstance(context)
            val wifiOnly = wifiOnly(context)
            for ((name, trigger) in listOf(ONE_TIME to TRIGGER_MANUAL, CONTINUE to TRIGGER_CONTINUE)) {
                wm.getWorkInfosForUniqueWorkFlow(name).first()
                    .filter { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }
                    .forEach { wm.updateWork(request(trigger, wifiOnly).setInitialDelay(it.initialDelayMillis, TimeUnit.MILLISECONDS).setId(it.id).build()) }
            }
        }

        private fun request(trigger: String, wifiOnly: Boolean): OneTimeWorkRequest.Builder =
            OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(networkType(wifiOnly)).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                .setInputData(workDataOf(KEY_TRIGGER to trigger))

        private suspend fun enqueue(
            context: Context,
            trigger: String,
            ask: Ask,
            delaySeconds: Long,
            expedited: Boolean = false,
        ) {
            val request = request(trigger, wifiOnly(context))
                // Expedited work cannot be delayed.
                .apply {
                    if (expedited) {
                        setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                    } else {
                        setInitialDelay(delaySeconds, TimeUnit.SECONDS)
                    }
                }
                .build()
            val wm = WorkManager.getInstance(context)
            val name = if (trigger == TRIGGER_MANUAL) ONE_TIME else CONTINUE
            wm.enqueueUniqueWork(name, policy(ask, wm.getWorkInfosForUniqueWorkFlow(name).first()), request)
        }

        fun cancelPeriodic(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(PERIODIC)
        }

        fun cancelAll(context: Context) {
            cancelPeriodic(context)
            cancelOneTime(context)
        }

        private fun cancelOneTime(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(ONE_TIME)
            WorkManager.getInstance(context).cancelUniqueWork(CONTINUE)
        }
    }
}
