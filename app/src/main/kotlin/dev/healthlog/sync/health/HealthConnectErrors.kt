package dev.healthlog.sync.health

import android.os.RemoteException
import java.io.IOException

/** How a run reacts to an exception from Health Connect. */
enum class HealthConnectFailure {
    /** The app used up its call quota. Background quotas are tighter than foreground ones. */
    RATE_LIMITED,

    /** A busy or restarting service, a sync in progress, a binder hiccup. */
    TRANSIENT,
}

object HealthConnectErrors {
    /**
     * The client turns the platform's ERROR_RATE_LIMIT_EXCEEDED into an
     * IllegalStateException; older versions surface a RemoteException. Google
     * publishes no quota numbers, so the message is the only signal.
     * [SecurityException] (a revoked permission) is not classified here.
     */
    fun classify(e: Throwable): HealthConnectFailure? = when (e) {
        is SecurityException -> null
        is IllegalStateException, is RemoteException, is IOException ->
            if (isRateLimit(e.message)) HealthConnectFailure.RATE_LIMITED else HealthConnectFailure.TRANSIENT
        else -> null
    }

    fun isRateLimit(message: String?): Boolean {
        val m = message?.lowercase() ?: return false
        return "quota" in m || "rate limit" in m || "rate-limit" in m
    }
}
