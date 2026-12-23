package dev.healthlog.sync

import androidx.work.Configuration
import androidx.work.NetworkType
import androidx.work.WorkManager
import dev.healthlog.sync.sync.SyncWorker
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** "Only on Wi-Fi" reaches the runs that already wait, not only those queued after it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NetworkChoiceTest {
    private val app = RuntimeEnvironment.getApplication() as SyncApp

    @Test
    fun `runs that wait take the new network and stay the same runs`() = runBlocking {
        if (!WorkManager.isInitialized()) WorkManager.initialize(app, Configuration.Builder().build())
        val wm = WorkManager.getInstance(app)
        suspend fun runs() = wm.getWorkInfosByTagFlow(SyncWorker::class.java.name).first()

        app.appState.setWifiOnly(true)
        SyncWorker.schedulePeriodic(app)
        SyncWorker.syncNow(app)
        val before = runs()
        assertEquals(List(2) { NetworkType.UNMETERED }, before.map { it.constraints.requiredNetworkType })

        app.appState.setWifiOnly(false)
        SyncWorker.networkChoiceChanged(app)
        val after = runs()
        assertEquals(List(2) { NetworkType.CONNECTED }, after.map { it.constraints.requiredNetworkType })
        assertEquals(before.map { it.id }.toSet(), after.map { it.id }.toSet())
    }
}
