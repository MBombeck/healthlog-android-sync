package dev.healthlog.sync

import androidx.work.NetworkType
import dev.healthlog.sync.sync.SyncWorker
import dev.healthlog.sync.ui.Background
import dev.healthlog.sync.ui.Fix
import dev.healthlog.sync.ui.Hold
import dev.healthlog.sync.ui.Vendor
import dev.healthlog.sync.ui.VendorSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class BackgroundReliabilityTest {

    private val hour = 3_600_000L
    private val now = 1_795_686_060_000L

    // Standby buckets as UsageStatsManager numbers them.
    private val active = 10
    private val frequent = 30

    @Test
    fun `the user's Restricted setting blocks, whatever else holds`() {
        assertEquals(Hold.BLOCKED, Background.hold(exempt = true, bucket = active, restricted = true))
        assertEquals(Hold.BLOCKED, Background.hold(exempt = false, bucket = null, restricted = true))
    }

    @Test
    fun `an exempt app is not held back by its bucket`() {
        assertEquals(Hold.NONE, Background.hold(exempt = true, bucket = Background.BUCKET_RESTRICTED, restricted = false))
    }

    @Test
    fun `without the exemption the bucket says how hard Android holds the app`() {
        assertEquals(Hold.OPTIMISED, Background.hold(exempt = false, bucket = null, restricted = false))
        assertEquals(Hold.OPTIMISED, Background.hold(exempt = false, bucket = frequent, restricted = false))
        assertEquals(Hold.RARE, Background.hold(exempt = false, bucket = Background.BUCKET_RARE, restricted = false))
        assertEquals(Hold.BLOCKED, Background.hold(exempt = false, bucket = Background.BUCKET_RESTRICTED, restricted = false))
        // STANDBY_BUCKET_NEVER, for an app that was never opened.
        assertEquals(Hold.BLOCKED, Background.hold(exempt = false, bucket = 50, restricted = false))
    }

    @Test
    fun `a pause starts after a day without a successful run`() {
        assertNull(Background.pausedHours(null, null, now))
        assertNull(Background.pausedHours(now - 23 * hour - 59 * 60_000L, null, now))
        assertEquals(24, Background.pausedHours(now - 24 * hour, null, now))
        assertEquals(73, Background.pausedHours(now - 73 * hour - 1, null, now))
    }

    @Test
    fun `runs that started and came to nothing are no pause`() {
        // Everything was withdrawn by hand on Monday; the hourly run has said so since.
        val monday = now - 48 * hour
        assertNull(Background.pausedHours(monday, lastRunAt = now - hour, now))
        // Android let nothing run for months: the last run was the last sync.
        val months = now - 120 * 24 * hour
        assertEquals(120 * 24, Background.pausedHours(months, lastRunAt = months, now))
        // Runs came to nothing for a while, and then none started any more.
        assertEquals(48, Background.pausedHours(monday, lastRunAt = now - 30 * hour, now))
    }

    @Test
    fun `nothing to show when the app is exempt and has run`() {
        assertNull(card(exempt = true, paused = null))
    }

    @Test
    fun `a build with the system dialog asks with it, one without opens the list`() {
        assertEquals(Fix.ALLOW, card(exempt = false, directDialog = true)!!.primary)
        assertEquals(Fix.BATTERY_SETTINGS, card(exempt = false, directDialog = false)!!.primary)
    }

    @Test
    fun `the maker's button sits beside the exemption, and leads once Android lets the app run`() {
        val optimised = card(exempt = false, vendor = Fix.NEVER_SLEEPING)!!
        assertEquals(Fix.ALLOW to Fix.NEVER_SLEEPING, optimised.primary to optimised.secondary)

        // Exempt and still paused: Samsung's sleeping apps are what is left.
        val paused = card(exempt = true, paused = 31, vendor = Fix.NEVER_SLEEPING)!!
        assertEquals(Hold.MAKER, paused.hold)
        assertEquals(31, paused.pausedHours)
        assertEquals(Fix.NEVER_SLEEPING, paused.primary)
        assertNull(paused.secondary)
    }

    @Test
    fun `the card is gone only when every obstacle is settled, and shows the worst one first`() {
        val samsung = Fix.NEVER_SLEEPING
        assertEquals(Hold.OPTIMISED, card(exempt = false, vendor = samsung, hibernates = true)!!.hold)
        assertEquals(Hold.MAKER, card(exempt = true, vendor = samsung, hibernates = true)!!.hold)
        val unused = card(exempt = true, vendor = samsung, hibernates = true, putOff = setOf(Hold.MAKER.name))!!
        assertEquals(Hold.UNUSED to Fix.APP_INFO, unused.hold to unused.primary)
        assertEquals(Hold.UNUSED, card(exempt = true, hibernates = true)!!.hold)
        assertNull(card(exempt = true, vendor = samsung, putOff = setOf(Hold.MAKER.name)))
        assertNull(card(exempt = true, hibernates = true, putOff = setOf(Hold.UNUSED.name)))
        // Other makers have no list to be on.
        assertNull(card(exempt = true, vendor = Fix.AUTOSTART))
    }

    @Test
    fun `only what has not stopped the app yet can be put off, and a pause brings it back`() {
        assertTrue(card(exempt = true, vendor = Fix.NEVER_SLEEPING)!!.canWait)
        assertTrue(card(exempt = true, hibernates = true)!!.canWait)
        assertFalse(card(exempt = false, hibernates = true)!!.canWait)
        assertFalse(card(exempt = false, restricted = true)!!.canWait)
        val all = Hold.entries.map { it.name }.toSet()
        val paused = card(exempt = true, paused = 30, vendor = Fix.NEVER_SLEEPING, hibernates = true, putOff = all)!!
        assertEquals(Hold.MAKER, paused.hold)
        assertFalse(paused.canWait)
        // Samsung's list may not be the reason: Android's own pause is one tap away too.
        assertEquals(Fix.APP_INFO, paused.secondary)
        // Putting off never reaches what Android does to the app right now.
        assertEquals(Hold.OPTIMISED, card(exempt = false, putOff = all)!!.hold)
        assertEquals(Hold.BLOCKED, card(exempt = false, restricted = true, putOff = all)!!.hold)
    }

    @Test
    fun `Restricted is undone on the app's own page`() {
        val c = card(exempt = false, restricted = true)!!
        assertEquals(Hold.BLOCKED, c.hold)
        assertEquals(Fix.APP_INFO, c.primary)
        assertEquals(Fix.MAKER_TIPS, c.secondary)
    }

    @Test
    fun `a rarely started app keeps its cause next to the pause`() {
        val c = card(exempt = false, bucket = Background.BUCKET_RARE, paused = 40)!!
        assertEquals(Hold.RARE, c.hold)
        assertEquals(40, c.pausedHours)
        assertEquals(Fix.ALLOW, c.primary)
    }

    @Test
    fun `makers are told apart by name, sub-brands included`() {
        assertEquals(Vendor.SAMSUNG, Vendor.of("samsung"))
        assertEquals(Vendor.XIAOMI, Vendor.of("Xiaomi"))
        assertEquals(Vendor.XIAOMI, Vendor.of(" Redmi "))
        assertEquals(Vendor.XIAOMI, Vendor.of("POCO"))
        assertEquals(Vendor.OTHER, Vendor.of("Google"))
        assertEquals(Vendor.OTHER, Vendor.of(null))
    }

    @Test
    fun `a maker's jump is offered only when its settings app is on the phone`() {
        val none: (String) -> Boolean = { false }
        assertEquals(Fix.NEVER_SLEEPING, VendorSettings.fix(Vendor.SAMSUNG) { it == "com.samsung.android.sm" })
        assertEquals(Fix.MAKER_TIPS, VendorSettings.fix(Vendor.SAMSUNG, none))
        assertEquals(Fix.AUTOSTART, VendorSettings.fix(Vendor.XIAOMI) { it == "com.miui.securitycenter" })
        assertEquals(Fix.MAKER_TIPS, VendorSettings.fix(Vendor.XIAOMI, none))
        // Another maker's app on the phone gives no jump.
        assertEquals(Fix.MAKER_TIPS, VendorSettings.fix(Vendor.OTHER) { true })
        assertEquals(Fix.MAKER_TIPS, VendorSettings.fix(Vendor.XIAOMI) { it == "com.samsung.android.lool" })
    }

    @Test
    fun `every maker screen names its package and a class or an action`() {
        for (vendor in listOf(Vendor.SAMSUNG, Vendor.XIAOMI)) {
            val targets = VendorSettings.targets(vendor)
            assertTrue(targets.isNotEmpty())
            assertTrue(targets.all { (it.cls == null) != (it.action == null) })
        }
        assertTrue(VendorSettings.targets(Vendor.OTHER).isEmpty())
    }

    @Test
    fun `a first import goes into the foreground when Android lets it, and not while it is paused`() {
        val manual = SyncWorker.TRIGGER_MANUAL
        val cont = SyncWorker.TRIGGER_CONTINUE
        val periodic = SyncWorker.TRIGGER_PERIODIC
        fun wanted(trigger: String, pending: Boolean = true, front: Boolean = false, unrestricted: Boolean = false, held: Boolean = false) =
            SyncWorker.foregroundWanted(trigger, pending, front, unrestricted, held)

        assertTrue(wanted(manual))
        // Started by itself after pairing or by the previous slice, with the app open.
        assertTrue(wanted(cont, front = true))
        assertTrue(wanted(periodic, front = true))
        // In the background Android refuses the service, except with the battery exemption.
        assertFalse(wanted(cont))
        assertFalse(wanted(periodic))
        assertTrue(wanted(cont, unrestricted = true))
        assertTrue(wanted(periodic, unrestricted = true))
        // The user has paused it, or Android's six hours for the day are used up.
        for (trigger in listOf(manual, cont, periodic)) assertFalse(wanted(trigger, front = true, unrestricted = true, held = true))
        // Once the history is in, every run is short.
        assertFalse(wanted(manual, pending = false, front = true, unrestricted = true))
    }

    @Test
    fun `only Wi-Fi waits for an unmetered network`() {
        assertEquals(NetworkType.UNMETERED, SyncWorker.networkType(wifiOnly = true))
        assertEquals(NetworkType.CONNECTED, SyncWorker.networkType(wifiOnly = false))
    }

    @Test
    fun `the battery exemption permission is in the GitHub build only`() {
        val permission = "android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS"
        assertFalse(permission in File("src/main/AndroidManifest.xml").readText().permissions())
        assertTrue(permission in File("src/github/AndroidManifest.xml").readText().permissions())
    }

    private fun String.permissions(): List<String> =
        Regex("""<uses-permission\s+android:name="([^"]+)"""").findAll(this).map { it.groupValues[1] }.toList()

    private fun card(
        exempt: Boolean,
        bucket: Int? = null,
        restricted: Boolean = false,
        paused: Int? = null,
        directDialog: Boolean = true,
        vendor: Fix = Fix.MAKER_TIPS,
        hibernates: Boolean = false,
        putOff: Set<String> = emptySet(),
    ) = Background.card(exempt, bucket, restricted, paused, directDialog, vendor, hibernates, putOff)
}
