package dev.healthlog.sync.ui

/** How far Android holds the app back in the background, worst last. */
enum class Hold { NONE, OPTIMISED, RARE, BLOCKED }

/** What a button on the background card does. */
enum class Fix { ALLOW, BATTERY_SETTINGS, APP_INFO, DEVICE_CARE, AUTOSTART, MAKER_TIPS }

/**
 * The background card: why Android may keep the app from running, and what
 * fixes it. [pausedHours] is set when the app found, on opening, that it had
 * not synced for a day or more.
 */
data class BackgroundCard(val hold: Hold, val pausedHours: Int?, val primary: Fix, val secondary: Fix?)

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

/** A settings screen of the phone maker: a package plus a class or an action. */
data class VendorTarget(val pkg: String, val cls: String? = null, val action: String? = null)

/**
 * The maker's own background settings. Samsung's "sleeping apps" sit in
 * Device care, Xiaomi's autostart in the Security app. The screens are
 * tried in order; when none opens, the app info is the fallback.
 */
object VendorSettings {
    private val samsung = listOf(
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
            vendor == Vendor.SAMSUNG && present -> Fix.DEVICE_CARE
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

    /** Whole hours since the last successful run, from [PAUSE_AFTER_HOURS] on; null before or without one. */
    fun pausedHours(lastSuccessAt: Long?, now: Long): Int? {
        if (lastSuccessAt == null) return null
        val hours = (now - lastSuccessAt) / 3_600_000L
        return if (hours >= PAUSE_AFTER_HOURS) hours.coerceAtMost(Int.MAX_VALUE.toLong()).toInt() else null
    }

    /**
     * The card, or null when nothing holds the app back and it has not paused.
     * [directDialog]: this build may ask with the system's exemption dialog.
     * [vendor]: the maker's button, see [VendorSettings.fix].
     */
    fun card(
        exempt: Boolean,
        bucket: Int?,
        restricted: Boolean,
        pausedHours: Int?,
        directDialog: Boolean,
        vendor: Fix,
    ): BackgroundCard? {
        val hold = hold(exempt, bucket, restricted)
        if (hold == Hold.NONE && pausedHours == null) return null
        val primary = when {
            // "Restricted" is undone on the app's battery page, not in the optimisation list.
            restricted -> Fix.APP_INFO
            !exempt -> if (directDialog) Fix.ALLOW else Fix.BATTERY_SETTINGS
            // Android lets the app run, so the maker's own limits are left.
            else -> vendor
        }
        return BackgroundCard(hold, pausedHours, primary, vendor.takeIf { it != primary })
    }
}
