package dev.healthlog.sync.health

import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectFeatures
import dev.healthlog.sync.SyncError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The decision itself, without a phone: what each Health Connect answer leads to. */
class HealthConnectGateTest {

    private val available = HealthConnectFeatures.FEATURE_STATUS_AVAILABLE
    private val unavailable = HealthConnectFeatures.FEATURE_STATUS_UNAVAILABLE

    private fun ready(background: Int, history: Int) =
        HealthConnectGate.readiness(HealthConnectClient.SDK_AVAILABLE) { feature ->
            when (feature) {
                HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_IN_BACKGROUND -> background
                HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_HISTORY -> history
                else -> unavailable
            }
        }

    @Test
    fun bothReadsAvailableIsReady() {
        assertEquals(Readiness.READY, ready(available, available))
    }

    @Test
    fun aMissingReadBlocksInsteadOfSyncingPart() {
        assertEquals(Readiness.FEATURES_MISSING, ready(unavailable, available))
        assertEquals(Readiness.FEATURES_MISSING, ready(available, unavailable))
        assertEquals(Readiness.FEATURES_MISSING, ready(unavailable, unavailable))
    }

    @Test
    fun missingOrOldHealthConnectGoesToTheStore() {
        val r = HealthConnectGate.readiness(HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED) { available }
        assertEquals(Readiness.INSTALL_OR_UPDATE, r)
        assertTrue(HealthConnectGate.storeCanFix(r))
    }

    @Test
    fun unavailableHealthConnectHasNoWayOut() {
        val r = HealthConnectGate.readiness(HealthConnectClient.SDK_UNAVAILABLE) { available }
        assertEquals(Readiness.UNSUPPORTED, r)
        assertFalse(HealthConnectGate.storeCanFix(r))
    }

    @Test
    fun anUpdateBringsMissingFeatures() {
        assertTrue(HealthConnectGate.storeCanFix(Readiness.FEATURES_MISSING))
        assertFalse(HealthConnectGate.storeCanFix(Readiness.READY))
    }

    @Test
    fun everyClosedGateIsAProblemOnlyTheUserCanFix() {
        assertNull(HealthConnectGate.errorCode(Readiness.READY))
        for (r in Readiness.entries - Readiness.READY) {
            val code = HealthConnectGate.errorCode(r)!!
            assertTrue("$r -> $code", code in SyncError.needsUser)
        }
        assertEquals(SyncError.HEALTH_CONNECT_UNAVAILABLE, HealthConnectGate.errorCode(Readiness.INSTALL_OR_UPDATE))
        assertEquals(SyncError.HEALTH_CONNECT_OUTDATED, HealthConnectGate.errorCode(Readiness.FEATURES_MISSING))
        assertEquals(SyncError.HEALTH_CONNECT_UNSUPPORTED, HealthConnectGate.errorCode(Readiness.UNSUPPORTED))
    }

    @Test
    fun theGateAsksForBothReadsThePermissionsNeed() {
        assertEquals(
            setOf(HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_IN_BACKGROUND, HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_HISTORY),
            HealthConnectGate.REQUIRED_FEATURES.toSet(),
        )
        assertTrue(RecordKinds.BACKGROUND in RecordKinds.permissions(RecordKinds.all))
        assertTrue(RecordKinds.HISTORY in RecordKinds.permissions(RecordKinds.all))
    }
}
