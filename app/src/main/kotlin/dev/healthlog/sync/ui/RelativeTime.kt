package dev.healthlog.sync.ui

import android.icu.text.DisplayContext
import android.icu.text.RelativeDateTimeFormatter
import android.icu.text.RelativeDateTimeFormatter.AbsoluteUnit
import android.icu.text.RelativeDateTimeFormatter.Direction
import android.icu.util.ULocale
import android.text.format.DateUtils
import kotlin.math.abs

/**
 * How far [at] is from [now] in the phone's language, to the [unit]. Below a
 * minute it is "now"; Android's own text would be "0 minutes ago".
 */
internal fun relativeTime(at: Long, now: Long, unit: Long = DateUtils.MINUTE_IN_MILLIS): String =
    if (unit == DateUtils.MINUTE_IN_MILLIS && abs(now - at) < unit) {
        RelativeDateTimeFormatter.getInstance(
            ULocale.getDefault(), null, RelativeDateTimeFormatter.Style.LONG, DisplayContext.CAPITALIZATION_FOR_BEGINNING_OF_SENTENCE,
        ).format(Direction.PLAIN, AbsoluteUnit.NOW)
    } else {
        DateUtils.getRelativeTimeSpanString(at, now, unit).toString()
    }
