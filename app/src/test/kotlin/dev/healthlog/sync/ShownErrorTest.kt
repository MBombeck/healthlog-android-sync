package dev.healthlog.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The stored error is what the last failed run met; the card shows it only while it still holds. */
class ShownErrorTest {
    @Test
    fun `offline shows only while there is no network`() {
        assertEquals(SyncError.OFFLINE, SyncError.shown(SyncError.OFFLINE, running = false, online = false))
        assertNull(SyncError.shown(SyncError.OFFLINE, running = false, online = true))
        assertNull(SyncError.shown(SyncError.OFFLINE, running = true, online = true))
    }

    @Test
    fun `a running sync is past a transient problem but not past one the user must fix`() {
        for (code in SyncError.transient) assertNull(code, SyncError.shown(code, running = true, online = true))
        for (code in SyncError.needsUser) assertEquals(code, SyncError.shown(code, running = true, online = true))
        assertEquals(SyncError.SERVER, SyncError.shown(SyncError.SERVER, running = false, online = true))
        assertNull(SyncError.shown(null, running = false, online = false))
    }
}
