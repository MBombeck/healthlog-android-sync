package dev.healthlog.sync

import androidx.work.ExistingWorkPolicy
import androidx.work.WorkInfo
import dev.healthlog.sync.api.ApiException
import dev.healthlog.sync.api.BatchRequest
import dev.healthlog.sync.api.BatchResponse
import dev.healthlog.sync.api.HealthLogApi
import dev.healthlog.sync.api.ItemResult
import dev.healthlog.sync.api.Phase
import dev.healthlog.sync.api.WireAggregate
import dev.healthlog.sync.api.WireRecord
import dev.healthlog.sync.auth.TokenVault
import dev.healthlog.sync.health.HealthConnectErrors
import dev.healthlog.sync.health.HealthConnectFailure
import dev.healthlog.sync.health.HealthConnectGate
import dev.healthlog.sync.health.Readiness
import dev.healthlog.sync.sync.Ask
import dev.healthlog.sync.sync.Batch
import dev.healthlog.sync.sync.InMemorySyncStore
import dev.healthlog.sync.sync.RefusalBrake
import dev.healthlog.sync.sync.RunPlan
import dev.healthlog.sync.sync.RunScope
import dev.healthlog.sync.sync.ScopedSyncStore
import dev.healthlog.sync.sync.Setback
import dev.healthlog.sync.sync.SyncWorker
import dev.healthlog.sync.sync.TypeState
import dev.healthlog.sync.sync.halves
import dev.healthlog.sync.sync.size
import dev.healthlog.sync.ui.DontKillMyApp
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.security.InvalidKeyException
import java.security.KeyStoreException
import java.security.cert.CertificateException
import java.time.Instant
import java.util.UUID
import javax.crypto.AEADBadTagException

class BackgroundHardeningTest {

    private fun batch(vararg ids: String) =
        Batch(ids.map { WireRecord(type = "WeightRecord", id = it, dataOrigin = "com.example") }, emptyList(), emptyList())

    private fun work(state: WorkInfo.State, attempt: Int = 0) = WorkInfo(UUID.randomUUID(), state, emptySet(), runAttemptCount = attempt)

    /** A server that refuses every batch containing one of [poison] with [code]. */
    private class Server(val poison: Set<String>, val code: Int = 422) {
        val accepted = mutableListOf<String>()
        var calls = 0
        suspend fun send(b: Batch) {
            calls++
            if (b.records.any { it.id in poison }) throw ApiException.Failed(code, "invalid")
            accepted += b.records.map { it.id }
        }
    }

    @Test
    fun `a refused batch is halved until the bad record is alone, then only that one is dropped`() = runTest {
        val server = Server(poison = setOf("e"))
        val brake = RefusalBrake(server::send)
        brake.send(batch("ok"))
        brake.send(batch("a", "b", "c", "d", "e", "f", "g", "h"))

        assertEquals(listOf("ok", "a", "b", "c", "d", "f", "g", "h"), server.accepted)
        assertEquals(1, brake.dropped)
        // Bisection, not one request per item.
        assertTrue(server.calls <= 1 + 1 + 2 * 3)
    }

    @Test
    fun `nothing is dropped before the server accepted anything in this run`() = runTest {
        val brake = RefusalBrake(Server(poison = setOf("a", "b"))::send)
        try {
            brake.send(batch("a", "b"))
            fail("expected the refusal to surface")
        } catch (e: ApiException.Failed) {
            assertEquals(422, e.code)
        }
        assertEquals(0, brake.dropped)
    }

    @Test
    fun `the brake stops dropping after its limit`() = runTest {
        val server = Server(poison = setOf("a", "b", "c"))
        val brake = RefusalBrake(server::send, maxDropped = 2)
        brake.send(batch("ok"))
        try {
            brake.send(batch("a", "b", "c"))
            fail("expected the refusal to surface")
        } catch (e: ApiException.Failed) {
            assertEquals(2, brake.dropped)
        }
    }

    @Test
    fun `other refusals are not split`() = runTest {
        val server = Server(poison = setOf("a"), code = 403)
        val brake = RefusalBrake(server::send)
        brake.send(batch("ok"))
        try {
            brake.send(batch("a", "b"))
            fail("expected 403 to surface")
        } catch (e: ApiException.Failed) {
            assertEquals(403, e.code)
        }
        assertEquals(2, server.calls)
    }

    @Test
    fun `halves keep every item once`() {
        val b = Batch(batch("a", "b", "c").records, emptyList(), listOf("x", "y"))
        val (first, second) = b.halves()
        assertEquals(5, first.size + second.size)
        assertEquals(listOf("a", "b"), first.records.map { it.id })
        assertEquals(listOf("c"), second.records.map { it.id })
        assertEquals(listOf("x", "y"), second.deletes)
    }

    @Test
    fun `progress of one pairing is invisible to the next`() = runTest {
        val inner = InMemorySyncStore()
        val old = ScopedSyncStore(inner, "pairing-a")
        val new = ScopedSyncStore(inner, "pairing-b")
        old.save("WeightRecord", TypeState(changesToken = "old", backfillDone = true))

        assertNull(new.load("WeightRecord").changesToken)
        assertFalse(new.load("WeightRecord").backfillDone)
        assertEquals(setOf("WeightRecord"), old.all().keys)
        assertTrue(new.all().isEmpty())

        new.clear()
        assertNull(old.load("WeightRecord").changesToken)
    }

    @Test
    fun `a problem only the user can fix notifies once until a run succeeds`() {
        assertTrue(SyncError.shouldNotify(SyncError.UNAUTHORIZED, notified = emptySet()))
        assertFalse(SyncError.shouldNotify(SyncError.UNAUTHORIZED, notified = setOf(SyncError.UNAUTHORIZED)))
        assertTrue(SyncError.shouldNotify(SyncError.NO_PERMISSION, notified = setOf(SyncError.UNAUTHORIZED)))
        // Things the app retries on its own never notify.
        assertFalse(SyncError.shouldNotify(SyncError.OFFLINE, notified = emptySet()))
        assertFalse(SyncError.shouldNotify(SyncError.SERVER, notified = emptySet()))
        assertFalse(SyncError.shouldNotify(SyncError.RATE_LIMITED, notified = emptySet()))
    }

    @Test
    fun `a refused read is put down to background reading when that is what is missing`() {
        assertEquals(SyncError.NO_BACKGROUND, SyncError.forRefusedRead(backgroundGranted = false))
        assertEquals(SyncError.NO_PERMISSION, SyncError.forRefusedRead(backgroundGranted = true))
    }

    @Test
    fun `a permission error goes as soon as the permission is there, other errors wait for a run`() {
        assertTrue(SyncError.settledByPermissions(SyncError.NO_PERMISSION, anyTypeGranted = true, backgroundGranted = false))
        assertFalse(SyncError.settledByPermissions(SyncError.NO_PERMISSION, anyTypeGranted = false, backgroundGranted = true))
        assertTrue(SyncError.settledByPermissions(SyncError.NO_BACKGROUND, anyTypeGranted = false, backgroundGranted = true))
        assertFalse(SyncError.settledByPermissions(SyncError.NO_BACKGROUND, anyTypeGranted = true, backgroundGranted = false))
        assertFalse(SyncError.settledByPermissions(SyncError.UNAUTHORIZED, anyTypeGranted = true, backgroundGranted = true))
        assertFalse(SyncError.settledByPermissions(SyncError.OFFLINE, anyTypeGranted = true, backgroundGranted = true))
        assertFalse(SyncError.settledByPermissions(null, anyTypeGranted = true, backgroundGranted = true))
        // Asked only behind a Health Connect that is ready, so what a run said about it before is over.
        for (gate in Readiness.entries) HealthConnectGate.errorCode(gate)?.let {
            assertTrue(it, SyncError.settledByPermissions(it, anyTypeGranted = false, backgroundGranted = false))
        }
    }

    @Test
    fun `a run at work is never cancelled, and a new one waits behind it only when it has to`() {
        // REPLACE cancels the work it replaces, a running first import included.
        val running = listOf(work(WorkInfo.State.RUNNING, attempt = 1))
        assertEquals(ExistingWorkPolicy.KEEP, SyncWorker.policy(Ask.OPEN, running))
        assertEquals(ExistingWorkPolicy.KEEP, SyncWorker.policy(Ask.NOW, running))
        // A changed setting, and the follow-up a run plans while it is still running itself.
        assertEquals(ExistingWorkPolicy.APPEND_OR_REPLACE, SyncWorker.policy(Ask.AFTER, running))
        // One more behind it is enough.
        assertEquals(ExistingWorkPolicy.KEEP, SyncWorker.policy(Ask.AFTER, running + work(WorkInfo.State.BLOCKED)))
    }

    @Test
    fun `a waiting run is left alone when the app opens and replaced by anything newer`() {
        val waiting = listOf(work(WorkInfo.State.ENQUEUED))
        assertEquals(ExistingWorkPolicy.KEEP, SyncWorker.policy(Ask.OPEN, waiting))
        assertEquals(ExistingWorkPolicy.REPLACE, SyncWorker.policy(Ask.NOW, waiting))
        assertEquals(ExistingWorkPolicy.REPLACE, SyncWorker.policy(Ask.AFTER, waiting))
    }

    @Test
    fun `a run that waits for its retry never holds a new one back`() {
        val retrying = listOf(work(WorkInfo.State.ENQUEUED, attempt = 6))
        for (ask in Ask.entries) assertEquals(ask.name, ExistingWorkPolicy.REPLACE, SyncWorker.policy(ask, retrying))
        // Finished runs are no longer in the way either.
        val done = listOf(work(WorkInfo.State.SUCCEEDED, attempt = 1), work(WorkInfo.State.CANCELLED))
        for (ask in Ask.entries) assertEquals(ask.name, ExistingWorkPolicy.REPLACE, SyncWorker.policy(ask, done))
    }

    @Test
    fun `the hourly run goes back to its hour after two retries, a one-time run keeps trying`() {
        assertEquals(listOf(true, true, false, false), (0..3).map { SyncWorker.retries(SyncWorker.TRIGGER_PERIODIC, it) })
        assertTrue((0..9).all { SyncWorker.retries(SyncWorker.TRIGGER_CONTINUE, it) && SyncWorker.retries(SyncWorker.TRIGGER_MANUAL, it) })
    }

    @Test
    fun `whatever stops a run for now is stored as an error, and only the rest is final`() {
        assertEquals(Setback(SyncError.SERVER), SyncWorker.setback(ApiException.RetryLater(502, null), online = true))
        assertEquals(Setback(SyncError.SERVER, 90), SyncWorker.setback(ApiException.RetryLater(429, 90), online = true))
        assertEquals(Setback(SyncError.SERVER, 21_600), SyncWorker.setback(ApiException.RetryLater(503, 86_400), online = true))
        assertEquals(Setback(SyncError.SERVER_UNREACHABLE), SyncWorker.setback(ApiException.Offline(IOException("timeout")), online = true))
        assertEquals(Setback(SyncError.OFFLINE), SyncWorker.setback(ApiException.Offline(IOException("timeout")), online = false))
        assertEquals(Setback(SyncError.CERTIFICATE), SyncWorker.setback(ApiException.Offline(IOException(CertificateException())), online = true))
        assertEquals(Setback(SyncError.SERVER), SyncWorker.setback(ApiException.Failed(409, "in progress"), online = true))
        assertEquals(Setback(SyncError.HEALTH_CONNECT_BUSY), SyncWorker.setback(IllegalStateException("binder died"), online = true))
        assertEquals(Setback(SyncError.RATE_LIMITED, 1800), SyncWorker.setback(IllegalStateException("API call quota exceeded"), online = true))

        for (e in listOf(ApiException.Failed(422, "invalid"), ApiException.Failed(426, null), ApiException.Unauthorized(), SecurityException("revoked"), NullPointerException())) {
            assertNull(e.toString(), SyncWorker.setback(e, online = true))
        }
        // One wording for a run and for the screen that asks the server itself.
        val codes = mapOf(
            ApiException.Failed(422, "invalid") to SyncError.SERVER_REFUSED, ApiException.Failed(426, null) to SyncError.APP_TOO_OLD,
            ApiException.Unauthorized() to SyncError.UNAUTHORIZED, ApiException.RetryLater(502, null) to SyncError.SERVER,
        )
        for ((e, code) in codes) assertEquals(e.toString(), code, SyncWorker.problem(e, online = true))
        assertNull(SyncWorker.problem(NullPointerException(), online = true))
    }

    @Test
    fun `a Health Connect that does not answer is waited out without a notification`() {
        assertFalse(SyncError.shouldNotify(SyncError.HEALTH_CONNECT_BUSY, notified = emptySet()))
    }

    @Test
    fun `a restored pairing without its key is orphaned, an unanswered keystore decides nothing`() {
        assertTrue(SyncError.isOrphaned("sealed", opens = false))
        assertFalse(SyncError.isOrphaned("sealed", opens = true))
        assertFalse(SyncError.isOrphaned("sealed", opens = null))
        assertFalse(SyncError.isOrphaned(null, opens = false))
    }

    @Test
    fun `Retry-After is read as seconds or as an HTTP date`() {
        val now = Instant.parse("2026-11-28T12:00:00Z")
        assertEquals(120L, HealthLogApi.retryAfterSeconds("120", now))
        assertEquals(90L, HealthLogApi.retryAfterSeconds("Sat, 28 Nov 2026 12:01:30 GMT", now))
        assertEquals(0L, HealthLogApi.retryAfterSeconds("Sat, 28 Nov 2026 11:00:00 GMT", now))
        assertNull(HealthLogApi.retryAfterSeconds("soon", now))
        assertNull(HealthLogApi.retryAfterSeconds(null, now))
    }

    @Test
    fun `a 2xx with a status the app does not know holds the token`() {
        val two = BatchRequest(Phase.LIVE, records = listOf(WireRecord("a", "WeightRecord"), WireRecord("b", "WeightRecord")))
        assertTrue(BatchResponse().settled(BatchRequest(Phase.LIVE)))
        assertTrue(BatchResponse(2, listOf(ItemResult("record", 0, "inserted"), ItemResult("record", 1, "skipped", "skipped_package"))).settled(two))
        assertFalse(BatchResponse(1, listOf(ItemResult("record", 0, "inserted"), ItemResult("record", 1, "retry"))).settled(two))
    }

    @Test
    fun `a 2xx that says nothing about an item holds the token`() {
        val request = BatchRequest(
            Phase.LIVE, records = listOf(WireRecord("a", "WeightRecord")), aggregates = listOf(WireAggregate(WireAggregate.STEPS)), deletes = listOf("b"),
        )
        val all = listOf(ItemResult("record", 0, "inserted"), ItemResult("aggregate", 0, "updated"), ItemResult("delete", 0, "not_found"))
        assertTrue(BatchResponse(results = all).settled(request))
        // An empty body or `data: null`, as from something in front of the server.
        assertFalse(BatchResponse().settled(request))
        for (one in all) assertFalse(one.kind, BatchResponse(results = all - one).settled(request))
    }

    @Test
    fun `no run ends without a code to show`() {
        assertEquals(SyncError.HEALTH_CONNECT_BUSY, SyncWorker.reported(IllegalArgumentException("bpm must not be negative"), online = true))
        assertEquals(SyncError.SERVER_REFUSED, SyncWorker.reported(ApiException.Failed(400, null), online = true))
        assertEquals(SyncError.UNAUTHORIZED, SyncWorker.reported(ApiException.Unauthorized(), online = true))
    }

    @Test
    fun `a token is given up only for what says it never opens again`() {
        assertTrue(TokenVault.isFinal(AEADBadTagException()))
        // The keystore is starting, busy or locked: next time it may answer.
        assertFalse(TokenVault.isFinal(KeyStoreException("not found")))
        assertFalse(TokenVault.isFinal(InvalidKeyException("Keystore operation failed")))
    }

    @Test
    fun `Health Connect quota errors are told apart from other hiccups`() {
        assertEquals(
            HealthConnectFailure.RATE_LIMITED,
            HealthConnectErrors.classify(IllegalStateException("Rate limited request quota has been exceeded")),
        )
        assertEquals(
            HealthConnectFailure.RATE_LIMITED,
            HealthConnectErrors.classify(IllegalStateException("API call quota exceeded, availableQuota: 0")),
        )
        assertEquals(HealthConnectFailure.TRANSIENT, HealthConnectErrors.classify(IOException("binder died")))
        assertNull(HealthConnectErrors.classify(SecurityException("permission revoked")))
        assertNull(HealthConnectErrors.classify(IllegalArgumentException("bad request")))
    }

    @Test
    fun `battery help links to the maker's page`() {
        assertEquals("https://dontkillmyapp.com/samsung", DontKillMyApp.url("samsung"))
        assertEquals("https://dontkillmyapp.com/xiaomi", DontKillMyApp.url("Xiaomi"))
        assertEquals("https://dontkillmyapp.com/xiaomi", DontKillMyApp.url("POCO"))
        assertEquals("https://dontkillmyapp.com", DontKillMyApp.url("Fairphone"))
        assertEquals("https://dontkillmyapp.com", DontKillMyApp.url(null))
    }

    @Test
    fun `before anything is allowed after pairing, no run reports a problem`() {
        val worker = dev.healthlog.sync.sync.SyncWorker
        val kinds = dev.healthlog.sync.health.RecordKinds
        assertFalse(kinds.anyAllowed(setOf(kinds.BACKGROUND, kinds.HISTORY), kinds.all))
        assertTrue(kinds.anyAllowed(setOf(kinds.byName("WeightRecord")!!.readPermission), kinds.all))
        assertTrue(worker.awaitsGrant(anyAllowed = false, lastSuccessAt = null))
        assertFalse(worker.awaitsGrant(anyAllowed = true, lastSuccessAt = null))
        assertFalse(worker.awaitsGrant(anyAllowed = false, lastSuccessAt = 1L))
        // The run the app starts, and the hourly one, which has no background access either.
        for (backgroundOk in listOf(true, false)) {
            val plan = worker.plan(kindsAllowed = false, backgroundOk = backgroundOk, screenTime = false, awaitsGrant = true)
            assertEquals(dev.healthlog.sync.sync.RunPlan(dev.healthlog.sync.sync.RunScope.NOTHING, null), plan)
        }
        // Usage access was allowed first: screen time goes out all the same.
        assertEquals(
            dev.healthlog.sync.sync.RunScope.SCREEN_TIME_ONLY,
            worker.plan(kindsAllowed = false, backgroundOk = true, screenTime = true, awaitsGrant = true).scope,
        )
    }

    @Test
    fun `when all health data was withdrawn every run says so, and screen time still goes out`() {
        assertFalse(SyncWorker.accessLost(anyAllowed = false, healthRead = false))
        assertFalse(SyncWorker.accessLost(anyAllowed = true, healthRead = true))
        assertTrue(SyncWorker.accessLost(anyAllowed = false, healthRead = true))
        for (backgroundOk in listOf(true, false)) {
            assertEquals(
                RunPlan(RunScope.SCREEN_TIME_ONLY, SyncError.NO_PERMISSION),
                SyncWorker.plan(kindsAllowed = false, backgroundOk = backgroundOk, screenTime = true, accessLost = true),
            )
            assertEquals(
                RunPlan(RunScope.NOTHING, SyncError.NO_PERMISSION),
                SyncWorker.plan(kindsAllowed = false, backgroundOk = backgroundOk, screenTime = false, accessLost = true),
            )
        }
    }

    @Test
    fun `usage access alone is enough for a run with screen time`() {
        val worker = dev.healthlog.sync.sync.SyncWorker
        val only = worker.plan(kindsAllowed = false, backgroundOk = true, screenTime = true)
        assertEquals(dev.healthlog.sync.sync.RunScope.SCREEN_TIME_ONLY, only.scope)
        assertEquals(null, only.error)
        val noBackground = worker.plan(kindsAllowed = true, backgroundOk = false, screenTime = true)
        assertEquals(dev.healthlog.sync.sync.RunScope.SCREEN_TIME_ONLY, noBackground.scope)
        assertEquals(SyncError.NO_BACKGROUND, noBackground.error)
        assertEquals(dev.healthlog.sync.sync.RunScope.ALL, worker.plan(kindsAllowed = true, backgroundOk = true, screenTime = true).scope)
        assertEquals(
            dev.healthlog.sync.sync.RunPlan(dev.healthlog.sync.sync.RunScope.NOTHING, SyncError.NO_PERMISSION),
            worker.plan(kindsAllowed = false, backgroundOk = true, screenTime = false),
        )
        assertEquals(
            dev.healthlog.sync.sync.RunPlan(dev.healthlog.sync.sync.RunScope.NOTHING, SyncError.NO_BACKGROUND),
            worker.plan(kindsAllowed = false, backgroundOk = false, screenTime = false),
        )
    }
}
