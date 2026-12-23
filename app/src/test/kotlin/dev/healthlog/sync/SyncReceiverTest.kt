package dev.healthlog.sync

import android.content.Intent
import android.os.Looper
import androidx.work.Configuration
import androidx.work.NetworkType
import androidx.work.WorkManager
import dev.healthlog.sync.sync.SyncReceiver
import dev.healthlog.sync.sync.SyncWorker
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SyncReceiverTest {
    private val app = RuntimeEnvironment.getApplication() as SyncApp
    private val state get() = app.appState

    @Before
    fun workManager() {
        if (!WorkManager.isInitialized()) WorkManager.initialize(app, Configuration.Builder().build())
        // It outlives a test, with the runs of the one before.
        WorkManager.getInstance(app).cancelAllWork().result.get()
    }

    private fun runs() = runBlocking {
        WorkManager.getInstance(app).getWorkInfosByTagFlow(SyncWorker::class.java.name).first().filter { !it.state.isFinished }
    }

    /** The receiver works on the main thread and in the stores behind it. */
    private fun waitFor(what: () -> Boolean) {
        repeat(100) {
            shadowOf(Looper.getMainLooper()).idle()
            if (what()) return
            Thread.sleep(20)
        }
        assertTrue(what())
    }

    @Test
    fun `an app update plans the hourly run anew without anyone opening the app`() {
        runBlocking {
            state.savePairing("https://home.example.org/", "sealed")
            // As a version before planned it.
            SyncWorker.schedulePeriodic(app)
            state.setWifiOnly(true)
        }
        waitFor { runs().size == 1 }
        val before = runs().single()
        assertEquals(NetworkType.CONNECTED, before.constraints.requiredNetworkType)

        val update = Intent(Intent.ACTION_MY_PACKAGE_REPLACED).setPackage(app.packageName)
        assertEquals(
            listOf(SyncReceiver::class.java.name),
            app.packageManager.queryBroadcastReceivers(update, 0).map { it.activityInfo.name },
        )
        SyncReceiver().onReceive(app, update)
        waitFor { runs().single().constraints.requiredNetworkType == NetworkType.UNMETERED }
        assertEquals(before.id, runs().single().id)
    }

    @Test
    fun `without a connection an update plans nothing`() {
        SyncReceiver().onReceive(app, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        waitFor { true }
        Thread.sleep(200)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(runs().isEmpty())
    }
}
