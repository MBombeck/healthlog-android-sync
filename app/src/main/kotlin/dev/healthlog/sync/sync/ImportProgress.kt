package dev.healthlog.sync.sync

/**
 * One line of the first-import list: a data type, whether its history is in,
 * how much went over, and what the server made of it. [stored] is null for an
 * import begun before the app counted the server's answers, whose count would
 * be short; [skipped] is by the server's reason. [partial] are records
 * it holds only a part of. [read] is how much of the
 * type's time is behind it, from 0 to 1.
 */
data class TypeProgress(
    val type: String,
    val done: Boolean,
    val sent: Long,
    val stored: Long? = null,
    val skipped: Map<String, Long> = emptyMap(),
    val read: Float = if (done) 1f else 0f,
    val partial: Long = 0,
)

object ImportProgress {
    /**
     * The rows for [types], the types the last run read, from their stored
     * [states]. A type without a state yet has not started. The list is empty
     * once every type is done, so it shows only while the first import runs
     * (or the import of a type the server or the user added later).
     */
    fun rows(types: Set<String>, states: Map<String, TypeState>, now: Long = System.currentTimeMillis()): List<TypeProgress> {
        val rows = all(types, states, now)
        return if (rows.all { it.done }) emptyList() else rows
    }

    /** Every row for [types], also once the import is done: what the history screen keeps showing. */
    fun all(types: Set<String>, states: Map<String, TypeState>, now: Long = System.currentTimeMillis()): List<TypeProgress> {
        val rows = types.map { type ->
            val st = states[type] ?: TypeState()
            if (st.counted) {
                TypeProgress(type, st.backfillDone, st.backfillSent, st.stored, st.skipped, read = read(st, now), partial = st.partial)
            } else {
                TypeProgress(type, st.backfillDone, st.backfillSent, read = read(st, now))
            }
        }
        return rows.sortedBy { it.type }
    }

    /** The history is read from now back to its floor, and the cursor says how far that is. */
    private fun read(st: TypeState, now: Long): Float {
        if (st.backfillDone) return 1f
        val floor = st.backfillFloor?.takeIf { it < now } ?: return 0f
        val cursor = st.backfillCursor ?: return 0f
        return ((now - cursor).toFloat() / (now - floor)).coerceIn(0f, 1f)
    }
}
