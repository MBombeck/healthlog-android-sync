package dev.healthlog.sync.sync

import dev.healthlog.sync.api.BatchResponse
import dev.healthlog.sync.api.WireAggregate
import dev.healthlog.sync.api.WireRecord

/**
 * What the server did with the items of one type: how many it holds (new,
 * updated, or already there unchanged) and how many it did not store, by its
 * reason. A refused item (`rejected`) is never counted as stored.
 */
data class Tally(val stored: Long = 0, val skipped: Map<String, Long> = emptyMap()) {
    operator fun plus(other: Tally) = Tally(
        stored + other.stored,
        (skipped.keys + other.skipped.keys).associateWith { (skipped[it] ?: 0) + (other.skipped[it] ?: 0) },
    )

    companion object {
        private val STORED = setOf("inserted", "updated", "unchanged")
        private val NOT_STORED = setOf("skipped", "rejected")

        /**
         * Per type, from the server's [response] to [batch]. Results are
         * index-aligned per kind: a record's type is its own, an aggregate's
         * comes from [typeOf]. Deletions and results the batch has no item
         * for are left out.
         */
        fun of(batch: Batch, response: BatchResponse, typeOf: (WireAggregate) -> String?): Map<String, Tally> {
            val out = mutableMapOf<String, Tally>()
            for ((item, one) in each(batch, response)) {
                val type = when (item) {
                    is WireRecord -> item.type
                    is WireAggregate -> typeOf(item)
                    else -> null
                } ?: continue
                out[type] = (out[type] ?: Tally()) + one
            }
            return out
        }

        /**
         * The server's answer to each item of [batch], as the item the batch
         * holds (the same object) and a count of one. Deletions, results the
         * batch has no item for and statuses this app does not know are left out.
         */
        fun each(batch: Batch, response: BatchResponse): List<Pair<Any, Tally>> = response.results.mapNotNull { r ->
            val item: Any = when (r.kind) {
                "record" -> batch.records.getOrNull(r.index)
                "aggregate" -> batch.aggregates.getOrNull(r.index)
                else -> null
            } ?: return@mapNotNull null
            when (r.status) {
                in STORED -> item to Tally(stored = 1)
                in NOT_STORED -> item to Tally(skipped = mapOf((r.reason ?: r.status) to 1L))
                else -> null
            }
        }

        /**
         * One record from the answers to its [parts] (a long heart-rate series
         * goes out in several): stored when the server holds any part, else
         * skipped once, for the first part's reason. Null without an answer.
         */
        fun once(parts: List<Tally>): Tally? =
            if (parts.any { it.stored > 0 }) Tally(stored = 1) else parts.firstOrNull()?.let { first ->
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
    /** A reason this app does not know, from a newer server, or a write that failed there. */
    OTHER,
    ;

    companion object {
        private val BY_REASON: Map<String, SkipGroup> = buildMap {
            listOf(
                "same_reading_other_source", "same_instant_exists", "hour_already_raw", "folded_window",
                "stale", "day_logged_elsewhere", "heavier_flow_same_day",
            ).forEach { put(it, ALREADY_THERE) }
            // A meal removed in HealthLog answers `deleted`.
            listOf("deleted_in_healthlog", "deleted").forEach { put(it, DELETED_IN_HEALTHLOG) }
            listOf("type_not_wanted", "cycle_module_off", "nutrients_module_off").forEach { put(it, SWITCHED_OFF) }
            put("skipped_package", DIRECT_INTEGRATION)
            listOf(
                "out_of_range", "malformed", "no_value", "unknown_stage", "unmapped_stage", "out_of_bed",
                "meal_record", "unknown_nutrient", "unit_mismatch", "value_out_of_range", "time_invalid", "empty",
                "rejected",
            ).forEach { put(it, NOT_USABLE) }
        }

        fun of(reason: String): SkipGroup = BY_REASON[reason] ?: OTHER

        /**
         * [skipped] by group, largest first, at most [max] entries: past that
         * the rest is folded into one [OTHER] entry at the end.
         */
        fun summary(skipped: Map<String, Long>, max: Int = 2): List<Pair<SkipGroup, Long>> {
            val groups = skipped.entries.filter { it.value > 0 }
                .groupBy({ of(it.key) }, { it.value })
                .map { (g, n) -> g to n.sum() }
                .sortedWith(compareByDescending<Pair<SkipGroup, Long>> { it.second }.thenBy { it.first.ordinal })
            if (groups.size <= max) return groups
            val head = groups.take(max - 1).filter { it.first != OTHER }
            return head + (OTHER to groups.sumOf { it.second } - head.sumOf { it.second })
        }
    }
}
