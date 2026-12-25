package dev.healthlog.sync.health

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.health.connect.client.PermissionController
import dev.healthlog.sync.MergedManifest
import dev.healthlog.sync.ui.PrivacyActivity
import dev.healthlog.sync.ui.VendorSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * The merged manifest and the Health Connect client on the oldest supported
 * Android (9), the last one with Health Connect as a Play Store app (13), and
 * the first with Health Connect in the system (14). Each test runs once per
 * version.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 33, 34])
class HealthConnectPlatformTest {

    private val context = RuntimeEnvironment.getApplication()
    private val pm get() = context.packageManager
    private val playStoreApp get() = Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE

    @Test
    fun runsFromAndroid9() {
        assertEquals(Build.VERSION_CODES.P, context.applicationInfo.minSdkVersion)
    }

    /** Each health permission has to be explained to Google Play, so one nobody uses is as wrong as a missing one. */
    @Test
    fun declaresExactlyTheHealthPermissionsItUses() {
        val used = RecordKinds.all.filter {
            RecordEncoder.supports(it) || HealthConnectSource.dailyMetric(it) != null || it.inWorkouts
        }
        assertEquals("types nothing reads", emptyList<String>(), (RecordKinds.all - used.toSet()).map { it.name })
        val declared = MergedManifest.permissions.filter { it.startsWith("android.permission.health.") }
        val expected = used.map { it.readPermission }.toSet() + RecordKinds.BACKGROUND + RecordKinds.HISTORY + RecordKinds.ROUTES
        assertEquals(expected.sorted(), declared.sorted())
        val requested = pm.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions!!.toSet()
        assertTrue(requested.containsAll(expected))
    }

    /** Health Connect from the Play Store (Android 9 to 13) opens the policy with this action. */
    @Test
    fun playStoreHealthConnectFindsThePrivacyPolicy() {
        val hits = pm.queryIntentActivities(
            Intent("androidx.health.ACTION_SHOW_PERMISSIONS_RATIONALE").setPackage(context.packageName),
            0,
        )
        assertEquals(listOf(PrivacyActivity::class.java.name), hits.map { it.activityInfo.name })
        assertTrue(hits.single().activityInfo.exported)
    }

    /** The system's Health Connect (Android 14 and later) opens it through the alias. */
    @Test
    fun systemHealthConnectFindsThePrivacyPolicy() {
        val hits = pm.queryIntentActivities(
            Intent("android.intent.action.VIEW_PERMISSION_USAGE")
                .addCategory("android.intent.category.HEALTH_PERMISSIONS")
                .setPackage(context.packageName),
            0,
        )
        assertEquals(1, hits.size)
        val info = hits.single().activityInfo
        assertEquals(PrivacyActivity::class.java.name, info.targetActivity ?: info.name)
        assertEquals("android.permission.START_VIEW_PERMISSION_USAGE", info.permission)
    }

    /** Package visibility (Android 11 and later) needs the provider in <queries>. */
    @Test
    fun manifestDeclaresTheHealthConnectApp() {
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(File("src/main/AndroidManifest.xml"))
        val packages = doc.getElementsByTagName("package")
        val names = (0 until packages.length).map {
            packages.item(it).attributes.getNamedItemNS("http://schemas.android.com/apk/res/android", "name").nodeValue
        }
        // And the makers' settings apps, so the background card can tell whether its jump exists.
        assertEquals(listOf(HealthConnectGate.PROVIDER) + VendorSettings.packages, names)
    }

    /**
     * One permission contract, two screens: the Play Store app's on 9 to 13,
     * the system's on 14 and later.
     */
    @Test
    fun permissionRequestGoesToTheRightHealthConnect() {
        val intent = PermissionController.createRequestPermissionResultContract()
            .createIntent(context, RecordKinds.permissions(RecordKinds.all))
        if (playStoreApp) {
            assertEquals("androidx.health.ACTION_REQUEST_PERMISSIONS", intent.action)
            assertEquals(HealthConnectGate.PROVIDER, intent.`package`)
        } else {
            assertNotEquals("androidx.health.ACTION_REQUEST_PERMISSIONS", intent.action)
            assertNotEquals(HealthConnectGate.PROVIDER, intent.`package`)
        }
    }

    @Test
    fun settingsOpenTheRightHealthConnect() {
        val expected = if (playStoreApp) {
            "androidx.health.ACTION_HEALTH_CONNECT_SETTINGS"
        } else {
            "android.health.connect.action.HEALTH_HOME_SETTINGS"
        }
        assertEquals(expected, HealthConnectGate.settingsIntent().action)
    }

    @Test
    fun storeIntentOpensHealthConnectInThePlayStore() {
        val intent = HealthConnectGate.storeIntent(context)
        assertEquals("com.android.vending", intent.`package`)
        assertEquals("market", intent.data!!.scheme)
        assertEquals(HealthConnectGate.PROVIDER, intent.data!!.getQueryParameter("id"))
        assertEquals(context.packageName, intent.getStringExtra("callerId"))
    }

    /** The store has nothing for a Health Connect that is part of the system, so nobody is sent there, least of all by itself. */
    @Test
    fun anUpdateIsLookedForWhereHealthConnectComesFrom() {
        val targets = HealthConnectGate.updateIntents(context)
        assertEquals(playStoreApp, targets.any { it.data?.scheme == "market" })
        assertEquals(playStoreApp, HealthConnectGate.storeCanFix(Readiness.FEATURES_MISSING))
        if (!playStoreApp) assertTrue(targets.none { it.data != null })
    }

    @Test
    fun withoutHealthConnectAnAndroid13PhoneIsSentToTheStore() {
        assumeTrue(playStoreApp)
        assertEquals(Readiness.INSTALL_OR_UPDATE, HealthConnectGate.check(context))
    }

    @Test
    fun anOutdatedHealthConnectAppIsTooOld() {
        assumeTrue(playStoreApp)
        installHealthConnect(PROVIDER_MIN_VERSION - 1)
        assertEquals(Readiness.INSTALL_OR_UPDATE, HealthConnectGate.check(context))
    }

    /** Recent enough to bind, too old for background and history reads: blocked, not half synced. */
    @Test
    fun aHealthConnectAppWithoutBackgroundReadsIsBlocked() {
        assumeTrue(playStoreApp)
        installHealthConnect(PROVIDER_MIN_VERSION)
        assertEquals(Readiness.FEATURES_MISSING, HealthConnectGate.check(context))
    }

    @Test
    fun aCurrentHealthConnectAppIsReady() {
        assumeTrue(playStoreApp)
        installHealthConnect(Int.MAX_VALUE.toLong())
        assertEquals(Readiness.READY, HealthConnectGate.check(context))
    }

    private companion object {
        /** The oldest Health Connect app connect-client 1.1.0 binds to (its DEFAULT_PROVIDER_MIN_VERSION_CODE). */
        const val PROVIDER_MIN_VERSION = 68623L
    }

    private fun installHealthConnect(versionCode: Long) = installHealthConnect(context, versionCode)
}

/** The Health Connect app from the Play Store, as Android 9 to 13 have it. */
internal fun installHealthConnect(context: Context, versionCode: Long) {
    val shadow = shadowOf(context.packageManager)
    shadow.installPackage(
        PackageInfo().apply {
            packageName = HealthConnectGate.PROVIDER
            longVersionCode = versionCode
            applicationInfo = ApplicationInfo().apply {
                packageName = HealthConnectGate.PROVIDER
                enabled = true
            }
        },
    )
    val service = ComponentName(HealthConnectGate.PROVIDER, "${HealthConnectGate.PROVIDER}.HealthDataService")
    shadow.addServiceIfNotPresent(service)
    shadow.addIntentFilterForService(service, IntentFilter("androidx.health.ACTION_BIND_HEALTH_DATA_SERVICE"))
}
