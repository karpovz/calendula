package ru.caldavtask.protocol

import org.dmfs.rfc5545.DateTime
import org.dmfs.rfc5545.recur.RecurrenceRule
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/** Expands a single all-day VEVENT without modifying its source. */
object AllDayRecurrence {
    private val fmt = DateTimeFormatter.BASIC_ISO_DATE
    fun occurrences(raw: String, from: LocalDate, untilExclusive: LocalDate): List<LocalDate> {
        require(untilExclusive.isAfter(from) && java.time.temporal.ChronoUnit.DAYS.between(from, untilExclusive) <= 3660)
        val lines = raw.replace("\r\n", "\n").split('\n').fold(mutableListOf<String>()) { out, line ->
            if ((line.startsWith(' ') || line.startsWith('\t')) && out.isNotEmpty()) out[out.lastIndex] += line.substring(1) else out.add(line)
            out
        }
        require(lines.count { it.equals("BEGIN:VEVENT", true) } == 1) { "Series with exceptions are not supported by this preview" }
        val event = requireNotNull(EventReader.read(raw))
        require(event.allDay && event.start != null)
        val start = LocalDate.parse(event.start, fmt)
        val candidates = sortedSetOf<LocalDate>()
        val exclusions = mutableSetOf<LocalDate>()
        fun addIfInRange(date: LocalDate) { if (!date.isBefore(from) && date.isBefore(untilExclusive)) candidates.add(date) }
        addIfInRange(start)
        var inside = false; var nested = 0; var ruleCount = 0
        for (line in lines) {
            if (line.equals("BEGIN:VEVENT", true)) { inside = true; continue }
            if (line.equals("END:VEVENT", true)) { inside = false; continue }
            if (!inside) continue
            if (line.startsWith("BEGIN:", true)) { nested++; continue }
            if (line.startsWith("END:", true)) { nested--; continue }
            if (nested != 0) continue
            val header = line.substringBefore(':'); val name = header.substringBefore(';').uppercase(); val value = line.substringAfter(':', "")
            when (name) {
                "RECURRENCE-ID" -> throw IllegalArgumentException("Exception instances are not supported by this preview")
                "RRULE" -> {
                    require(++ruleCount == 1)
                    val iterator = RecurrenceRule(value, RecurrenceRule.RfcMode.RFC5545_STRICT).iterator(DateTime(start.year, start.monthValue - 1, start.dayOfMonth))
                    var count = 0
                    while (iterator.hasNext()) {
                        require(count++ < 10000) { "Recurrence expansion limit exceeded" }
                        val date = iterator.nextDateTime()
                        val next = LocalDate.of(date.year, date.month + 1, date.dayOfMonth)
                        if (!next.isBefore(untilExclusive)) break
                        addIfInRange(next)
                    }
                }
                "RDATE", "EXDATE" -> {
                    require(header.substringAfter(';', "").equals("VALUE=DATE", true)) { "Only date-only recurrence values are supported" }
                    for (token in value.split(',')) {
                        val date = LocalDate.parse(token, fmt)
                        if (name == "RDATE") addIfInRange(date) else exclusions.add(date)
                    }
                }
            }
        }
        return candidates.filterNot { it in exclusions }
    }
}
