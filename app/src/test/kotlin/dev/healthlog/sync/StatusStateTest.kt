package dev.healthlog.sync

import android.app.NotificationManager
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import dev.healthlog.sync.api.StateResponse
import dev.healthlog.sync.api.WireAggregate
import dev.healthlog.sync.health.DataGroup
import dev.healthlog.sync.health.RecordKinds
import dev.healthlog.sync.sync.Notifier
import dev.healthlog.sync.sync.startOver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/** What the status screen reads while a run is going, not only after it ended. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StatusStateTest {
    private val state = AppState(RuntimeEnvironment.getApplication())

    /** The store outlives a test; a new pairing starts it over. */
    @Before
    fun pair() {
        runBlocking { state.savePairing("https://healthlog.example.org/", "sealed") }
    }

    @Test
    fun `an error from an earlier run goes when a run gets past its checks, and can notify again later`() = runBlocking {
        val pairing = state.pairingId()
        assertTrue(state.recordError(SyncError.NO_PERMISSION, pairing))
        assertFalse(state.recordError(SyncError.NO_PERMISSION, pairing))
        assertEquals(SyncError.NO_PERMISSION, state.status.first().lastError)

        state.clearError()

        assertNull(state.status.first().lastError)
        assertNull(state.lastError())
        // Nothing else of the status moved: no run has succeeded yet.
        assertNull(state.status.first().lastSuccessAt)
        // The same problem coming back later is a new problem.
        assertTrue(state.recordError(SyncError.NO_PERMISSION, pairing))
    }

    @Test
    fun `the app asks for notifications once, and once more after the permission was there and went`() = runBlocking {
        state.notificationsAllowed()
        assertTrue(state.firstNotificationAsk())
        assertFalse(state.firstNotificationAsk())
        state.notificationsAllowed()
        assertTrue(state.firstNotificationAsk())
        assertFalse(state.firstNotificationAsk())
    }

    @Test
    fun `a background hint stays put off`() = runBlocking {
        state.putOff("MAKER")
        state.putOff("UNUSED")
        assertEquals(setOf("MAKER", "UNUSED"), state.status.first().putOff)
    }

    @Test
    fun `a new connection has to be agreed to, and one in use from before the app asked goes on`() = runBlocking {
        assertFalse(state.status.first().agreed)
        // Screen time that went out is no yes to health data.
        state.recordSuccess(at = 1_000, sent = 1, backfillPending = false)
        assertFalse(state.status.first().agreed)

        state.agree(offered = setOf(DataGroup.BODY), on = setOf(DataGroup.BODY))
        assertTrue(state.status.first().agreed)
        state.savePairing("https://new.example.org/", "sealed too")
        assertFalse(state.status.first().agreed)

        // A run of the old connection that is still going is no yes to the new one.
        state.recordImportTypes(state.pairingId(), setOf("WeightRecord"))
        assertFalse(state.status.first().agreed)
        assertEquals(setOf(DataGroup.CYCLE), state.status.first().groupsOff)

        // As an update finds it, with nothing about agreeing stored: in use, or never.
        assertTrue(AppState.agreed(stored = null, healthRead = true, lastSuccessAt = null))
        assertTrue(AppState.agreed(stored = null, healthRead = false, lastSuccessAt = 1_000))
        assertFalse(AppState.agreed(stored = null, healthRead = false, lastSuccessAt = null))
    }

    @Test
    fun `a run stops sending once a group is switched off or the phone is paired again, and writes nothing for the new pairing`() = runBlocking {
        val old = state.pairingId()!!
        state.agree(offered = setOf(DataGroup.BODY, DataGroup.SLEEP), on = setOf(DataGroup.BODY))
        val off = state.status.first().groupsOff
        assertTrue(state.stillAllows(old, off))
        state.agree(offered = setOf(DataGroup.BODY, DataGroup.SLEEP), on = setOf(DataGroup.BODY, DataGroup.SLEEP))
        assertTrue(state.stillAllows(old, off))
        state.agree(offered = setOf(DataGroup.BODY, DataGroup.SLEEP), on = setOf(DataGroup.SLEEP))
        assertFalse(state.stillAllows(old, off))

        state.savePairing("https://new.example.org/", "sealed too")
        assertFalse(state.stillAllows(old, state.status.first().groupsOff))
        state.recordImportTypes(old, setOf("WeightRecord"))
        state.recordOffer(old, StateResponse(wantedTypes = listOf("WeightRecord")))
        assertFalse(state.status.first().healthRead)
        assertNull(state.status.first().usefulTypes)
    }

    @Test
    fun `a group keeps its switch while the server does not offer it`() = runBlocking {
        state.agree(offered = setOf(DataGroup.BODY, DataGroup.CYCLE), on = setOf(DataGroup.BODY))
        assertEquals(setOf(DataGroup.CYCLE), state.status.first().groupsOff)
        state.agree(offered = setOf(DataGroup.BODY, DataGroup.SLEEP), on = setOf(DataGroup.SLEEP))
        assertEquals(setOf(DataGroup.BODY, DataGroup.CYCLE), state.status.first().groupsOff)
        state.agree(offered = setOf(DataGroup.BODY, DataGroup.CYCLE), on = setOf(DataGroup.BODY, DataGroup.CYCLE))
        assertTrue(state.status.first().groupsOff.isEmpty())
    }

    @Test
    fun `the cycle stays off for a connection until the user has switched it on there`() = runBlocking {
        val everything = RecordKinds.permissions(RecordKinds.all)
        val offer = StateResponse(wantedTypes = listOf("WeightRecord", "MenstruationFlowRecord", "SexualActivityRecord"))
        suspend fun read() = state.status.first().let { s -> RecordKinds.select(everything, offer) { it.group !in s.groupsOff }.kinds.map { it.name } }

        // Not offered when the user chose; the server lists it later, and the last connection left the permissions.
        state.agree(offered = setOf(DataGroup.BODY), on = setOf(DataGroup.BODY))
        assertEquals(listOf("WeightRecord"), read())
        val offered = RecordKinds.chosen(RecordKinds.useful(offer), emptySet())
        assertEquals(setOf(DataGroup.BODY), RecordKinds.preset(offered, state.status.first().groupsOff, everything))

        val both = setOf(DataGroup.BODY, DataGroup.CYCLE)
        state.agree(offered = both, on = both)
        assertEquals(3, read().size)
        // Not offered for a while, it keeps what was chosen; a new connection asks again.
        state.agree(offered = setOf(DataGroup.BODY), on = setOf(DataGroup.BODY))
        assertEquals(3, read().size)
        state.savePairing("https://new.example.org/", "sealed too")
        assertEquals(listOf("WeightRecord"), read())
    }

    @Test
    fun `screen time that goes out before the user chose leaves the first import to come`() = runBlocking {
        state.recordSuccess(at = 1_000, sent = 1, backfillPending = false)
        // Nothing is being imported yet, and the screen does not say so.
        assertFalse(state.status.first().backfillPending)
        state.agree(offered = setOf(DataGroup.BODY), on = setOf(DataGroup.BODY))
        state.recordImportTypes(state.pairingId(), setOf("WeightRecord"))
        assertTrue(state.status.first().backfillPending)
    }

    @Test
    fun `what the server takes is kept for the screens, and an answer without any type changes nothing`() = runBlocking {
        assertNull(state.status.first().usefulTypes)
        state.recordOffer(state.pairingId(), StateResponse(wantedTypes = listOf("WeightRecord", "SomethingNewRecord"), wantedAggregates = listOf(WireAggregate.STEPS)))
        assertEquals(setOf("StepsRecord", "WeightRecord"), state.status.first().usefulTypes)
        state.recordOffer(state.pairingId(), StateResponse())
        assertEquals(setOf("StepsRecord", "WeightRecord"), state.status.first().usefulTypes)
    }

    @Test
    fun `first-import progress is there before the first run has ended`() = runBlocking {
        state.recordBackfillProgress(done = 3, total = 26)
        val during = state.status.first()
        assertEquals(3, during.backfillDone)
        assertEquals(26, during.backfillTotal)
        assertTrue(during.backfillPending)
        assertNull(during.lastSuccessAt)

        state.recordSuccess(at = 1_000, sent = 10, backfillPending = false, backfillDone = 26, backfillTotal = 26)
        val after = state.status.first()
        assertEquals(26, after.backfillDone)
        assertFalse(after.backfillPending)
    }

    @Test
    fun `an import with a type that could not be read is not done`() = runBlocking {
        state.recordImportTypes(state.pairingId(), setOf("WeightRecord", "StepsRecord"))
        state.recordSuccess(at = 1_000, sent = 10, backfillPending = false, backfillDone = 1, backfillTotal = 2)
        assertTrue(state.status.first().backfillPending)
        state.recordSuccess(at = 2_000, sent = 10, backfillPending = false, backfillDone = 2, backfillTotal = 2)
        assertFalse(state.status.first().backfillPending)
    }

    @Test
    fun `a problem met while notifications are off is said once they are on`() = runBlocking {
        val pairing = state.pairingId()
        assertFalse(state.recordError(SyncError.UNAUTHORIZED, pairing, heard = false))
        assertEquals(SyncError.UNAUTHORIZED, state.status.first().lastError)
        assertTrue(state.recordError(SyncError.UNAUTHORIZED, pairing))
        assertFalse(state.recordError(SyncError.UNAUTHORIZED, pairing))
    }

    @Test
    fun `whether a problem can be heard follows the phone's settings`() {
        val context = RuntimeEnvironment.getApplication()
        val manager = context.getSystemService(NotificationManager::class.java)
        assertTrue(Notifier.heard(context))
        shadowOf(manager).setNotificationsEnabled(false)
        assertFalse(Notifier.heard(context))
        shadowOf(manager).setNotificationsEnabled(true)
        assertTrue(Notifier.heard(context))
    }

    @Test
    fun `what the user left out by hand is no news, a type the server asks for later is, once it can be heard`() = runBlocking {
        val leftOut = setOf("BloodGlucoseRecord")
        assertFalse(state.claimMissingNotice(leftOut))
        assertFalse(state.claimMissingNotice(leftOut))
        assertFalse(state.claimMissingNotice(leftOut + "HeightRecord", heard = false))
        assertTrue(state.claimMissingNotice(leftOut + "HeightRecord"))
        assertFalse(state.claimMissingNotice(leftOut + "HeightRecord"))
        // Nothing missing at first is an answer too.
        state.savePairing("https://new.example.org/", "sealed too")
        assertFalse(state.claimMissingNotice(emptySet()))
        assertTrue(state.claimMissingNotice(leftOut))
    }

    @Test
    fun `a type that joins after the first import puts the import on again from its first run`() = runBlocking {
        val pairing = state.pairingId()
        state.recordImportTypes(pairing, setOf("WeightRecord", "StepsRecord"))
        state.recordSuccess(at = 1_000, sent = 10, backfillPending = false, backfillDone = 2, backfillTotal = 2)
        // Fewer types, or the same ones, bring nothing new.
        state.recordImportTypes(pairing, setOf("WeightRecord"))
        state.recordImportTypes(pairing, setOf("WeightRecord"))
        assertFalse(state.status.first().backfillPending)

        state.recordImportTypes(pairing, setOf("WeightRecord", "SleepSessionRecord"))
        val status = state.status.first()
        assertTrue(status.backfillPending)
        assertEquals(1 to 2, status.backfillDone to status.backfillTotal)
    }

    @Test
    fun `a stored file that no longer parses starts over instead of failing every read`() = runBlocking {
        val file = File.createTempFile("spoiled", ".preferences_pb").apply { writeBytes(ByteArray(64) { 0x7f }) }
        val scope = CoroutineScope(Job())
        try {
            assertTrue(PreferenceDataStoreFactory.create(startOver, scope = scope) { file }.data.first().asMap().isEmpty())
        } finally {
            scope.cancel()
            file.delete()
        }
    }

    @Test
    fun `when the file with the pairing no longer parses the app asks to connect again`() = runBlocking {
        val file = File.createTempFile("spoiled", ".preferences_pb").apply { writeBytes(ByteArray(64) { 0x7f }) }
        val scope = CoroutineScope(Job())
        try {
            val left = PreferenceDataStoreFactory.create(connectAgain, scope = scope) { file }.data.first()
            assertEquals(mapOf("last_error" to SyncError.RESTORED), left.asMap().mapKeys { it.key.name })
        } finally {
            scope.cancel()
            file.delete()
        }
    }
}
