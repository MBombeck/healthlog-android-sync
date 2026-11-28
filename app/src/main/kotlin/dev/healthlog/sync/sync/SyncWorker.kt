package dev.healthlog.sync.sync

import android.content.Context
import android.os.RemoteException
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectFeatures
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dev.healthlog.sync.SyncApp
import dev.healthlog.sync.SyncError
import dev.healthlog.sync.api.ApiException
import dev.healthlog.sync.api.BatchRequest
import dev.healthlog.sync.health.HealthConnectSource
import dev.healthlog.sync.health.RecordKinds
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit

class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = runLock.withLock { sync() }

    private suspend fun sync(): Result {
        val app = applicationContext as SyncApp
        val state = app.appState
        val trigger = inputData.getString(KEY_TRIGGER) ?: TRIGGER_PERIODIC
        val (serverText, token) = state.pairing() ?: return Result.success()
        val server = serverText.toHttpUrl()

        if (HealthConnectClient.getSdkStatus(applicationContext) != HealthConnectClient.SDK_AVAILABLE) {
            state.recordError(SyncError.HEALTH_CONNECT_UNAVAILABLE)
            return Result.success()
        }
        val client = HealthConnectClient.getOrCreate(applicationContext)

        return try {
            val granted = client.permissionController.getGrantedPermissions()
            if (trigger != TRIGGER_MANUAL && RecordKinds.BACKGROUND !in granted) {
                state.recordError(SyncError.NO_BACKGROUND)
                return Result.success()
            }
            val serverState = app.api.state(server, token)
            val wanted = serverState.wantedTypes?.toSet()
            val kinds = RecordKinds.all.filter { kind ->
                kind.readPermission in granted &&
                    (wanted == null || kind.name in wanted) &&
                    (kind.feature == null || client.features.getFeatureStatus(kind.feature) ==
                        HealthConnectFeatures.FEATURE_STATUS_AVAILABLE)
            }
            if (kinds.isEmpty()) {
                state.recordError(SyncError.NO_PERMISSION)
                return Result.success()
            }

            val installId = state.installId()
            val engine = SyncEngine(
                source = HealthConnectSource(client),
                store = app.syncStore,
                send = { batch ->
                    app.api.batch(
                        server, token,
                        BatchRequest(installId, trigger, batch.records, batch.aggregates, batch.deletes),
                    )
                },
            )
            val result = engine.run(kinds, serverState, deadline = Instant.now().plus(RUN_BUDGET))
            state.recordSuccess(
                at = System.currentTimeMillis(),
                sent = result.records + result.aggregates + result.deletes,
                backfillPending = result.backfillPending,
            )
            if (result.backfillPending) enqueue(applicationContext, TRIGGER_CONTINUE, delaySeconds = 60)
            Result.success()
        } catch (e: ApiException.Unauthorized) {
            state.recordError(SyncError.UNAUTHORIZED)
            cancelPeriodic(applicationContext)
            Result.failure()
        } catch (e: ApiException.RetryLater) {
            state.recordError(SyncError.SERVER)
            val wait = e.retryAfterSeconds
            if (wait != null) {
                enqueue(applicationContext, TRIGGER_CONTINUE, delaySeconds = wait.coerceIn(1, 6 * 3600))
                Result.success()
            } else {
                Result.retry()
            }
        } catch (e: ApiException.Offline) {
            state.recordError(SyncError.OFFLINE)
            Result.retry()
        } catch (e: ApiException.Failed) {
            state.recordError(if (e.code == 426) SyncError.APP_TOO_OLD else SyncError.SERVER)
            Result.failure()
        } catch (e: SecurityException) {
            // A permission was revoked while running.
            state.recordError(SyncError.NO_PERMISSION)
            Result.success()
        } catch (e: RemoteException) {
            // Health Connect rate limit or a transient service error.
            Result.retry()
        } catch (e: IllegalStateException) {
            Result.retry()
        }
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
        private val RUN_BUDGET: Duration = Duration.ofMinutes(7)

        /** One run at a time, whichever request started it. */
        private val runLock = Mutex()

        private val networkConstraint = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        fun schedulePeriodic(context: Context) {
            val request = PeriodicWorkRequestBuilder<SyncWorker>(1, TimeUnit.HOURS)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .setRequiresBatteryNotLow(true)
                        .build(),
                )
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
                .setInputData(workDataOf(KEY_TRIGGER to TRIGGER_PERIODIC))
                .build()
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.KEEP, request)
        }

        fun syncNow(context: Context) = enqueue(context, TRIGGER_MANUAL, delaySeconds = 0)

        private fun enqueue(context: Context, trigger: String, delaySeconds: Long) {
            val request = OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(networkConstraint)
                .setInitialDelay(delaySeconds, TimeUnit.SECONDS)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                .setInputData(workDataOf(KEY_TRIGGER to trigger))
                .build()
            // A tap replaces a waiting manual run. Follow-up runs (backfill,
            // Retry-After) queue behind the one that scheduled them.
            val wm = WorkManager.getInstance(context)
            if (trigger == TRIGGER_MANUAL) {
                wm.enqueueUniqueWork(ONE_TIME, ExistingWorkPolicy.REPLACE, request)
            } else {
                wm.enqueueUniqueWork(CONTINUE, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
            }
        }

        fun cancelPeriodic(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(PERIODIC)
        }

        fun cancelAll(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(PERIODIC)
            WorkManager.getInstance(context).cancelUniqueWork(ONE_TIME)
            WorkManager.getInstance(context).cancelUniqueWork(CONTINUE)
        }
    }
}
