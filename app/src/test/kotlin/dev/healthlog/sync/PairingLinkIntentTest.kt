package dev.healthlog.sync

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import dev.healthlog.sync.api.PairingLink
import dev.healthlog.sync.ui.VendorSettings
import dev.healthlog.sync.ui.Vendor
import dev.healthlog.sync.ui.pairingLink
import dev.healthlog.sync.ui.putPairingLink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What goes into and out of the activity as an intent. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PairingLinkIntentTest {
    private val link = PairingLink("https://healthlog.example.org", "hcp_1")

    private fun opened() = Intent(Intent.ACTION_VIEW, Uri.parse("${PairingLink.SCHEME}://pair?server=${link.server}&code=${link.code}"))

    @Test
    fun `a link counts when it is opened, not when Android replays it from the recent apps`() {
        assertEquals(link, opened().pairingLink())
        assertNull(opened().addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY).pairingLink())
        assertNull(Intent(Intent.ACTION_MAIN).pairingLink())
    }

    @Test
    fun `an open link survives a rebuild, a spent one leaves nothing behind`() {
        assertEquals(link, Bundle().apply { putPairingLink(link) }.pairingLink())
        assertNull(Bundle().pairingLink())
    }

    @Test
    fun `the first jump on a Samsung phone is the documented one to the apps that never sleep`() {
        val intent = VendorSettings.targets(Vendor.SAMSUNG).first().intent()
        assertEquals("com.samsung.android.sm.ACTION_OPEN_CHECKABLE_LISTACTIVITY", intent.action)
        assertEquals("com.samsung.android.lool", intent.`package`)
        assertEquals(2, intent.getIntExtra("activity_type", -1))
        // The rest are for versions without it, and lead only near the list.
        assertEquals(listOf<Int?>(null, null, null), VendorSettings.targets(Vendor.SAMSUNG).drop(1).map { it.list })
    }
}
