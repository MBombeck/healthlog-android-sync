package dev.healthlog.sync

import dev.healthlog.sync.screen.UsageAccess
import dev.healthlog.sync.ui.BatteryExemption
import org.junit.Assert.assertTrue
import org.junit.Test

/** The GitHub build keeps what Google Play leaves no room for. */
class GithubBuildTest {
    @Test
    fun `screen time and the direct battery dialog are in this build`() {
        assertTrue(UsageAccess.OFFERED)
        assertTrue(BatteryExemption.DIRECT_DIALOG)
        assertTrue("android.permission.PACKAGE_USAGE_STATS" in MergedManifest.permissions)
        assertTrue("android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS" in MergedManifest.permissions)
        val main = "android.intent.action.MAIN"
        assertTrue(MergedManifest.queriedIntents.containsAll(listOf(setOf(main, "android.intent.category.HOME"), setOf(main, "android.intent.category.LAUNCHER"))))
    }
}
