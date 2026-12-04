package dev.healthlog.sync.sync

/** One line of the first-import list: a data type, whether its history is in, and how much went over. */
data class TypeProgress(val type: String, val done: Boolean, val sent: Long)

object ImportProgress {
    /**
     * The rows for [types], the types the last run read, from their stored
     * [states]. A type without a state yet has not started. The list is empty
     * once every type is done, so it shows only while the first import runs
     * (or the import of a type the server or the user added later).
     */
    fun rows(types: Set<String>, states: Map<String, TypeState>): List<TypeProgress> {
        val rows = types.map { type ->
            val st = states[type] ?: TypeState()
            TypeProgress(type, st.backfillDone, st.backfillSent)
        }
        return if (rows.all { it.done }) emptyList() else rows.sortedBy { it.type }
    }
}
