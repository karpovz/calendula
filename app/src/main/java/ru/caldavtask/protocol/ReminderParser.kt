package ru.caldavtask.protocol

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

data class Reminder(val at: Instant, val title: String, val alarmIndex: Int, val occurrence: String = "")

/** Read-only support for DISPLAY alarms on single non-recurring events or tasks. */
object ReminderParser {
    fun localTaskReminder(raw: String, minutesBefore: Int, zone: ZoneId): Reminder? = runCatching {
        require(minutesBefore in 0..10080)
        val task = VTodoReader.read(raw).single()
        if (task.status.equals("COMPLETED", true) || task.status.equals("CANCELLED", true)) return null
        if (raw.lineSequence().any { it.startsWith("RRULE", true) || it.startsWith("RDATE", true) || it.startsWith("RECURRENCE-ID", true) }) return null
        require(task.dueParameters?.contains("VALUE=DATE", true) == true && task.due?.length == 8)
        val date = LocalDate.parse(task.due, DateTimeFormatter.BASIC_ISO_DATE)
        Reminder(date.atStartOfDay(zone).toInstant().minusSeconds(minutesBefore * 60L), task.summary.orEmpty(), -1)
    }.getOrNull()
    fun parse(raw: String, defaultZone: ZoneId, now: Instant = Instant.now()): List<Reminder> {
        val lines = raw.replace("\r\n", "\n").split('\n').fold(mutableListOf<String>()) { out, line ->
            if ((line.startsWith(' ') || line.startsWith('\t')) && out.isNotEmpty()) out[out.lastIndex] += line.substring(1) else out.add(line)
            out
        }
        val eventCount = lines.count { it.equals("BEGIN:VEVENT", true) }
        val taskCount = lines.count { it.equals("BEGIN:VTODO", true) }
        if (eventCount + taskCount != 1) return emptyList()
        val component = if (eventCount == 1) "VEVENT" else "VTODO"
        var insideEvent = false; var insideAlarm = false
        var start: Instant? = null; var end: Instant? = null; var title = ""; var recurring = false; var completed = false; var alarmIndex = 0
        val result = mutableListOf<Reminder>()
        var trigger: String? = null; var action: String? = null; var triggerHeader = ""
        val alarms = mutableListOf<Triple<String, String, Int>>()
        for (line in lines) {
            if (line.equals("BEGIN:$component", true)) { insideEvent = true; continue }
            if (line.equals("END:$component", true)) { insideEvent = false; continue }
            if (!insideEvent) continue
            if (line.equals("BEGIN:VALARM", true)) { insideAlarm = true; trigger = null; action = null; triggerHeader = ""; continue }
            if (line.equals("END:VALARM", true)) {
                if (action.equals("DISPLAY", true) && trigger != null) alarms.add(Triple(requireNotNull(trigger), triggerHeader, alarmIndex))
                alarmIndex++; insideAlarm = false; continue
            }
            val head = line.substringBefore(':'); val key = head.substringBefore(';').uppercase(); val value = line.substringAfter(':', "")
            if (insideAlarm) {
                when (key) { "ACTION" -> action = value; "TRIGGER" -> { trigger = value; triggerHeader = head } }
            } else when (key) {
                "RRULE", "RDATE", "RECURRENCE-ID" -> recurring = true
                "SUMMARY" -> title = value.replace("\\n", "\n").replace("\\,", ",").replace("\\;", ";").replace("\\\\", "\\")
                "DTSTART" -> start = parseStart(head, value, defaultZone)
                "DTEND", "DUE" -> end = parseStart(head, value, defaultZone)
                "STATUS" -> if (value.equals("COMPLETED", true) || value.equals("CANCELLED", true)) completed = true
            }
        }
        if (completed) return emptyList()
        if (recurring) {
            val event = EventReader.read(raw) ?: return emptyList()
            if (component != "VEVENT" || !event.allDay || event.start == null) return emptyList()
            val startDate = runCatching { LocalDate.parse(event.start, DateTimeFormatter.BASIC_ISO_DATE) }.getOrNull() ?: return emptyList()
            val endDate = event.end?.let { runCatching { LocalDate.parse(it, DateTimeFormatter.BASIC_ISO_DATE) }.getOrNull() } ?: startDate.plusDays(1)
            val days = java.time.temporal.ChronoUnit.DAYS.between(startDate, endDate)
            if (days !in 1..3650) return emptyList()
            val from = now.atZone(defaultZone).toLocalDate().minusDays(8)
            val occurrences = runCatching { AllDayRecurrence.occurrences(raw, from, from.plusDays(374)) }.getOrNull() ?: return emptyList()
            for (date in occurrences) for ((value, head, index) in alarms) {
                if (head.contains("VALUE=DATE-TIME", true)) continue
                val at = runCatching {
                    val anchor = if (head.contains("RELATED=END", true)) date.plusDays(days) else date
                    anchor.atStartOfDay(defaultZone).toInstant().plus(Duration.parse(value.uppercase()))
                }.getOrNull() ?: continue
                result.add(Reminder(at, title, index, date.toString()))
            }
            return result
        }
        for ((value, head, index) in alarms) {
            val at = runCatching {
                if (head.contains("VALUE=DATE-TIME", true)) {
                    require(value.endsWith('Z'))
                    parseStart("DTSTART", value, defaultZone)
                } else {
                    val anchor = if (head.contains("RELATED=END", true)) end else start
                    requireNotNull(anchor).plus(Duration.parse(value.uppercase()))
                }
            }.getOrNull() ?: continue
            result.add(Reminder(at, title, index))
        }
        return result
    }
    private fun parseStart(header: String, value: String, defaultZone: ZoneId): Instant? = runCatching {
        when {
            header.contains("VALUE=DATE", true) && !header.contains("VALUE=DATE-TIME", true) -> LocalDate.parse(value, DateTimeFormatter.BASIC_ISO_DATE).atStartOfDay(defaultZone).toInstant()
            value.endsWith('Z') -> LocalDateTime.parse(value.dropLast(1), DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")).toInstant(ZoneOffset.UTC)
            else -> {
                val tzid = header.split(';').firstOrNull { it.startsWith("TZID=", true) }?.substringAfter('=')?.trim('"')
                val zone = tzid?.let(ZoneId::of) ?: defaultZone
                val local = LocalDateTime.parse(value, DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss"))
                val offsets = zone.rules.getValidOffsets(local)
                require(offsets.size == 1)
                local.atOffset(offsets.single()).toInstant()
            }
        }
    }.getOrNull()
}
