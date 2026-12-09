package dev.healthlog.sync.sync

/**
 * One line of the first-import list: a data type, whether its history is in,
 * how much went over, and what the server made of it. [stored] is null for an
 * import begun before the app counted the server's answers, whose count would
 * be short; [skipped] is by the server's reason.
 */
data class TypeProgress(
    val type: String,
    val done: Boolean,
    val sent: Long,
    val stored: Long? = null,
    val skipped: Map<String, Long> = emptyMap(),
)

object ImportProgress {
    /**
     * The rows for [types], the types the last run read, from their stored
     * [states]. A type without a state yet has not started. The list is empty
     * once every type is done, so it shows only while the first import runs
     * (or the import of a type the server or the user added later).
     */
    fun rows(types: Set<String>, states: Map<String, TypeState>): List<TypeProgress> {
        val rows = all(types, states)
        return if (rows.all { it.done }) emptyList() else rows
    }

    /** Every row for [types], also once the import is done: what the history screen keeps showing. */
    fun all(types: Set<String>, states: Map<String, TypeState>): List<TypeProgress> {
        val rows = types.map { type ->
            val st = states[type] ?: TypeState()
            if (st.counted) {
                TypeProgress(type, st.backfillDone, st.backfillSent, st.stored, st.skipped)
            } else {
                TypeProgress(type, st.backfillDone, st.backfillSent)
            }
        }
        return rows.sortedBy { it.type }
    }
}
