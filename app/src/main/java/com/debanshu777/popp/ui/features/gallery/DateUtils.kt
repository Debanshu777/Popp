package com.debanshu777.popp.ui.features.gallery

import com.debanshu777.popp.data.media.MediaDescriptor
import java.text.SimpleDateFormat
import java.util.*

private fun formatDailyHeader(calendar: Calendar): String {
    val today = Calendar.getInstance()
    val yesterday = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
    
    return when {
        isSameDay(calendar, today) -> "Today"
        isSameDay(calendar, yesterday) -> "Yesterday"
        else -> {
            val dateFormat = SimpleDateFormat("MMMM d, yyyy", Locale.getDefault())
            dateFormat.format(calendar.time)
        }
    }
}

private fun formatMonthlyHeader(calendar: Calendar): String {
    val monthFormat = SimpleDateFormat("MMMM yyyy", Locale.getDefault())
    return monthFormat.format(calendar.time)
}

private fun isSameDay(cal1: Calendar, cal2: Calendar): Boolean {
    return cal1.get(Calendar.YEAR) == cal2.get(Calendar.YEAR) &&
           cal1.get(Calendar.DAY_OF_YEAR) == cal2.get(Calendar.DAY_OF_YEAR)
}

fun List<MediaDescriptor.Content>.groupByDate(): Map<String, List<MediaDescriptor.Content>> {
    val dailyGroups = mutableMapOf<String, MutableList<MediaDescriptor.Content>>()
    val calendar = Calendar.getInstance()
    
    forEach { media ->
        calendar.timeInMillis = media.dateAdded
        val key = formatDailyHeader(calendar)
        dailyGroups.getOrPut(key) { mutableListOf() }.add(media)
    }
    
    return dailyGroups.toSortedMap(Comparator<String> { key1, key2 ->
        val value1 = when (key1) {
            "Today" -> Long.MAX_VALUE
            "Yesterday" -> Long.MAX_VALUE - 1
            else -> {
                try {
                    val dateFormat = SimpleDateFormat("MMMM d, yyyy", Locale.getDefault())
                    dateFormat.parse(key1)?.time ?: 0L
                } catch (e: Exception) {
                    0L
                }
            }
        }
        val value2 = when (key2) {
            "Today" -> Long.MAX_VALUE
            "Yesterday" -> Long.MAX_VALUE - 1
            else -> {
                try {
                    val dateFormat = SimpleDateFormat("MMMM d, yyyy", Locale.getDefault())
                    dateFormat.parse(key2)?.time ?: 0L
                } catch (e: Exception) {
                    0L
                }
            }
        }
        value2.compareTo(value1)
    })
}

fun List<MediaDescriptor.Content>.groupByMonth(): Map<String, List<MediaDescriptor.Content>> {
    val monthlyGroups = mutableMapOf<String, MutableList<MediaDescriptor.Content>>()
    val calendar = Calendar.getInstance()
    
    forEach { media ->
        calendar.timeInMillis = media.dateAdded
        val key = formatMonthlyHeader(calendar)
        monthlyGroups.getOrPut(key) { mutableListOf() }.add(media)
    }
    
    return monthlyGroups.toSortedMap(Comparator<String> { key1, key2 ->
        val value1 = try {
            val monthFormat = SimpleDateFormat("MMMM yyyy", Locale.getDefault())
            monthFormat.parse(key1)?.time ?: 0L
        } catch (e: Exception) {
            0L
        }
        val value2 = try {
            val monthFormat = SimpleDateFormat("MMMM yyyy", Locale.getDefault())
            monthFormat.parse(key2)?.time ?: 0L
        } catch (e: Exception) {
            0L
        }
        value2.compareTo(value1)
    })
}

fun getSectionCountString(count: Int): String {
    return when (count) {
        0 -> "No items"
        1 -> "1 item"
        else -> "$count items"
    }
}