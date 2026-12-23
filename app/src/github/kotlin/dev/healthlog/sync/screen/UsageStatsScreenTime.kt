package dev.healthlog.sync.screen

import android.Manifest
import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.provider.Settings
import androidx.core.net.toUri
import dev.healthlog.sync.api.WireAggregate
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** [ScreenTimeSource] on top of [UsageStatsManager.queryEvents]. */
class UsageStatsScreenTime(
    private val context: Context,
    private val appLevel: suspend () -> Boolean,
) : ScreenTimeSource {

    override fun granted(): Boolean = UsageAccess.granted(context)

    override suspend fun appLevel(): Boolean = appLevel.invoke()

    override suspend fun days(days: List<LocalDate>, zone: ZoneId, now: Instant, appLevel: Boolean): List<WireAggregate> {
        if (days.isEmpty()) return emptyList()
        // A day earlier, so an app already in front at the first midnight is seen coming to the front.
        val from = days.first().minusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val events = try {
            read(from, now.toEpochMilli())
        } catch (e: SecurityException) {
            // Usage access was withdrawn during the run; the rest of the sync goes on.
            return emptyList()
        }
        val pm = context.packageManager
        val known = mutableMapOf<String, AppInfo>()
        return ScreenTimeDays.compute(
            events, days, zone, now,
            excluded = excluded(pm),
            appInfo = { pkg -> known.getOrPut(pkg) { info(pm, pkg) } },
            appLevel = appLevel,
        )
    }

    private fun read(from: Long, to: Long): List<UsageEvent> {
        val usm = context.getSystemService(UsageStatsManager::class.java) ?: return emptyList()
        // Null while the phone is locked after a restart.
        val result: UsageEvents = usm.queryEvents(from, to) ?: return emptyList()
        val resumed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            UsageEvents.Event.ACTIVITY_RESUMED
        } else {
            @Suppress("DEPRECATION")
            UsageEvents.Event.MOVE_TO_FOREGROUND
        }
        val paused = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            UsageEvents.Event.ACTIVITY_PAUSED
        } else {
            @Suppress("DEPRECATION")
            UsageEvents.Event.MOVE_TO_BACKGROUND
        }
        val out = mutableListOf<UsageEvent>()
        val e = UsageEvents.Event()
        while (result.hasNextEvent()) {
            result.getNextEvent(e)
            val kind = when (e.eventType) {
                resumed -> UsageEvent.Kind.RESUMED
                paused -> UsageEvent.Kind.PAUSED
                UsageEvents.Event.SCREEN_NON_INTERACTIVE, DEVICE_SHUTDOWN -> UsageEvent.Kind.SCREEN_OFF
                UsageEvents.Event.KEYGUARD_HIDDEN -> UsageEvent.Kind.UNLOCK
                else -> null
            } ?: continue
            out += UsageEvent(e.timeStamp, kind, e.packageName.orEmpty(), e.className.orEmpty())
        }
        return out
    }

    /** Every home screen on the phone, the system UI and this app. */
    private fun excluded(pm: PackageManager): Set<String> {
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val launchers = pm.queryIntentActivities(home, 0).map { it.activityInfo.packageName }
        return launchers.toSet() + ScreenTimeDays.SYSTEM_UI + context.packageName
    }

    private fun info(pm: PackageManager, pkg: String): AppInfo = try {
        val ai = pm.getApplicationInfo(pkg, 0)
        AppInfo(pm.getApplicationLabel(ai).toString(), ScreenTimeDays.category(ai.category))
    } catch (e: PackageManager.NameNotFoundException) {
        // Uninstalled since, or not visible to this app.
        AppInfo(null, "other")
    }

    private companion object {
        /** `UsageEvents.Event.DEVICE_SHUTDOWN`, Android 10; the same number before is never sent. */
        const val DEVICE_SHUTDOWN = 26
    }
}

/**
 * The special access "Usage access" the user grants in the system settings;
 * there is no dialog for it. The Play build has its own object of this name
 * that offers nothing.
 */
object UsageAccess {
    /** Whether this build has screen time at all. */
    const val OFFERED = true

    fun source(context: Context, appLevel: suspend () -> Boolean): ScreenTimeSource? = UsageStatsScreenTime(context, appLevel)

    fun granted(context: Context): Boolean {
        val ops = context.getSystemService(AppOpsManager::class.java) ?: return false
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Deprecated in Android 16 without a replacement that reaches back to 10.
            @Suppress("DEPRECATION")
            ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        } else {
            @Suppress("DEPRECATION")
            ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        }
        // MODE_DEFAULT leaves it to the permission, as some makers' settings do.
        return if (mode == AppOpsManager.MODE_DEFAULT) {
            context.checkCallingOrSelfPermission(Manifest.permission.PACKAGE_USAGE_STATS) == PackageManager.PERMISSION_GRANTED
        } else {
            mode == AppOpsManager.MODE_ALLOWED
        }
    }

    /** Straight to this app's switch where the phone supports it, else the list. */
    fun settingsIntents(context: Context): List<Intent> = listOf(
        Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS, "package:${context.packageName}".toUri()),
        Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS),
    )
}
