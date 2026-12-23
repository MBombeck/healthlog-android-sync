package dev.healthlog.sync

import android.provider.Settings
import dev.healthlog.sync.api.StateResponse
import dev.healthlog.sync.api.WireAggregate
import dev.healthlog.sync.screen.UsageAccess
import dev.healthlog.sync.ui.BatteryExemption
import dev.healthlog.sync.ui.privacyPoints
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/** What the build for Google Play asks for, and what it leaves to the GitHub build. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlayBuildTest {
    private val context = RuntimeEnvironment.getApplication()

    /** play/permissions.md gives the reason for each; a new permission without one fails here. */
    @Test
    fun `every permission has its reason in the list for Google Play, and the list has no other`() {
        val reasons = File("../play/permissions.md").readLines()
            .mapNotNull { Regex("""^\| `([^`]+)` \| (.+) \|$""").find(it)?.destructured }
            .associate { (permission, why) -> permission to why.trim() }
        // The test activity of the debug build brings one along; the release build is what ships.
        val ofTests = if (BuildConfig.DEBUG) setOf("android.permission.REORDER_TASKS") else emptySet()
        assertEquals(reasons.keys.sorted(), (MergedManifest.permissions - ofTests).sorted())
        for ((permission, why) in reasons) assertTrue(permission, why.length > 20)
    }

    @Test
    fun `it has no view of the installed apps`() {
        assertFalse(MergedManifest.queriedIntents.isEmpty())
        assertTrue(MergedManifest.queriedIntents.none { "android.intent.action.MAIN" in it })
    }

    @Test
    fun `it offers no screen time, whatever the server lists`() = runBlocking {
        assertFalse(UsageAccess.OFFERED)
        assertNull(UsageAccess.source(context) { true })
        val state = AppState(context)
        state.savePairing("https://healthlog.example.org/", "sealed")
        state.recordOffer(StateResponse(wantedTypes = listOf("WeightRecord"), wantedAggregates = listOf(WireAggregate.SCREEN_TIME)))
        assertFalse(state.status.first().screenTimeWanted)
        assertTrue(privacyPoints.none { (title, _) -> title == R.string.privacy_screen_time_title })
    }

    @Test
    fun `the battery exemption leads to the system's list`() {
        assertFalse(BatteryExemption.DIRECT_DIALOG)
        assertEquals(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS, BatteryExemption.dialog(context.packageName).action)
    }
}
