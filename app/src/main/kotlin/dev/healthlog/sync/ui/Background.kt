package dev.healthlog.sync.ui

import android.content.ComponentName
import android.content.Intent

/** What holds the app back in the background, or will one day; worst last. */
enum class Hold {
    NONE,

    /** Android hibernates an app nobody opens for months: no runs, and its permissions go. */
    UNUSED,

    /** Samsung puts an app nobody opens to sleep, unless it is on the list of those that never sleep. */
    MAKER,
    OPTIMISED,
    RARE,
    BLOCKED,
}

/** What a button on the background card does. */
enum class Fix { ALLOW, BATTERY_SETTINGS, APP_INFO, NEVER_SLEEPING, AUTOSTART, MAKER_TIPS }

/**
 * The background card: why the app may not get to run, and what fixes it.
 * [pausedHours] is set when the app found, on opening, that it had not synced
 * for a day or more.
 */
data class BackgroundCard(val hold: Hold, val pausedHours: Int?, val primary: Fix, val secondary: Fix?) {
    /** Nothing has stopped yet, so the user may put it off. */
    val canWait: Boolean get() = pausedHours == null && hold <= Hold.MAKER
}

/** Phone makers with background limits of their own that no app can query. */
enum class Vendor { SAMSUNG, XIAOMI, OTHER;

    companion object {
        fun of(manufacturer: String?): Vendor = when (manufacturer?.trim()?.lowercase()) {
            "samsung" -> SAMSUNG
            "xiaomi", "redmi", "poco" -> XIAOMI
            else -> OTHER
        }
    }
}

/**
 * A settings screen of the phone maker: a package plus a class or an action.
 * [list] picks the list a screen opens on; only that is the very place where
 * the switch is.
 */
data class VendorTarget(val pkg: String, val cls: String? = null, val action: String? = null, val list: Int? = null) {
    fun intent(): Intent = (action?.let { Intent(it) } ?: Intent()).apply {
        if (cls != null) component = ComponentName(pkg, cls) else setPackage(pkg)
        if (list != null) putExtra("activity_type", list)
    }
}

/**
 * The maker's own background settings. Samsung documents the jump to its
 * "Never sleeping apps" (developer.samsung.com/mobile/app-management.html);
 * the battery page behind it is for versions that do not know the action.
 * Xiaomi's autostart sits in the Security app. The screens are tried in
 * order; when none opens, the app info is the fallback.
 */
object VendorSettings {
    private const val SAMSUNG_NEVER_SLEEPING = 2

    private val samsung = listOf(
        VendorTarget(
            "com.samsung.android.lool",
            action = "com.samsung.android.sm.ACTION_OPEN_CHECKABLE_LISTACTIVITY",
            list = SAMSUNG_NEVER_SLEEPING,
        ),
        VendorTarget("com.samsung.android.lool", cls = "com.samsung.android.sm.battery.ui.BatteryActivity"),
        VendorTarget("com.samsung.android.lool", cls = "com.samsung.android.sm.ui.battery.BatteryActivity"),
        VendorTarget("com.samsung.android.sm", cls = "com.samsung.android.sm.ui.battery.BatteryActivity"),
    )
    private val xiaomi = listOf(
        VendorTarget("com.miui.securitycenter", cls = "com.miui.permcenter.autostart.AutoStartManagementActivity"),
        VendorTarget("com.miui.securitycenter", action = "miui.intent.action.OP_AUTO_START"),
    )

    fun targets(vendor: Vendor): List<VendorTarget> = when (vendor) {
        Vendor.SAMSUNG -> samsung
        Vendor.XIAOMI -> xiaomi
        Vendor.OTHER -> emptyList()
    }

    /** Every package a jump can go to; the manifest lists them under <queries>. */
    val packages: List<String> = (samsung + xiaomi).map { it.pkg }.distinct()

    /**
     * The maker's button: a jump only when the maker's settings app is on the
     * phone, otherwise the maker's page on dontkillmyapp.com.
     */
    fun fix(vendor: Vendor, installed: (String) -> Boolean): Fix {
        val present = targets(vendor).any { installed(it.pkg) }
        return when {
            vendor == Vendor.SAMSUNG && present -> Fix.NEVER_SLEEPING
            vendor == Vendor.XIAOMI && present -> Fix.AUTOSTART
            else -> Fix.MAKER_TIPS
        }
    }
}

object Background {
    /** UsageStatsManager.STANDBY_BUCKET_RARE: the app runs about once a day. */
    const val BUCKET_RARE = 40

    /** UsageStatsManager.STANDBY_BUCKET_RESTRICTED (Android 11): about once a day, and only briefly. */
    const val BUCKET_RESTRICTED = 45

    /** The sync runs hourly; a day without a successful run is a pause. */
    const val PAUSE_AFTER_HOURS = 24

    /**
     * [exempt]: battery optimisation is off for the app, which also takes it
     * out of the standby buckets. [bucket]: the bucket a background run saw
     * last. [restricted]: the user set the app's battery use to "Restricted".
     */
    fun hold(exempt: Boolean, bucket: Int?, restricted: Boolean): Hold = when {
        restricted -> Hold.BLOCKED
        exempt -> Hold.NONE
        bucket != null && bucket >= BUCKET_RESTRICTED -> Hold.BLOCKED
        bucket != null && bucket >= BUCKET_RARE -> Hold.RARE
        else -> Hold.OPTIMISED
    }

    /**
     * Whole hours since the last successful run, from [PAUSE_AFTER_HOURS] on;
     * null before or without one. Also null when an hourly run started since
     * ([lastRunAt]) and only came to nothing: the phone does let the app run,
     * and what stopped it was said by that run.
     */
    fun pausedHours(lastSuccessAt: Long?, lastRunAt: Long?, now: Long): Int? {
        fun hoursSince(at: Long) = (now - at) / 3_600_000L
        if (lastSuccessAt == null || (lastRunAt != null && hoursSince(lastRunAt) < PAUSE_AFTER_HOURS)) return null
        val hours = hoursSince(lastSuccessAt)
        return if (hours >= PAUSE_AFTER_HOURS) hours.coerceAtMost(Int.MAX_VALUE.toLong()).toInt() else null
    }

    /**
     * The card for the worst thing in the way, or null when there is none and
     * the app has not paused; the next one shows once that is settled.
     * [directDialog]: this build may ask with the system's exemption dialog.
     * [vendor]: the maker's button, see [VendorSettings.fix].
     * [hibernates]: Android may hibernate the app when nobody opens it.
     * [putOff]: names of the holds the user has dealt with or put off. No app
     * can ask whether it is on Samsung's list, so a tap that led there counts
     * as done, but only until the app does pause: then every hold is back.
     * [accessLost]: the Health Connect permissions are gone, which explains the
     * pause. Hibernation is the one hold that takes them along, so on a phone
     * where it can strike the card says that and nothing else.
     */
    fun card(
        exempt: Boolean,
        bucket: Int?,
        restricted: Boolean,
        pausedHours: Int?,
        directDialog: Boolean,
        vendor: Fix,
        hibernates: Boolean = false,
        putOff: Set<String> = emptySet(),
        accessLost: Boolean = false,
    ): BackgroundCard? {
        if (accessLost && pausedHours != null) {
            if (hibernates) return BackgroundCard(Hold.UNUSED, pausedHours, Fix.APP_INFO, secondary = null)
            return card(exempt, bucket, restricted, pausedHours = null, directDialog, vendor, hibernates = false, putOff)
        }
        val ahead = listOfNotNull(
            Hold.MAKER.takeIf { vendor == Fix.NEVER_SLEEPING },
            Hold.UNUSED.takeIf { hibernates },
        ).filter { pausedHours != null || it.name !in putOff }
        val hold = hold(exempt, bucket, restricted).takeIf { it != Hold.NONE } ?: ahead.firstOrNull() ?: Hold.NONE
        if (hold == Hold.NONE && pausedHours == null) return null
        val primary = when {
            // "Restricted" is undone on the app's battery page, not in the optimisation list.
            restricted || hold == Hold.UNUSED -> Fix.APP_INFO
            !exempt -> if (directDialog) Fix.ALLOW else Fix.BATTERY_SETTINGS
            // Android lets the app run, so the maker's own limits are left.
            else -> vendor
        }
        // On a Samsung phone Android's own pause may be the reason all the same.
        val card = BackgroundCard(hold, pausedHours, primary, vendor.takeIf { it != primary } ?: Fix.APP_INFO.takeIf { hibernates })
        return if (card.canWait) card.copy(secondary = null) else card
    }
}
