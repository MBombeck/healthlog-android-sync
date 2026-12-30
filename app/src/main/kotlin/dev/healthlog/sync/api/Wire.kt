package dev.healthlog.sync.api

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/*
 * Wire shapes for /api/health-connect/{pair,state,batch} and /api/version,
 * as the HealthLog server defines them from 1.50.0 on (its OpenAPI document
 * under these paths, and docs/integrations/health-connect.md).
 *
 * Every answer comes in the server's envelope `{ data, error, meta }`.
 * Requests are strict on the server (no unknown keys), so the request types
 * carry exactly the documented fields and leave out what is null. Answers are
 * read leniently, so a server that adds fields never breaks an installed app.
 */

val WireJson: Json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
    coerceInputValues = true
}

/** The server's answer envelope. */
@Serializable
data class Envelope<T>(val data: T? = null)

// ---------------------------------------------------------------- version

/** GET /api/version. The app checks `features` for [SYNC_FEATURE] before pairing. */
@Serializable
data class VersionInfo(
    val version: String? = null,
    val features: List<String> = emptyList(),
) {
    companion object {
        const val SYNC_FEATURE = "health-connect.sync"
    }
}

// ---------------------------------------------------------------- pair

/** POST /api/health-connect/pair. The one-time code is the credential. */
@Serializable
data class PairRequest(
    /** `hcp_` and 32 hex digits. */
    val code: String,
    /** Random per install, `[A-Za-z0-9_-]{16,128}`. */
    val installId: String,
    val deviceModel: String,
    val appVersion: String,
)

/**
 * The token has the single scope `health-connect:write` and lasts 365 days.
 * The server moves its expiry out by a year on any accepted batch once fewer
 * than 30 days are left; the token itself stays the same, so the app never
 * has to store a new one.
 */
@Serializable
data class PairResponse(
    val token: String,
    val tokenExpiresAt: String? = null,
    val deviceId: String? = null,
    val server: ServerInfo? = null,
)

@Serializable
data class ServerInfo(val version: String? = null)

// ---------------------------------------------------------------- state

/** GET /api/health-connect/state. The change tokens stay on the phone; this is no cursor. */
@Serializable
data class StateResponse(
    /** Record types the server takes, e.g. "WeightRecord". Anything else is answered `type_not_wanted`. */
    val wantedTypes: List<String> = emptyList(),
    /** Day-total and hourly metrics the server takes, e.g. "STEPS_COUNT_TOTAL". */
    val wantedAggregates: List<String> = emptyList(),
    /** Apps that reach HealthLog through a direct integration; their records need not be sent. */
    val skipPackages: List<String> = emptyList(),
    /** Heart rate before this instant goes out as hourly aggregates, from it on as samples. */
    val rawHeartRateFrom: String? = null,
    /**
     * Oxygen saturation before this instant goes out as hourly
     * [WireAggregate.OXYGEN_SATURATION] (when listed in [wantedAggregates]),
     * from it on as records. Absent before HealthLog 1.51.
     */
    val rawDenseFrom: String? = null,
    val rawHeartRateDays: Int = 90,
    /** How far back to read; null is the whole history. */
    val historyFrom: String? = null,
    val tokenExpiresAt: String? = null,
    val limits: Limits = Limits(),
    /**
     * What this server understands beyond the first contract. Requests are
     * strict, so a field an older server doesn't know is only sent when its
     * capability is listed here.
     */
    val capabilities: List<String> = emptyList(),
    /**
     * Whether the account keeps the GPS tracks of its workouts. A server that
     * does not say (null) drops them without a word while route storage is
     * off, which is how it starts out.
     */
    val storesRoutes: Boolean? = null,
    /**
     * What the server asks the phone to read again, by record type or day
     * total, because it turned the readings away or lost them. Empty before
     * HealthLog 1.51.
     */
    val rereads: Map<String, WireReread> = emptyMap(),
) {
    /** Which requests to send something again are standing, without where each reads from: that moves with the clock. */
    val rereadKeys: String get() = rereads.toSortedMap().entries.joinToString("") { "${it.key}=${it.value.key};" }

    /** Records may carry `device`. */
    val takesOrigin: Boolean get() = RECORD_ORIGIN in capabilities

    /** Records may carry `recordingMethod`, and sessions `title` and `notes`. */
    val takesDetail: Boolean get() = RECORD_DETAIL in capabilities

    /** Batches may go gzip-compressed. */
    val takesGzip: Boolean get() = GZIP in capabilities

    /** Oxygen saturation older than [rawDenseFrom] goes out as hourly means; null when the server does not take them. */
    val hourlyOxygenBefore: String? get() = rawDenseFrom?.takeIf { WireAggregate.OXYGEN_SATURATION in wantedAggregates }

    /** An exercise session may carry `totals`, `samples` and `route`. */
    val takesWorkoutDetail: Boolean get() = WORKOUT_DETAIL in capabilities

    /** GPS tracks sent are kept, so they are worth fetching, and worth asking the user for. */
    val takesRoutes: Boolean get() = takesWorkoutDetail && storesRoutes == true

    /** A day total may carry `replaces`; the server then makes it smaller only for the phone that sent it. */
    val takesDayTotalReplaces: Boolean get() = DAY_TOTAL_REPLACES in capabilities

    /** The same for a meal. */
    val takesMealReplaces: Boolean get() = MEAL_REPLACES in capabilities

    companion object {
        const val RECORD_ORIGIN = "record-origin"
        const val RECORD_DETAIL = "record-detail"
        const val GZIP = "gzip"
        const val WORKOUT_DETAIL = "workout-detail"
        const val DAY_TOTAL_REPLACES = "day-total-replaces"
        const val MEAL_REPLACES = "meal-replaces"
    }
}

/** [key] changes with every request; [from] is the instant to read from, null for the whole history. */
@Serializable
data class WireReread(val key: String = "", val from: String? = null)

/** Defaults are the server's own limits. */
@Serializable
data class Limits(
    val maxItems: Int = 500,
    val maxSamples: Int = 5_000,
    val maxBytes: Int = 4_194_304,
    val batchesPerMinute: Int = 60,
    val backfillWindowDays: Int = 7,
    val maxInFlight: Int = 1,
)

// ---------------------------------------------------------------- batch

object Phase {
    /** Change-token reads. Only these move the server's stall stamps. */
    const val LIVE = "live"

    /** The first import. */
    const val BACKFILL = "backfill"
}

/** POST /api/health-connect/batch with a required `Idempotency-Key`. At most 500 items, 5,000 samples, 4 MiB. */
@Serializable
data class BatchRequest(
    val phase: String,
    val records: List<WireRecord> = emptyList(),
    val aggregates: List<WireAggregate> = emptyList(),
    val deletes: List<String> = emptyList(),
)

/**
 * One record. Spot readings set `time`, `zoneOffsetSeconds` and `fields`
 * (the export's column names and units); heart rate sets `samples`, sleep
 * `stages`, exercise `exerciseType`, all three with `start`/`end` and their
 * offsets. A menstruation flow record sets `time`, `zoneOffsetSeconds` and
 * `flow`, a menstruation period `start`/`end` and their offsets. A meal sets
 * `start`/`end`, `name`, `mealType` and its nutrients in `fields`; a
 * mindfulness session only `start`/`end`. The cycle details are instants:
 * intermenstrual bleeding with nothing else, basal body temperature with
 * `temperature`, an ovulation test with `result`, cervical mucus with
 * `appearance`, sexual activity with `protectionUsed`. A skin-temperature
 * session is a span with `deltas`; a height an instant with `height`. Fields a
 * type doesn't have stay null and are left out.
 *
 * Those types go out only to a server that lists them in `wantedTypes`
 * (1.51 on); an older server never sees them.
 *
 * A heart-rate series with more samples than a batch takes goes out as several
 * records with the same `id`; the server keys its rows by id and sample time.
 */
@Serializable
data class WireRecord(
    /** Health Connect `metadata.id`, a UUID. */
    val id: String,
    val type: String,
    @SerialName("package") val dataOrigin: String? = null,
    val deviceType: Int? = null,
    /** Maker and model of the device that measured. Only for a server with [StateResponse.RECORD_ORIGIN]. */
    val device: WireDevice? = null,
    val lastModified: String? = null,
    /**
     * `metadata.recordingMethod`: 1 active, 2 automatic, 3 manual, 0 unknown.
     * Only for a server with [StateResponse.RECORD_DETAIL].
     */
    val recordingMethod: Int? = null,
    val time: String? = null,
    val zoneOffsetSeconds: Int? = null,
    @SerialName("start") val startTime: String? = null,
    @SerialName("end") val endTime: String? = null,
    val startZoneOffsetSeconds: Int? = null,
    val endZoneOffsetSeconds: Int? = null,
    val fields: JsonObject? = null,
    val samples: List<WireSample>? = null,
    val stages: List<WireStage>? = null,
    val exerciseType: Int? = null,
    /** `MenstruationFlowRecord.flow`: 0 unknown, 1 light, 2 medium, 3 heavy. */
    val flow: Int? = null,
    /** `NutritionRecord.name`, what was eaten. */
    val name: String? = null,
    /** `NutritionRecord.mealType` as Health Connect codes it. */
    val mealType: Int? = null,
    /** `BasalBodyTemperatureRecord.temperature` in °C. */
    val temperature: Double? = null,
    /** `OvulationTestRecord.result`: 1 positive, 2 high, 3 negative, 0 inconclusive. */
    val result: Int? = null,
    /** `CervicalMucusRecord.appearance` as Health Connect codes it. */
    val appearance: Int? = null,
    /** `SexualActivityRecord.protectionUsed`: 1 protected, 2 unprotected, 0 unknown. */
    val protectionUsed: Int? = null,
    /** `HeightRecord.height` in metres. */
    val height: Double? = null,
    /** A skin-temperature session's deviations from the wearable's baseline. */
    val deltas: List<WireDelta>? = null,
    /** A sleep, exercise or mindfulness session's title. Only with [StateResponse.RECORD_DETAIL]. */
    val title: String? = null,
    /** A sleep, exercise or mindfulness session's note. Only with [StateResponse.RECORD_DETAIL]. */
    val notes: String? = null,
    /** An exercise session's sums over its time. Only with [StateResponse.WORKOUT_DETAIL]. */
    val totals: WireWorkoutTotals? = null,
    /** An exercise session's GPS track. Only with [StateResponse.WORKOUT_DETAIL]. */
    val route: List<WireRoutePoint>? = null,
    /** A meal: the mark the server gave this phone for it last, JSON null without one. Only with [StateResponse.MEAL_REPLACES]. */
    val replaces: JsonElement? = null,
)

/**
 * An exercise session's sums, as Health Connect aggregates them over the
 * session's time (deduplicated by its app priority): active energy in kcal,
 * distance and elevation gained in metres, steps, heart rate min, mean and
 * max, and the paused seconds the session's pause segments add up to.
 */
@Serializable
data class WireWorkoutTotals(
    val energyKcal: Double? = null,
    val distanceM: Double? = null,
    val steps: Long? = null,
    val elevationM: Double? = null,
    val heartRateMin: Double? = null,
    val heartRateAvg: Double? = null,
    val heartRateMax: Double? = null,
    val pauseSec: Long? = null,
)

@Serializable
data class WireRoutePoint(val time: String, val lat: Double, val lon: Double, val alt: Double? = null)

@Serializable
data class WireDelta(val time: String, val delta: Double)

@Serializable
data class WireDevice(val manufacturer: String? = null, val model: String? = null)

@Serializable
data class WireSample(val time: String, val bpm: Double)

@Serializable
data class WireStage(val start: String, val end: String, val stage: Int)

/**
 * A day total (`STEPS_COUNT_TOTAL`, `ACTIVE_CALORIES_TOTAL`, `DISTANCE_TOTAL`,
 * `FLOORS_CLIMBED_TOTAL`, `HYDRATION_VOLUME_TOTAL`, `BASAL_CALORIES_TOTAL`,
 * `WHEELCHAIR_PUSHES_COUNT_TOTAL`: `day`, `value`, `computedAt`) or an hourly heart rate (`HEART_RATE_BPM`:
 * `hour`, `zoneOffsetSeconds`, `avg`, `min`, `max`), or a day of phone use
 * (`SCREEN_TIME_DAY`: `day`, `partial`, `computedAt`, `totalMinutes`,
 * `eveningMinutes`, `unlocks`, `categories`, `appLevel`, and `apps` only when
 * `appLevel` is true).
 */
@Serializable
data class WireAggregate(
    val metric: String,
    /** The local calendar day, `YYYY-MM-DD`. */
    val day: String? = null,
    val value: Double? = null,
    /** A total computed earlier than the stored one is answered `stale`. */
    val computedAt: String? = null,
    /** The local hour, `YYYY-MM-DDTHH`. */
    val hour: String? = null,
    val zoneOffsetSeconds: Int? = null,
    val avg: Double? = null,
    val min: Double? = null,
    val max: Double? = null,
    /** Today, still counting; the server overwrites it with every send. */
    val partial: Boolean? = null,
    val totalMinutes: Int? = null,
    /** From 21:00 local time to midnight. */
    val eveningMinutes: Int? = null,
    val unlocks: Int? = null,
    /** Minutes per app category, keys from a closed set; a category without minutes is left out. */
    val categories: Map<String, Int>? = null,
    /** False tells the server to hold no per-app data for the day, and `apps` is left out. */
    val appLevel: Boolean? = null,
    val apps: List<WireApp>? = null,
    /**
     * A day total: what this phone sent for the day last, a list when it does
     * not know which of several arrived, JSON null when it never sent one.
     * Only with [StateResponse.DAY_TOTAL_REPLACES].
     */
    val replaces: JsonElement? = null,
) {
    companion object {
        const val STEPS = "STEPS_COUNT_TOTAL"
        const val ACTIVE_CALORIES = "ACTIVE_CALORIES_TOTAL"
        const val DISTANCE = "DISTANCE_TOTAL"
        const val FLOORS = "FLOORS_CLIMBED_TOTAL"

        /** Resting energy in small calories, integrated by Health Connect from the basal metabolic rate. */
        const val BASAL_CALORIES = "BASAL_CALORIES_TOTAL"

        /** Wheelchair pushes, a count. */
        const val WHEELCHAIR_PUSHES = "WHEELCHAIR_PUSHES_COUNT_TOTAL"

        /** Litres. A total of 0 removes the day's Health Connect water figure on the server. */
        const val HYDRATION = "HYDRATION_VOLUME_TOTAL"
        const val HEART_RATE = "HEART_RATE_BPM"
        const val OXYGEN_SATURATION = "OXYGEN_SATURATION_PCT"

        /** One local day of phone use, see [dev.healthlog.sync.screen.ScreenTimeDays]. */
        const val SCREEN_TIME = "SCREEN_TIME_DAY"

        fun dayTotal(metric: String, day: java.time.LocalDate, value: Double, computedAt: String?) =
            WireAggregate(metric = metric, day = day.toString(), value = value, computedAt = computedAt)

        fun hourlyHeartRate(local: java.time.LocalDateTime, zoneOffsetSeconds: Int, avg: Double, min: Double, max: Double) =
            hourly(HEART_RATE, local, zoneOffsetSeconds, avg, min, max)

        fun hourlyOxygen(local: java.time.LocalDateTime, zoneOffsetSeconds: Int, avg: Double, min: Double, max: Double) =
            hourly(OXYGEN_SATURATION, local, zoneOffsetSeconds, avg, min, max)

        private fun hourly(metric: String, local: java.time.LocalDateTime, zoneOffsetSeconds: Int, avg: Double, min: Double, max: Double) =
            WireAggregate(
                metric = metric,
                hour = String.format(java.util.Locale.ROOT, "%sT%02d", local.toLocalDate(), local.hour),
                zoneOffsetSeconds = zoneOffsetSeconds,
                avg = avg,
                min = min,
                max = max,
            )
    }
}

/** One app's share of a [WireAggregate.SCREEN_TIME] day, sent only with app names switched on. */
@Serializable
data class WireApp(
    @SerialName("package") val packageName: String,
    /** Left out when the phone cannot name the app (uninstalled since, or not visible to this app). */
    val label: String? = null,
    val category: String,
    val minutes: Int,
)

/**
 * One result per item, index-aligned per kind. Neither `rejected` nor a skip
 * holds a change token back; only a non-2xx answer does.
 */
@Serializable
data class BatchResponse(
    val accepted: Int = 0,
    val results: List<ItemResult> = emptyList(),
) {
    /**
     * True when every item of [request] has a result and every result is
     * final. A 2xx that carries a status the app does not know (a newer
     * contract), or says nothing about an item (something in front of HealthLog
     * answered), does not move the change token; the iOS app learned that a
     * bare 200 is not proof.
     */
    fun settled(request: BatchRequest): Boolean {
        fun answered(kind: String) = results.filter { it.kind == kind }.map { it.index }.toSet()
        return results.all { it.status in FINAL } &&
            answered("record").containsAll(request.records.indices.toList()) &&
            answered("aggregate").containsAll(request.aggregates.indices.toList()) &&
            answered("delete").containsAll(request.deletes.indices.toList())
    }

    /**
     * The server had trouble storing an item, and may manage it at the next
     * try. HealthLog up to 1.50 says so in a 200, item by item; 1.51 answers
     * 500 for the whole batch.
     */
    val unwritten: Boolean get() = results.any { it.reason in UNWRITTEN }

    companion object {
        val FINAL = setOf("inserted", "updated", "unchanged", "skipped", "rejected", "deleted", "not_found")
        private val UNWRITTEN = setOf("write_failed", "upsert_failed")
    }
}

@Serializable
data class ItemResult(
    val kind: String = "",
    val index: Int = 0,
    val status: String = "",
    val reason: String? = null,
    /** On a stored meal that carried `replaces`: names what the server holds now. Opaque. */
    val state: String? = null,
    /**
     * On an item the server keeps as several rows (a blood pressure, a night,
     * a heart-rate series, a day of phone use): those it refused for good,
     * also beside `inserted`. Absent before HealthLog 1.51.
     */
    val refusedRows: RefusedRows? = null,
    /** The parts of an exercise session (samples, route, totals) the server could not read and stored it without. Since HealthLog 1.51. */
    val omitted: List<String> = emptyList(),
)

/** How many rows, and why the first. Sending the item again does not store them. */
@Serializable
data class RefusedRows(val count: Int = 0, val reason: String = "")

// ---------------------------------------------------------------- errors

/** The error envelope `{ data: null, error: "<message>", meta: { errorCode, requestId } }`. */
data class ServerError(val message: String?, val code: String?)

fun serverError(body: String?): ServerError? {
    if (body.isNullOrBlank()) return null
    return runCatching {
        val root = WireJson.parseToJsonElement(body) as? JsonObject ?: return null
        val message = root["error"].text()
        val code = (root["meta"] as? JsonObject)?.get("errorCode").text()
        if (message == null && code == null) null else ServerError(message, code)
    }.getOrNull()
}

/** Whether [body] is HealthLog's envelope, and not a page or an error of something in front of it. */
fun isEnvelope(body: String): Boolean =
    runCatching { (WireJson.parseToJsonElement(body) as? JsonObject)?.keys?.containsAll(listOf("data", "error")) }.getOrNull() == true

private fun JsonElement?.text(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
