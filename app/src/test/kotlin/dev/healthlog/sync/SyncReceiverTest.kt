package dev.healthlog.sync

import android.app.Notification
import android.content.Intent
import android.os.Looper
import androidx.work.Configuration
import androidx.work.NetworkType
import androidx.work.WorkManager
import dev.healthlog.sync.sync.Notifier
import dev.healthlog.sync.sync.SyncReceiver
import dev.healthlog.sync.sync.SyncWorker
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun nothingLeftFromTheTestBefore() {
        if (!WorkManager.isInitialized()) WorkManager.initialize(app, Configuration.Builder().build())
        // WorkManager and the store both outlive a test, and other classes use them too.
        runBlocking { app.disconnect() }
    }

    /** The runs that are planned, after everything asked of WorkManager so far is done. */
    private fun runs() = runBlocking {
        val wm = WorkManager.getInstance(app)
        wm.pruneWork().result.get()
        wm.getWorkInfosByTagFlow(SyncWorker::class.java.name).first()
    }

    /** Hands [intent] to the receiver and waits until it is done with it, which takes the main thread and the store. */
    private fun receive(intent: Intent) {
        SyncReceiver().onReceive(app, intent)
        val work = app.scope.coroutineContext.job
        val end = System.nanoTime() + 10_000_000_000
        while (work.children.any()) {
            assertTrue("The receiver did not finish.", System.nanoTime() < end)
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    @Test
    fun `an app update plans the hourly run anew without anyone opening the app`() {
        runBlocking {
            state.savePairing("https://home.example.org/", "sealed")
            // As a version before planned it.
            SyncWorker.schedulePeriodic(app)
            state.setWifiOnly(true)
        }
        val before = runs().single()
        assertEquals(NetworkType.CONNECTED, before.constraints.requiredNetworkType)

        val update = Intent(Intent.ACTION_MY_PACKAGE_REPLACED).setPackage(app.packageName)
        assertEquals(
            listOf(SyncReceiver::class.java.name),
            app.packageManager.queryBroadcastReceivers(update, 0).map { it.activityInfo.name },
        )
        receive(update)
        val after = runs().single()
        assertEquals(NetworkType.UNMETERED, after.constraints.requiredNetworkType)
        assertEquals(before.id, after.id)
    }

    @Test
    fun `without a connection an update plans nothing`() {
        receive(Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        assertEquals(emptyList<Any>(), runs())
    }

    /** Google Play allows a foreground service only when the user can stop it. */
    @Test
    fun `the notification of the first import has one button, and that pauses it`() {
        val notification: Notification = Notifier.progress(app)
        val button = notification.actions.single()
        assertEquals(app.getString(R.string.import_pause), button.title)
        val intent = shadowOf(button.actionIntent).savedIntent
        assertEquals(SyncReceiver::class.java.name, intent.component!!.className)

        assertFalse(runBlocking { state.importHeld() })
        receive(intent)
        assertTrue(runBlocking { state.importHeld() })
    }

    @Test
    fun `a paused import stays out of the foreground until the user opens the app or syncs`() = runBlocking {
        for (start in listOf<suspend () -> Unit>({ SyncWorker.syncOnOpen(app) }, { SyncWorker.syncNow(app) })) {
            state.holdImport()
            // A change alone is no wish to go on with it, nor is the hourly run.
            SyncWorker.syncAfterChange(app)
            SyncWorker.schedulePeriodic(app)
            assertTrue(state.importHeld(now = Long.MAX_VALUE - 1))
            start()
            assertFalse(state.importHeld())
        }
        // After Android's six hours only for a while.
        state.holdImport(until = 1_000)
        assertTrue(state.importHeld(now = 999))
        assertFalse(state.importHeld(now = 1_000))
    }
}
