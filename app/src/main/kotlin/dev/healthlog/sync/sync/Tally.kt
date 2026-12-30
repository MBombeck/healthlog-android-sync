package dev.healthlog.sync.sync

import dev.healthlog.sync.api.BatchResponse
import dev.healthlog.sync.api.ItemResult

/**
 * What the server did with the items of one type: how many it holds (new,
 * updated, or already there unchanged) and how many it did not store, by its
 * reason. A refused item (`rejected`) is never counted as stored. [partial]
 * are items of which it holds some and refused the rest: a record sent in
 * parts, one it keeps as several rows ([ItemResult.refusedRows]), or a workout
 * without its track or curve ([ItemResult.omitted]).
 */
data class Tally(val stored: Long = 0, val skipped: Map<String, Long> = emptyMap(), val partial: Long = 0) {
    operator fun plus(other: Tally) = Tally(
        stored + other.stored,
        (skipped.keys + other.skipped.keys).associateWith { (skipped[it] ?: 0) + (other.skipped[it] ?: 0) },
        partial + other.partial,
    )

    companion object {
        private val STORED = setOf("inserted", "updated", "unchanged")
        private val NOT_STORED = setOf("skipped", "rejected")
        private val REFUSED = setOf(SkipGroup.NOT_SAVED, SkipGroup.NOT_USABLE)

        /**
         * The server's answer to each item of [batch], as the item the batch
         * holds (the same object) and a count of one. Results are index-aligned
         * per kind. Deletions, results the batch has no item for and statuses
         * this app does not know are left out.
         */
        fun each(batch: Batch, response: BatchResponse): List<Pair<Any, Tally>> = response.results.mapNotNull { r ->
            val item: Any = when (r.kind) {
                "record" -> batch.records.getOrNull(r.index)
                "aggregate" -> batch.aggregates.getOrNull(r.index)
                else -> null
            } ?: return@mapNotNull null
            when (r.status) {
                in STORED -> item to if ((r.refusedRows?.count ?: 0) > 0 || r.omitted.isNotEmpty()) Tally(partial = 1) else Tally(stored = 1)
                in NOT_STORED -> item to Tally(skipped = mapOf((r.reason ?: r.status) to 1L))
                else -> null
            }
        }

        /**
         * One record from the answers to its [parts] (a long heart-rate series
         * goes out in several): partial when the server holds one part and
         * refused another or some of its rows, stored when it holds any and has a reason of its own
         * for the rest, else skipped once, for the first part's reason. Null
         * without an answer.
         */
        fun once(parts: List<Tally>): Tally? =
            if (parts.any { it.stored > 0 || it.partial > 0 }) {
                val refused = parts.any { p -> p.partial > 0 || p.skipped.keys.any { SkipGroup.of(it) in REFUSED } }
                if (refused) Tally(partial = 1) else Tally(stored = 1)
            } else parts.firstOrNull()?.let { first ->
                Tally(skipped = first.skipped.keys.take(1).associateWith { 1L })
            }
    }
}

/** The server's skip reasons in a few plain groups, for one short line on the screen. */
enum class SkipGroup {
    /** HealthLog has the reading already, from this or another source. */
    ALREADY_THERE,
    DELETED_IN_HEALTHLOG,
    /** The type or its module is switched off in HealthLog. */
    SWITCHED_OFF,
    /** The source app's data arrives through a direct integration. */
    DIRECT_INTEGRATION,
    NOT_USABLE,
    /** Readings the server should have but could not store, at once or after every retry: they are missing there. */
    NOT_SAVED,
    /** A reason this app does not know, from a newer server. */
    OTHER,
    ;

    companion object {
        private val BY_REASON: Map<String, SkipGroup> = buildMap {
            listOf(
                "same_reading_other_source", "same_instant_exists", "profile_height_set", "hour_already_raw", "folded_window",
                "stale", "lower_than_stored", "would_lose_nutrients", "day_logged_elsewhere", "heavier_flow_same_day",
            ).forEach { put(it, ALREADY_THERE) }
            // A meal removed in HealthLog answers `deleted`.
            listOf("deleted_in_healthlog", "deleted").forEach { put(it, DELETED_IN_HEALTHLOG) }
            listOf("excluded", "type_not_wanted", "cycle_module_off", "nutrients_module_off").forEach { put(it, SWITCHED_OFF) }
            put("skipped_package", DIRECT_INTEGRATION)
            listOf(
                "out_of_range", "malformed", "no_value", "unknown_stage", "unmapped_stage", "out_of_bed",
                "meal_record", "unknown_nutrient", "unit_mismatch", "value_out_of_range", "time_invalid", "empty",
                "rejected",
            ).forEach { put(it, NOT_USABLE) }
            listOf("unwritable", "write_failed", "upsert_failed").forEach { put(it, NOT_SAVED) }
        }

        fun of(reason: String): SkipGroup = BY_REASON[reason] ?: OTHER

        /** How many of [skipped] are missing on the server, see [NOT_SAVED]. */
        fun notSaved(skipped: Map<String, Long>): Long = skipped.entries.sumOf { if (of(it.key) == NOT_SAVED) it.value else 0 }

        /**
         * [skipped] by group, largest first, at most [max] entries: past that
         * the rest is folded into one [OTHER] entry at the end. [NOT_SAVED]
         * comes on top of them and first, so it is never folded away.
         */
        fun summary(skipped: Map<String, Long>, max: Int = 2): List<Pair<SkipGroup, Long>> {
            val all = skipped.entries.filter { it.value > 0 }
                .groupBy({ of(it.key) }, { it.value })
                .map { (g, n) -> g to n.sum() }
            val (notSaved, others) = all.partition { it.first == NOT_SAVED }
            val groups = others
                .sortedWith(compareByDescending<Pair<SkipGroup, Long>> { it.second }.thenBy { it.first.ordinal })
            if (groups.size <= max) return notSaved + groups
            val head = groups.take(max - 1).filter { it.first != OTHER }
            return notSaved + head + (OTHER to groups.sumOf { it.second } - head.sumOf { it.second })
        }
    }
}
