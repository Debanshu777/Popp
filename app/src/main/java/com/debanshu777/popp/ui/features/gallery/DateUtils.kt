package com.debanshu777.popp.ui.features.gallery

import com.debanshu777.popp.data.media.MediaDescriptor
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val dailyFormatter = DateTimeFormatter.ofPattern("MMMM d, yyyy", Locale.getDefault())
private val monthlyFormatter = DateTimeFormatter.ofPattern("MMMM yyyy", Locale.getDefault())

/** MediaStore stores DATE_ADDED in seconds. */
private fun Long.secondsToLocalDate(): LocalDate =
    Instant.ofEpochSecond(this).atZone(ZoneId.systemDefault()).toLocalDate()

private fun formatDailyHeader(date: LocalDate, today: LocalDate): String = when (date) {
    today -> "Today"
    today.minusDays(1) -> "Yesterday"
    else -> date.format(dailyFormatter)
}

private fun formatMonthlyHeader(month: YearMonth): String = month.format(monthlyFormatter)

fun List<MediaDescriptor.Content>.groupByDate(): Map<String, List<MediaDescriptor.Content>> {
    val today = LocalDate.now()
    return groupAndSort(
        keyFor = { it.dateAdded.secondsToLocalDate() },
        labelFor = { date -> formatDailyHeader(date, today) }
    )
}

fun List<MediaDescriptor.Content>.groupByMonth(): Map<String, List<MediaDescriptor.Content>> =
    groupAndSort(
        keyFor = { YearMonth.from(it.dateAdded.secondsToLocalDate()) },
        labelFor = { it.format(monthlyFormatter) }
    )

/**
 * Group items, then sort group keys by max [MediaDescriptor.Content.dateAdded] descending —
 * preserves chronology without re-parsing formatted labels.
 * Returns a [LinkedHashMap] so iteration order matches sort order.
 */
private inline fun <K : Comparable<K>> List<MediaDescriptor.Content>.groupAndSort(
    keyFor: (MediaDescriptor.Content) -> K,
    labelFor: (K) -> String
): Map<String, List<MediaDescriptor.Content>> {
    if (isEmpty()) return emptyMap()
    val groups = LinkedHashMap<K, MutableList<MediaDescriptor.Content>>()
    for (item in this) {
        groups.getOrPut(keyFor(item)) { mutableListOf() }.add(item)
    }
    return groups.entries
        .sortedByDescending { it.key }
        .associateTo(LinkedHashMap(groups.size)) { (key, items) -> labelFor(key) to items }
}

fun getSectionCountString(count: Int): String = when (count) {
    0 -> "No items"
    1 -> "1 item"
    else -> "$count items"
}
