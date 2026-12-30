package dev.healthlog.sync.health

import dev.healthlog.sync.api.WireAggregate
import dev.healthlog.sync.api.WireRecord
import dev.healthlog.sync.api.WireRoutePoint
import java.time.Instant
import java.time.LocalDate

/**
 * A record already in wire form, with its sample count for the batch limit.
 * [routeWithheld] says the exercise session has a GPS track that Health
 * Connect did not hand over with this read.
 */
data class SourceRecord(val wire: WireRecord, val samples: Int = 0, val routeWithheld: Boolean = false) {
    /** This session with [route] in place of what it had; null holds its track back. */
    fun withRoute(route: List<WireRoutePoint>?) = SourceRecord(
        wire.copy(route = route),
        samples - (wire.route?.size ?: 0) + (route?.size ?: 0),
        routeWithheld = route == null,
    )
}

data class ChangesPage(
    val upserts: List<SourceRecord>,
    val deletions: List<String>,
    val nextToken: String,
    val hasMore: Boolean,
    /** The token was older than 30 days; nothing else in this page is valid. */
    val expired: Boolean = false,
)

data class RecordsPage(val records: List<SourceRecord>, val nextPageToken: String?)

/**
 * The part of Health Connect the sync engine uses. The real implementation is
 * [HealthConnectSource]; tests use a fake, so the engine never needs a device.
 */
interface HealthSource {
    suspend fun changesToken(kind: RecordKind): String

    suspend fun changes(kind: RecordKind, token: String): ChangesPage

    /** Records whose time lies in [start, end), newest first, one page. */
    suspend fun read(kind: RecordKind, start: Instant, end: Instant, pageToken: String?): RecordsPage

    /** Time of the oldest record of this type the app can see, or null if none. */
    suspend fun earliest(kind: RecordKind): Instant?

    /** Day totals for a [summed][RecordKind.summed] type, for local days [from, to]. */
    suspend fun dailyTotals(kind: RecordKind, from: LocalDate, to: LocalDate): List<WireAggregate>

    /**
     * Whether [day] has no record of [kind] at all, asked for the records and
     * not the total: the total is also missing when the app that wrote them is
     * not on the user's priority list. False when that cannot be told.
     */
    suspend fun isEmpty(kind: RecordKind, day: LocalDate): Boolean = false

    /** Hourly heart-rate mean, min and max for [start, end). */
    suspend fun hourlyHeartRate(start: Instant, end: Instant): List<WireAggregate>

    /**
     * An exercise session with its sums and heart-rate curve over its time
     * added. Only asked for a server that takes them; a sum Health Connect
     * cannot give (no data, or that type not allowed) is left out.
     */
    suspend fun workoutDetail(session: SourceRecord): SourceRecord = session
}
