package dev.healthlog.sync

import androidx.work.Data
import androidx.work.WorkInfo
import dev.healthlog.sync.sync.Net
import dev.healthlog.sync.sync.Work
import dev.healthlog.sync.ui.PermissionSummary
import dev.healthlog.sync.ui.Standing
import dev.healthlog.sync.ui.Way
import dev.healthlog.sync.ui.wayOut
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/** What the status card says, from the stored error, the work, the network and the permissions. */
class StandingTest {
    private val synced = Status(
        paired = true, server = "https://healthlog.example.org", lastSuccessAt = 1_000L,
        lastError = null, lastSent = 0, backfillPending = false,
    )
    private val allowed = PermissionSummary(grantedTypes = 30, totalTypes = 30, background = true, history = true, checked = true)
    private val none = allowed.copy(grantedTypes = 0, background = false, history = false)

    private val idle = Work()
    private val running = Work(running = true)
    private val tapped = Work(queued = true, startsNow = true)
    private val backoff = Work(queued = true, retryAt = 9_000L)

    private val wifi = Net()
    private val mobile = Net(metered = true)
    private val offline = Net(online = false)

    private fun standing(
        code: String? = null,
        work: Work = idle,
        net: Net = wifi,
        perms: PermissionSummary = allowed,
        s: Status = synced,
    ) = Standing.of(s.copy(lastError = code), perms, work, net)

    @Test
    fun `an error the app met is never hidden behind Synced`() {
        for (code in SyncError.transient + SyncError.needsUser) for (net in listOf(wifi, mobile, offline)) {
            for (work in listOf(idle, tapped, backoff)) {
                val now = standing(code, work, net)
                assertNotEquals("$code $work $net", Standing.Idle, now)
            }
        }
    }

    @Test
    fun `after a tap the card says syncing, starting or what the run waits for`() {
        val first = setOf(Standing.Running, Standing.Starting, Standing.WaitsForNetwork, Standing.WaitsForWifi)
        for (wifiOnly in listOf(false, true)) for (net in listOf(wifi, mobile, offline)) for (work in listOf(tapped, running)) {
            for (code in SyncError.transient + null) {
                val now = standing(code, work, net, s = synced.copy(wifiOnly = wifiOnly))
                assertTrue("$code $wifiOnly $net $work: $now", now in first)
            }
        }
    }

    @Test
    fun `a paused import says so from the tap on, whatever the work still does`() {
        val paused = synced.copy(importPaused = true, backfillPending = true)
        for (work in listOf(running, idle, tapped)) assertEquals("$work", Standing.Paused, standing(work = work, s = paused))
        // A problem is the more important news, and a finished import has nothing to pause.
        assertEquals(Standing.Problem(SyncError.SERVER), standing(SyncError.SERVER, s = paused))
        assertEquals(Standing.Problem(SyncError.NO_PERMISSION), standing(perms = none, s = paused.copy(healthRead = true)))
        assertEquals(Standing.Idle, standing(s = paused.copy(backfillPending = false)))
    }

    @Test
    fun `a queued run waits for Wi-Fi only when the user chose that and the network is metered`() {
        val wifiOnly = synced.copy(wifiOnly = true)
        assertEquals(Standing.WaitsForWifi, standing(work = tapped, net = mobile, s = wifiOnly))
        assertEquals(Standing.WaitsForWifi, standing(work = Work(queued = true), net = mobile, s = wifiOnly))
        assertEquals(Standing.Starting, standing(work = tapped, net = wifi, s = wifiOnly))
        assertEquals(Standing.Starting, standing(work = tapped, net = mobile))
        assertEquals(Standing.WaitsForNetwork, standing(work = tapped, net = offline, s = wifiOnly))
        // Only the hourly run is queued: nothing is held back that somebody asked for.
        assertEquals(Standing.Idle, standing(net = mobile, s = wifiOnly))
    }

    @Test
    fun `waiting for the network ends when it is back, and the next try is named`() {
        assertEquals(Standing.WaitsForNetwork, standing(SyncError.OFFLINE, net = offline))
        assertEquals(Standing.Retries(9_000L), standing(SyncError.OFFLINE, backoff))
        assertEquals(Standing.Retries(null), standing(SyncError.OFFLINE))
        assertEquals(Standing.Running, standing(SyncError.OFFLINE, running))
    }

    @Test
    fun `a retry says nothing about the network when no run met a problem with it`() {
        // After an outage the hourly run keeps its retry although a later run has
        // synced; a run Android stopped waits like this too.
        for (work in listOf(Work(retryAt = 7_000), backoff)) assertEquals("$work", Standing.Idle, standing(work = work))
    }

    @Test
    fun `a running sync is past a transient problem but not past one the user must fix`() {
        for (code in SyncError.transient) assertEquals(code, Standing.Running, standing(code, running))
        for (code in SyncError.needsUser) assertEquals(code, Standing.Problem(code), standing(code, running))
    }

    @Test
    fun `nothing allowed is a step after pairing and a problem later`() {
        val fresh = synced.copy(lastSuccessAt = null)
        assertEquals(Standing.ChooseData, standing(perms = none, s = fresh))
        assertEquals(Standing.ChooseData, standing(SyncError.NO_PERMISSION, perms = none, s = fresh))
        assertEquals(Standing.ChooseData, standing(work = tapped, perms = none, s = fresh))
        // The first run asks the server before anything is allowed; what it meets there changes nothing.
        for (code in SyncError.transient) assertEquals(code, Standing.ChooseData, standing(code, perms = none, s = fresh))
        assertEquals(Standing.Problem(SyncError.UNAUTHORIZED), standing(SyncError.UNAUTHORIZED, perms = none, s = fresh))
        // Taken back, by the user or by Android: said before the next run gets round to it.
        assertEquals(Standing.Problem(SyncError.NO_PERMISSION), standing(perms = none))
        // Not asked Health Connect yet: nothing is claimed.
        assertEquals(Standing.Idle, standing(perms = PermissionSummary()))
    }

    @Test
    fun `screen time alone is enough for who never chose more, and hides no health data that was withdrawn`() {
        val screenTime = none.copy(usageAccess = true)
        val s = synced.copy(screenTimeWanted = true)
        assertEquals(Standing.Idle, standing(perms = screenTime, s = s))
        assertEquals(Standing.Problem(SyncError.NO_PERMISSION), standing(perms = screenTime, s = s.copy(healthRead = true)))
        assertEquals(Standing.Idle, standing(perms = screenTime.copy(grantedTypes = 1), s = s.copy(healthRead = true)))
    }

    @Test
    fun `before the user has agreed the card asks, whatever the phone still allows from the last connection`() {
        val fresh = synced.copy(lastSuccessAt = null, agreed = false)
        assertEquals(Standing.ChooseData, standing(s = fresh))
        assertEquals(Standing.ChooseData, standing(work = running, s = fresh))
        for (code in SyncError.transient) assertEquals(code, Standing.ChooseData, standing(code, s = fresh))
        assertEquals(Standing.Problem(SyncError.UNAUTHORIZED), standing(SyncError.UNAUTHORIZED, s = fresh))
        // Screen time has a consent of its own and goes out meanwhile; health data that is allowed still waits.
        val sending = synced.copy(agreed = false, screenTimeWanted = true)
        assertEquals(Standing.Idle, standing(perms = none.copy(usageAccess = true), s = sending))
        assertEquals(Standing.ChooseData, standing(perms = allowed.copy(usageAccess = true), s = sending))
    }

    @Test
    fun `Sync now is never offered for what the user has to fix first`() {
        for (code in SyncError.needsUser) assertNotEquals(code, Way.SYNC, wayOut(code))
        assertEquals(Way.PERMISSIONS, wayOut(SyncError.NO_PERMISSION))
        assertEquals(Way.PERMISSIONS, wayOut(SyncError.NO_BACKGROUND))
        assertEquals(Way.RECONNECT, wayOut(SyncError.UNAUTHORIZED))
        assertNull(wayOut(SyncError.APP_TOO_OLD))
        for (code in SyncError.transient) assertEquals(code, Way.SYNC, wayOut(code))
    }

    private fun info(state: WorkInfo.State, attempts: Int = 0, delay: Long = 0, next: Long = Long.MAX_VALUE) = WorkInfo(
        id = UUID.randomUUID(), state = state, tags = emptySet(), outputData = Data.EMPTY, progress = Data.EMPTY,
        runAttemptCount = attempts, initialDelayMillis = delay, nextScheduleTimeMillis = next,
    )

    @Test
    fun `the work is read from WorkManager, and the hourly run in its place says nothing`() {
        val hourly = listOf(info(WorkInfo.State.ENQUEUED, next = 5_000))
        assertEquals(Work(), Work.of(hourly, emptyList()))
        assertEquals(Work(), Work.of(hourly, listOf(info(WorkInfo.State.SUCCEEDED), info(WorkInfo.State.CANCELLED))))
        assertEquals(tapped, Work.of(hourly, listOf(info(WorkInfo.State.ENQUEUED))))
        assertEquals(running, Work.of(hourly, listOf(info(WorkInfo.State.RUNNING, attempts = 1))))
        assertEquals(running, Work.of(listOf(info(WorkInfo.State.RUNNING, attempts = 1)), emptyList()))
        // A follow-up run with a planned pause is queued, but not about to start.
        assertEquals(Work(queued = true), Work.of(hourly, listOf(info(WorkInfo.State.ENQUEUED, delay = 60_000))))
        assertEquals(Work(queued = true), Work.of(hourly, listOf(info(WorkInfo.State.BLOCKED))))
        assertEquals(backoff, Work.of(hourly, listOf(info(WorkInfo.State.ENQUEUED, attempts = 2, next = 9_000))))
        assertEquals(Work(retryAt = 7_000), Work.of(listOf(info(WorkInfo.State.ENQUEUED, attempts = 1, next = 7_000)), emptyList()))
    }
}
