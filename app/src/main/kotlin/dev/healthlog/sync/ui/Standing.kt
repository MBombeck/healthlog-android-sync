package dev.healthlog.sync.ui

import dev.healthlog.sync.Status
import dev.healthlog.sync.SyncError
import dev.healthlog.sync.sync.Net
import dev.healthlog.sync.sync.SyncWorker
import dev.healthlog.sync.sync.Work

/**
 * How the sync stands right now, for the status card. The stored error is
 * only what the last failed run met; what WorkManager holds, the network and
 * the permissions say whether it still counts.
 */
sealed interface Standing {
    /** [code] is one of [SyncError]. */
    data class Problem(val code: String) : Standing

    /** Paired, and the user has not agreed to what goes where yet, or allowed nothing in Health Connect. */
    data object ChooseData : Standing
    data object Running : Standing
    data object Starting : Standing

    /**
     * The user paused the first import. Said from the tap on, also while the
     * run at work is still ending or the hourly one takes its short step.
     */
    data object Paused : Standing
    data object WaitsForNetwork : Standing
    data object WaitsForWifi : Standing

    /** The network was gone and is back; the run that failed for it is tried again at [at]. */
    data class Retries(val at: Long?) : Standing

    /** Nothing to do until the next hourly run. */
    data object Idle : Standing

    /** Nothing is in the way of the sync. */
    val calm: Boolean get() = this == Idle || this == Running || this == Starting || this == Paused

    /** The permissions were there and are gone. */
    val accessLost: Boolean get() = this == Problem(SyncError.NO_PERMISSION)

    /** The user has to open Health Connect's permissions; the card has the button for it. */
    val asksForAccess: Boolean get() = this == ChooseData || (this is Problem && wayOut(code) == Way.PERMISSIONS)

    companion object {
        fun of(s: Status, perms: PermissionSummary, work: Work, net: Net): Standing {
            val code = s.lastError
            val anyType = perms.grantedTypes > 0
            // Screen time alone will do for a user who never chose more.
            val screenTime = perms.usageAccess && s.screenTimeWanted
            val nothingAllowed = perms.checked && !anyType && (!screenTime || SyncWorker.accessLost(anyType, s.healthRead))
            // Permissions the last connection left count for nothing before the user has agreed to this one.
            val unasked = !s.agreed && (anyType || !screenTime)
            val needsUser = code in SyncError.needsUser
            return when {
                // Never allowed anything since pairing is a step to take; taken back later is a
                // problem. What the first run met on its way to the server comes after that step.
                (unasked || SyncWorker.awaitsGrant(!nothingAllowed, s.lastSuccessAt)) && (!needsUser || wayOut(code!!) == Way.PERMISSIONS) -> ChooseData
                needsUser -> Problem(code!!)
                nothingAllowed -> Problem(SyncError.NO_PERMISSION)
                s.importPaused && s.backfillPending && code == null -> Paused
                work.running -> Running
                work.queued && !net.online -> WaitsForNetwork
                work.queued && s.wifiOnly && net.metered -> WaitsForWifi
                work.startsNow -> Starting
                code == SyncError.OFFLINE -> if (net.online) Retries(work.retryAt) else WaitsForNetwork
                code != null -> Problem(code)
                else -> Idle
            }
        }
    }
}
