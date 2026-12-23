package dev.healthlog.sync

import dev.healthlog.sync.api.ApiException
import dev.healthlog.sync.api.BatchResponse
import dev.healthlog.sync.api.HealthLogApi
import dev.healthlog.sync.api.ItemResult
import dev.healthlog.sync.api.WireRecord
import dev.healthlog.sync.health.HealthConnectErrors
import dev.healthlog.sync.health.HealthConnectFailure
import dev.healthlog.sync.sync.Batch
import dev.healthlog.sync.sync.InMemorySyncStore
import dev.healthlog.sync.sync.RefusalBrake
import dev.healthlog.sync.sync.ScopedSyncStore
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
import java.time.Instant

class BackgroundHardeningTest {

    private fun batch(vararg ids: String) =
        Batch(ids.map { WireRecord(type = "WeightRecord", id = it, dataOrigin = "com.example") }, emptyList(), emptyList())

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
        assertTrue(SyncError.shouldNotify(SyncError.UNAUTHORIZED, lastNotified = null))
        assertFalse(SyncError.shouldNotify(SyncError.UNAUTHORIZED, lastNotified = SyncError.UNAUTHORIZED))
        assertTrue(SyncError.shouldNotify(SyncError.NO_PERMISSION, lastNotified = SyncError.UNAUTHORIZED))
        // Things the app retries on its own never notify.
        assertFalse(SyncError.shouldNotify(SyncError.OFFLINE, lastNotified = null))
        assertFalse(SyncError.shouldNotify(SyncError.SERVER, lastNotified = null))
        assertFalse(SyncError.shouldNotify(SyncError.RATE_LIMITED, lastNotified = null))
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
    }

    @Test
    fun `opening the app never replaces a run, a tap only one that is not running`() {
        val keep = androidx.work.ExistingWorkPolicy.KEEP
        val replace = androidx.work.ExistingWorkPolicy.REPLACE
        // REPLACE cancels the work it replaces, a running first import included.
        assertEquals(keep, dev.healthlog.sync.sync.SyncWorker.manualPolicy(tapped = false, running = false))
        assertEquals(keep, dev.healthlog.sync.sync.SyncWorker.manualPolicy(tapped = false, running = true))
        assertEquals(keep, dev.healthlog.sync.sync.SyncWorker.manualPolicy(tapped = true, running = true))
        assertEquals(replace, dev.healthlog.sync.sync.SyncWorker.manualPolicy(tapped = true, running = false))
    }

    @Test
    fun `a restored pairing without its key is orphaned, an unanswered keystore decides nothing`() {
        assertTrue(SyncError.isOrphaned("sealed", keyPresent = false))
        assertFalse(SyncError.isOrphaned("sealed", keyPresent = true))
        assertFalse(SyncError.isOrphaned("sealed", keyPresent = null))
        assertFalse(SyncError.isOrphaned(null, keyPresent = false))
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
        assertTrue(BatchResponse().settled())
        assertTrue(BatchResponse(2, listOf(ItemResult("record", 0, "inserted"), ItemResult("record", 1, "skipped", "skipped_package"))).settled())
        assertFalse(BatchResponse(1, listOf(ItemResult("record", 0, "inserted"), ItemResult("record", 1, "retry"))).settled())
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
    fun `a changed setting queues a run behind the one at work`() {
        assertEquals(
            androidx.work.ExistingWorkPolicy.APPEND_OR_REPLACE,
            dev.healthlog.sync.sync.SyncWorker.manualPolicy(tapped = false, running = true, settingChanged = true),
        )
    }

    @Test
    fun `before anything is allowed after pairing, no run reports a problem`() {
        val worker = dev.healthlog.sync.sync.SyncWorker
        val weight = dev.healthlog.sync.health.RecordKinds.byName("WeightRecord")!!.readPermission
        val background = dev.healthlog.sync.health.RecordKinds.BACKGROUND
        assertTrue(worker.awaitsGrant(emptySet(), lastSuccessAt = null))
        assertTrue(worker.awaitsGrant(setOf(background), lastSuccessAt = null))
        assertFalse(worker.awaitsGrant(setOf(weight), lastSuccessAt = null))
        assertFalse(worker.awaitsGrant(emptySet(), lastSuccessAt = 1L))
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
