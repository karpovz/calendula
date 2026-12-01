package ru.caldavtask.protocol

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

/** Returns null when the resource needs a recurrence/time-zone representation not yet supported. */
object EventWindow {
    fun overlaps(raw: String, from: LocalDate, until: LocalDate, zone: ZoneId): Boolean? {
        require(until.isAfter(from))
        val event = EventReader.read(raw) ?: return null
        return runCatching {
            if (event.allDay) {
                val start = LocalDate.parse(event.start, DateTimeFormatter.BASIC_ISO_DATE)
                val end = event.end?.let { LocalDate.parse(it, DateTimeFormatter.BASIC_ISO_DATE) } ?: start.plusDays(1)
                val duration = ChronoUnit.DAYS.between(start, end)
                require(duration in 1..3650)
                if (event.recurring) {
                    val expandedFrom = from.minusDays(duration - 1)
                    AllDayRecurrence.occurrences(raw, expandedFrom, until).any { it.isBefore(until) && it.plusDays(duration).isAfter(from) }
                } else start.isBefore(until) && end.isAfter(from)
            } else {
                if (event.recurring) return null
                val fmt = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmssX")
                val start = Instant.from(fmt.parse(requireNotNull(event.start)))
                val end = event.end?.let { Instant.from(fmt.parse(it)) } ?: start
                require(!end.isBefore(start))
                val windowStart = from.atStartOfDay(zone).toInstant()
                val windowEnd = until.atStartOfDay(zone).toInstant()
                if (start == end) !start.isBefore(windowStart) && start.isBefore(windowEnd) else start.isBefore(windowEnd) && end.isAfter(windowStart)
            }
        }.getOrNull()
    }
}
