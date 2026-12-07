package dev.healthlog.sync.screen

import dev.healthlog.sync.api.WireAggregate
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** Where the engine gets days of phone use from; Android's usage stats on a phone, a fake in tests. */
interface ScreenTimeSource {
    /** The user allowed usage access. Without it nothing is read and nothing is sent. */
    fun granted(): Boolean

    /** The user switched on app names. */
    suspend fun appLevel(): Boolean

    /** `SCREEN_TIME_DAY` items for [days], see [ScreenTimeDays.compute]. */
    suspend fun days(days: List<LocalDate>, zone: ZoneId, now: Instant, appLevel: Boolean): List<WireAggregate>
}
