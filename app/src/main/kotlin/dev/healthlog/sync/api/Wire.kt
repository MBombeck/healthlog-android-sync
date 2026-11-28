package dev.healthlog.sync.api

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/*
 * Wire shapes for /api/health-connect/{pair,state,batch}.
 *
 * The server owns this contract (MBombeck/healthlog-ios-dev#206, server branch
 * feat/150-health-connect-sync, docs/integrations/health-connect.md). Until the
 * exact JSON is posted there, every shape below follows the contract summary in
 * #206 and the draft in docs/KONZEPT.md. Anything not stated in #206 is marked
 * ASSUMPTION and is the first thing to change once the server schema lands.
 *
 * Responses are parsed leniently (unknown keys ignored, missing keys default),
 * so a server that adds fields never breaks an installed app.
 */

val WireJson: Json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
    coerceInputValues = true
}

// ---------------------------------------------------------------- pair

/** POST /api/health-connect/pair. Field names as listed in #206. */
@Serializable
data class PairRequest(
    val code: String,
    val installId: String,
    val deviceModel: String,
    val appVersion: String,
)

/**
 * ASSUMPTION: names `token` and `tokenExpiresAt` come from the draft in
 * KONZEPT.md; #206 only says "a narrow token valid for 365 days".
 */
@Serializable
data class PairResponse(
    val token: String,
    val tokenExpiresAt: String? = null,
    val server: ServerInfo? = null,
)

@Serializable
data class ServerInfo(
    val version: String? = null,
    val features: List<String> = emptyList(),
)

// ---------------------------------------------------------------- state

/**
 * GET /api/health-connect/state. #206: wanted types, packages to skip, days of
 * raw heart rate (90), the history limit and the batch limits.
 * ASSUMPTION: every field name below.
 */
@Serializable
data class StateResponse(
    /** Health Connect record class names, e.g. "WeightRecord". Null = all. */
    val wantedTypes: List<String>? = null,
    val skipPackages: List<String> = emptyList(),
    val backfill: Backfill = Backfill(),
    val limits: Limits = Limits(),
    val minAppVersion: String? = null,
)

@Serializable
data class Backfill(
    /** How far back the first sync reads. Null = no server limit. */
    val historyDays: Int? = null,
    /** Raw heart-rate samples only this far back, hourly means before. */
    val heartRateDays: Int = 90,
)

/** Defaults are the limits stated in #206. */
@Serializable
data class Limits(
    val maxItems: Int = 500,
    val maxHeartRateSamples: Int = 5_000,
    val maxBytes: Int = 4_000_000,
)

// ---------------------------------------------------------------- batch

/**
 * POST /api/health-connect/batch with a required Idempotency-Key header.
 * #206 names `records`, `aggregates` and `deletes` (ids only).
 * ASSUMPTION: `installId` and `trigger` (from KONZEPT.md).
 */
@Serializable
data class BatchRequest(
    val installId: String,
    val trigger: String,
    val records: List<WireRecord> = emptyList(),
    val aggregates: List<WireAggregate> = emptyList(),
    val deletes: List<String> = emptyList(),
)

/**
 * One Health Connect record, passed through as raw as possible. #206: Health
 * Connect id, type, package, device type, times, and `fields` in the export's
 * column names and units.
 *
 * ASSUMPTION: the envelope key names, ISO-8601 instants for times, and the
 * Health Connect class name ("WeightRecord") as `type`. Instant records set
 * `time`/`zoneOffsetSeconds`, interval records `startTime`/`endTime` and their
 * offsets.
 */
@Serializable
data class WireRecord(
    val type: String,
    val id: String,
    val dataOrigin: String,
    val lastModifiedTime: String? = null,
    val clientRecordId: String? = null,
    val recordingMethod: Int? = null,
    val deviceType: Int? = null,
    val deviceManufacturer: String? = null,
    val deviceModel: String? = null,
    val time: String? = null,
    val zoneOffsetSeconds: Int? = null,
    val startTime: String? = null,
    val endTime: String? = null,
    val startZoneOffsetSeconds: Int? = null,
    val endZoneOffsetSeconds: Int? = null,
    val fields: JsonObject = JsonObject(emptyMap()),
)

/**
 * Day totals (steps, energy, distance, floors) from Health Connect's
 * priority-aware aggregation, and hourly heart-rate means for history older
 * than `heartRateDays`.
 *
 * ASSUMPTION: the whole shape. `date` is the local calendar day, `hour` the
 * local hour (0-23) for hourly means; `metric` names follow the export columns.
 */
@Serializable
data class WireAggregate(
    val metric: String,
    val date: String,
    val hour: Int? = null,
    val value: Double,
    val min: Double? = null,
    val max: Double? = null,
    val count: Long? = null,
    val zoneOffsetSeconds: Int? = null,
)

/**
 * #206: one result per item, `inserted | updated | unchanged | skipped(reason)
 * | rejected | deleted | not_found`. Only a non-2xx holds the change token
 * back, so the app reads the results for its status line, nothing more.
 * ASSUMPTION: the `results` array with `id`/`status`/`reason`.
 */
@Serializable
data class BatchResponse(
    val results: List<ItemResult> = emptyList(),
) {
    /**
     * True when every result is final. A 2xx that carries a status the app does
     * not know (a server asking to try again, a newer contract) does not move
     * the change token; the iOS app learned that a bare 200 is not proof.
     */
    fun settled(): Boolean = results.all { it.status in FINAL }

    companion object {
        val FINAL = setOf("inserted", "updated", "unchanged", "duplicate", "skipped", "rejected", "deleted", "not_found")
    }
}

@Serializable
data class ItemResult(
    val id: String? = null,
    val status: String = "",
    val reason: String? = null,
)

/**
 * ASSUMPTION: the error envelope. Both `{"error":"..."}` and
 * `{"error":{"code":"...","message":"..."}}` are read; anything else falls
 * back to the HTTP status.
 */
internal fun errorMessage(body: String?): String? {
    if (body.isNullOrBlank()) return null
    return runCatching {
        val root = WireJson.parseToJsonElement(body) as? JsonObject ?: return null
        when (val e = root["error"]) {
            is JsonObject -> (e["message"] ?: e["code"])?.let { it.toString().trim('"') }
            null -> (root["message"])?.toString()?.trim('"')
            else -> e.toString().trim('"')
        }
    }.getOrNull()
}
