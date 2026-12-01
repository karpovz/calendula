package ru.caldavtask.protocol

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

object ICalendarWriter {
    private val format = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)
    private fun hasUnsafe(lines: List<String>, component: String, names: Set<String>): Boolean {
        var inside = false
        var nested = 0
        for (line in lines) {
            if (line.equals("BEGIN:$component", true)) { inside = true; continue }
            if (line.equals("END:$component", true)) { inside = false; continue }
            if (!inside) continue
            if (line.startsWith("BEGIN:", true)) { nested++; continue }
            if (line.startsWith("END:", true)) { nested--; continue }
            if (nested == 0 && line.substringBefore(':').substringBefore(';').uppercase() in names) return true
        }
        return false
    }
    private fun fold(line: String): String {
        val out = StringBuilder()
        var bytes = 0
        var offset = 0
        while (offset < line.length) {
            val cp = line.codePointAt(offset)
            val text = String(Character.toChars(cp))
            val size = text.toByteArray(Charsets.UTF_8).size
            if (bytes + size > 75) { out.append("\r\n "); bytes = 1 }
            out.append(text)
            bytes += size
            offset += Character.charCount(cp)
        }
        return out.toString()
    }
    internal fun serialize(lines: List<String>): String = lines.dropLastWhile { it.isEmpty() }.joinToString("\r\n") { fold(it) } + "\r\n"
    fun canDeleteWithoutScheduling(raw: String, allowOrganizerOnly: Boolean = false): Boolean {
        val lines = raw.replace("\r\n", "\n").split('\n').fold(mutableListOf<String>()) { out, line ->
            if ((line.startsWith(' ') || line.startsWith('\t')) && out.isNotEmpty()) out[out.lastIndex] += line.substring(1) else out.add(line)
            out
        }
        val blocked = if (allowOrganizerOnly) setOf("ATTENDEE") else setOf("ATTENDEE", "ORGANIZER")
        return lines.none { it.substringBefore(':').substringBefore(';').uppercase() in blocked }
    }
    fun escape(value: String): String = value.replace("\\", "\\\\").replace("\n", "\\n").replace(";", "\\;").replace(",", "\\,")
    fun updateEventDetails(raw: String, description: String, location: String, url: String, allowOrganizerOnly: Boolean = false): String {
        require(!description.contains('\r') && !location.contains('\r') && !url.contains('\r') && !url.contains('\n'))
        val lines = raw.replace("\r\n", "\n").split('\n').fold(mutableListOf<String>()) { out, line ->
            if ((line.startsWith(' ') || line.startsWith('\t')) && out.isNotEmpty()) out[out.lastIndex] += line.substring(1) else out.add(line)
            out
        }
        require(lines.count { it.equals("BEGIN:VEVENT", true) } == 1)
        val unsafe = mutableSetOf("RRULE", "RDATE", "EXDATE", "RECURRENCE-ID", "ATTENDEE"); if (!allowOrganizerOnly) unsafe.add("ORGANIZER")
        require(!hasUnsafe(lines, "VEVENT", unsafe)) { "Recurring or shared events cannot be edited safely" }
        val previous = requireNotNull(EventReader.read(raw))
        val changed = buildSet {
            if (description != previous.description) add("DESCRIPTION")
            if (location != previous.location) add("LOCATION")
            if (url != previous.url) add("URL")
        }
        val out = mutableListOf<String>(); var inside = false; var nested = 0
        for (line in lines) {
            if (line.equals("BEGIN:VEVENT", true)) { inside = true; out.add(line); continue }
            if (line.equals("END:VEVENT", true)) {
                if ("DESCRIPTION" in changed && description.isNotEmpty()) out.add("DESCRIPTION:${escape(description)}")
                if ("LOCATION" in changed && location.isNotEmpty()) out.add("LOCATION:${escape(location)}")
                if ("URL" in changed && url.isNotEmpty()) out.add("URL:$url")
                out.add(line); inside = false; continue
            }
            if (inside && line.startsWith("BEGIN:", true)) nested++
            if (inside && line.startsWith("END:", true)) nested--
            val name = line.substringBefore(':').substringBefore(';').uppercase()
            if (!(inside && nested == 0 && name in changed)) out.add(line)
        }
        return serialize(out)
    }
    fun renameSeries(raw: String, title: String, allowOrganizerOnly: Boolean = false): String {
        require(title.isNotBlank() && !title.contains('\r'))
        val lines = raw.replace("\r\n", "\n").split('\n').fold(mutableListOf<String>()) { out, line ->
            if ((line.startsWith(' ') || line.startsWith('\t')) && out.isNotEmpty()) out[out.lastIndex] += line.substring(1) else out.add(line)
            out
        }
        require(lines.count { it.equals("BEGIN:VEVENT", true) } == 1 && EventReader.read(raw)?.recurring == true)
        val unsafe = mutableSetOf("RECURRENCE-ID", "ATTENDEE"); if (!allowOrganizerOnly) unsafe.add("ORGANIZER")
        require(!hasUnsafe(lines, "VEVENT", unsafe)) { "Detached or shared series cannot be edited safely" }
        val out = mutableListOf<String>(); var inside = false; var nested = 0
        for (line in lines) {
            if (line.equals("BEGIN:VEVENT", true)) { inside = true; out.add(line); continue }
            if (line.equals("END:VEVENT", true)) { out.add("SUMMARY:${escape(title)}"); out.add(line); inside = false; continue }
            if (inside && line.startsWith("BEGIN:", true)) nested++
            if (inside && line.startsWith("END:", true)) nested--
            if (!(inside && nested == 0 && line.substringBefore(':').substringBefore(';').equals("SUMMARY", true))) out.add(line)
        }
        return serialize(out)
    }
    fun excludeAllDayOccurrence(raw: String, date: LocalDate, allowOrganizerOnly: Boolean = false): String {
        val lines = raw.replace("\r\n", "\n").split('\n').fold(mutableListOf<String>()) { out, line ->
            if ((line.startsWith(' ') || line.startsWith('\t')) && out.isNotEmpty()) out[out.lastIndex] += line.substring(1) else out.add(line)
            out
        }
        require(lines.count { it.equals("BEGIN:VEVENT", true) } == 1)
        val event = requireNotNull(EventReader.read(raw))
        require(event.allDay && event.recurring) { "A recurring all-day event is required" }
        val unsafe = mutableSetOf("RECURRENCE-ID", "ATTENDEE"); if (!allowOrganizerOnly) unsafe.add("ORGANIZER")
        require(!hasUnsafe(lines, "VEVENT", unsafe)) { "Detached or shared series cannot be edited safely" }
        require(AllDayRecurrence.occurrences(raw, date, date.plusDays(1)).contains(date)) { "No occurrence exists on this date" }
        val end = lines.indexOfFirst { it.equals("END:VEVENT", true) }
        require(end >= 0)
        lines.add(end, "EXDATE;VALUE=DATE:${date.format(DateTimeFormatter.BASIC_ISO_DATE)}")
        return serialize(lines)
    }
    fun addDisplayReminder(raw: String, minutesBefore: Int): String {
        require(minutesBefore in 0..10080)
        val lines = raw.replace("\r\n", "\n").split('\n').toMutableList()
        require(lines.count { it.equals("BEGIN:VEVENT", true) } == 1)
        require(!hasUnsafe(lines, "VEVENT", setOf("RRULE", "RDATE", "RECURRENCE-ID"))) { "Recurring reminders are not supported" }
        val end = lines.indexOfFirst { it.equals("END:VEVENT", true) }
        require(end >= 0)
        lines.addAll(end, listOf("BEGIN:VALARM", "ACTION:DISPLAY", "DESCRIPTION:Reminder", "TRIGGER:-PT${minutesBefore}M", "END:VALARM"))
        return serialize(lines)
    }
    fun addTaskReminder(raw: String, minutesBefore: Int): String {
        require(minutesBefore in 0..10080)
        val lines = raw.replace("\r\n", "\n").split('\n').toMutableList()
        require(lines.count { it.equals("BEGIN:VTODO", true) } == 1)
        require(!hasUnsafe(lines, "VTODO", setOf("RRULE", "RDATE", "RECURRENCE-ID")))
        require(VTodoReader.read(raw).single().due != null) { "Task needs a due date for a reminder" }
        val end = lines.indexOfFirst { it.equals("END:VTODO", true) }
        require(end >= 0)
        lines.addAll(end, listOf("BEGIN:VALARM", "ACTION:DISPLAY", "DESCRIPTION:Reminder", "TRIGGER;RELATED=END:-PT${minutesBefore}M", "END:VALARM"))
        return serialize(lines)
    }
    fun addRecurrence(raw: String, frequency: String, interval: Int, count: Int?, until: LocalDate? = null, weekdays: Set<java.time.DayOfWeek> = emptySet(), zone: ZoneId = ZoneId.systemDefault()): String {
        require(frequency in setOf("DAILY", "WEEKLY", "MONTHLY", "YEARLY"))
        require(interval in 1..999)
        require(count == null || count in 1..9999)
        require(count == null || until == null) { "Choose count or end date, not both" }
        require(frequency == "WEEKLY" || weekdays.isEmpty())
        val event = requireNotNull(EventReader.read(raw))
        val eventStart = requireNotNull(event.start)
        val firstDate = if (event.allDay) LocalDate.parse(eventStart, DateTimeFormatter.BASIC_ISO_DATE) else Instant.from(format.parse(eventStart)).atZone(zone).toLocalDate()
        require(until == null || !until.isBefore(firstDate)) { "End date precedes the first event" }
        val dayNames = mapOf(java.time.DayOfWeek.MONDAY to "MO", java.time.DayOfWeek.TUESDAY to "TU", java.time.DayOfWeek.WEDNESDAY to "WE", java.time.DayOfWeek.THURSDAY to "TH", java.time.DayOfWeek.FRIDAY to "FR", java.time.DayOfWeek.SATURDAY to "SA", java.time.DayOfWeek.SUNDAY to "SU")
        val byDay = if (weekdays.isEmpty()) "" else ";BYDAY=" + weekdays.sortedBy { it.value }.joinToString(",") { requireNotNull(dayNames[it]) }
        val untilValue = until?.let { if (event.allDay) it.format(DateTimeFormatter.BASIC_ISO_DATE) else format.format(it.plusDays(1).atStartOfDay(zone).toInstant().minusSeconds(1)) }
        val rule = "FREQ=$frequency;INTERVAL=$interval$byDay" + (count?.let { ";COUNT=$it" } ?: untilValue?.let { ";UNTIL=$it" } ?: "")
        org.dmfs.rfc5545.recur.RecurrenceRule(rule, org.dmfs.rfc5545.recur.RecurrenceRule.RfcMode.RFC5545_STRICT)
        val lines = raw.replace("\r\n", "\n").split('\n').fold(mutableListOf<String>()) { out, line ->
            if ((line.startsWith(' ') || line.startsWith('\t')) && out.isNotEmpty()) out[out.lastIndex] += line.substring(1) else out.add(line)
            out
        }
        require(lines.count { it.equals("BEGIN:VEVENT", true) } == 1)
        require(lines.none { it.substringBefore(':').substringBefore(';').uppercase() in setOf("RRULE", "RDATE", "EXDATE", "RECURRENCE-ID", "ATTENDEE", "ORGANIZER") })
        val end = lines.indexOfFirst { it.equals("END:VEVENT", true) }
        require(end >= 0)
        lines.add(end, "RRULE:$rule")
        return serialize(lines)
    }
    fun createTimedEvent(title: String, start: LocalDateTime, zone: ZoneId, endLocal: LocalDateTime = start.plusHours(1)): Pair<String, String> {
        require(title.isNotBlank() && !title.contains('\r'))
        val offsets = zone.rules.getValidOffsets(start)
        require(offsets.size == 1) { "Selected local time is ambiguous or does not exist in the current time zone" }
        val begin = start.atOffset(offsets.single()).toInstant()
        val endOffsets = zone.rules.getValidOffsets(endLocal)
        require(endOffsets.size == 1) { "Selected end time is ambiguous or does not exist in the current time zone" }
        val end = endLocal.atOffset(endOffsets.single()).toInstant()
        require(end.isAfter(begin)) { "End must be after start" }
        val id = UUID.randomUUID().toString()
        val lines = listOf("BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//CalDavTask//Android//EN", "BEGIN:VEVENT", "UID:$id", "DTSTAMP:${format.format(Instant.now())}", "SUMMARY:${escape(title)}", "DTSTART:${format.format(begin)}", "DTEND:${format.format(end)}", "END:VEVENT", "END:VCALENDAR")
        return id to serialize(lines)
    }
    fun updateAllDayEvent(raw: String, title: String, start: String, end: String, allowOrganizerOnly: Boolean = false): String {
        require(title.isNotBlank() && !title.contains('\r'))
        val startDate = LocalDate.parse(start, DateTimeFormatter.BASIC_ISO_DATE)
        val endDate = LocalDate.parse(end, DateTimeFormatter.BASIC_ISO_DATE)
        require(endDate.isAfter(startDate))
        val lines = raw.replace("\r\n", "\n").split('\n').fold(mutableListOf<String>()) { out, line ->
            if ((line.startsWith(' ') || line.startsWith('\t')) && out.isNotEmpty()) out[out.lastIndex] += line.substring(1) else out.add(line)
            out
        }
        val event = requireNotNull(EventReader.read(raw))
        require(event.allDay && event.end != null && lines.count { it.equals("BEGIN:VEVENT", true) } == 1)
        val unsafe = mutableSetOf("RRULE", "RDATE", "EXDATE", "RECURRENCE-ID", "ATTENDEE", "DURATION"); if (!allowOrganizerOnly) unsafe.add("ORGANIZER")
        require(!hasUnsafe(lines, "VEVENT", unsafe)) { "Recurring or shared events cannot be edited safely" }
        val out = mutableListOf<String>()
        var inside = false
        var nested = 0
        for (line in lines) {
            if (line.equals("BEGIN:VEVENT", true)) { inside = true; out.add(line); continue }
            if (line.equals("END:VEVENT", true)) {
                out.add("SUMMARY:${escape(title)}"); out.add("DTSTART;VALUE=DATE:$start"); out.add("DTEND;VALUE=DATE:$end")
                out.add(line); inside = false; continue
            }
            if (inside && line.startsWith("BEGIN:", true)) nested++
            if (inside && line.startsWith("END:", true)) nested--
            val property = line.substringBefore(':').substringBefore(';').uppercase()
            if (!(inside && nested == 0 && property in setOf("SUMMARY", "DTSTART", "DTEND"))) out.add(line)
        }
        return serialize(out)
    }
    fun updateUtcEvent(raw: String, title: String, start: LocalDateTime, zone: ZoneId, allowOrganizerOnly: Boolean = false, endLocal: LocalDateTime? = null): String {
        require(title.isNotBlank() && !title.contains('\r'))
        val event = requireNotNull(EventReader.read(raw))
        require(!event.allDay && event.start?.matches(Regex("\\d{8}T\\d{6}Z")) == true && event.end?.matches(Regex("\\d{8}T\\d{6}Z")) == true) { "Only UTC events with an end time are editable" }
        val lines = raw.replace("\r\n", "\n").split('\n').fold(mutableListOf<String>()) { out, line ->
            if ((line.startsWith(' ') || line.startsWith('\t')) && out.isNotEmpty()) out[out.lastIndex] += line.substring(1) else out.add(line)
            out
        }
        require(lines.count { it.equals("BEGIN:VEVENT", true) } == 1)
        val unsafe = mutableSetOf("RRULE", "RDATE", "EXDATE", "RECURRENCE-ID", "ATTENDEE", "DURATION"); if (!allowOrganizerOnly) unsafe.add("ORGANIZER")
        require(!hasUnsafe(lines, "VEVENT", unsafe)) { "Recurring or shared events cannot be edited safely" }
        val oldStart = Instant.from(format.parse(event.start))
        val oldEnd = Instant.from(format.parse(event.end))
        val duration = java.time.Duration.between(oldStart, oldEnd)
        require(!duration.isNegative && !duration.isZero)
        val offsets = zone.rules.getValidOffsets(start)
        require(offsets.size == 1) { "Selected local time is ambiguous or does not exist" }
        val newStart = start.atOffset(offsets.single()).toInstant()
        val newEnd = if (endLocal == null) newStart.plus(duration) else {
            val endOffsets = zone.rules.getValidOffsets(endLocal)
            require(endOffsets.size == 1) { "Selected end time is ambiguous or does not exist" }
            endLocal.atOffset(endOffsets.single()).toInstant().also { require(it.isAfter(newStart)) { "End must be after start" } }
        }
        val out = mutableListOf<String>(); var inside = false; var nested = 0
        for (line in lines) {
            if (line.equals("BEGIN:VEVENT", true)) { inside = true; out.add(line); continue }
            if (line.equals("END:VEVENT", true)) {
                out.add("SUMMARY:${escape(title)}"); out.add("DTSTART:${format.format(newStart)}"); out.add("DTEND:${format.format(newEnd)}")
                out.add(line); inside = false; continue
            }
            if (inside && line.startsWith("BEGIN:", true)) nested++
            if (inside && line.startsWith("END:", true)) nested--
            val name = line.substringBefore(':').substringBefore(';').uppercase()
            if (!(inside && nested == 0 && name in setOf("SUMMARY", "DTSTART", "DTEND"))) out.add(line)
        }
        return serialize(out)
    }
    fun create(type: String, title: String, date: String, endDate: String = ""): Pair<String, String> {
        require(type == "VTODO" || type == "VEVENT")
        require(title.isNotBlank() && !title.contains('\r'))
        require(date.isEmpty() || date.matches(Regex("\\d{8}")))
        require(endDate.isEmpty() || endDate.matches(Regex("\\d{8}")))
        if (date.isNotEmpty()) LocalDate.parse(date, DateTimeFormatter.BASIC_ISO_DATE)
        if (type == "VEVENT") {
            require(date.isNotEmpty() && endDate.isNotEmpty())
            require(LocalDate.parse(endDate, DateTimeFormatter.BASIC_ISO_DATE).isAfter(LocalDate.parse(date, DateTimeFormatter.BASIC_ISO_DATE)))
        }
        val id = UUID.randomUUID().toString()
        val due = if (date.isEmpty()) "" else if (type == "VTODO") "DUE;VALUE=DATE:$date\r\n" else "DTSTART;VALUE=DATE:$date\r\nDTEND;VALUE=DATE:$endDate\r\n"
        val raw = "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//CalDavTask//Android//EN\r\nBEGIN:$type\r\nUID:$id\r\nDTSTAMP:${format.format(Instant.now())}\r\nSUMMARY:${escape(title)}\r\n$due${if (type == "VTODO") "STATUS:NEEDS-ACTION\r\n" else ""}END:$type\r\nEND:VCALENDAR\r\n"
        return id to serialize(raw.split("\r\n"))
    }

    /** Changes properties only for simple, non-recurring VTODO resources. */
    fun updateTask(raw: String, title: String, date: String, completed: Boolean): String {
        require(title.isNotBlank() && !title.contains('\r'))
        require(date.isEmpty() || date.matches(Regex("\\d{8}")))
        if (date.isNotEmpty()) LocalDate.parse(date, DateTimeFormatter.BASIC_ISO_DATE)
        val lines = raw.replace("\r\n", "\n").split('\n').fold(mutableListOf<String>()) { out, line ->
            if ((line.startsWith(' ') || line.startsWith('\t')) && out.isNotEmpty()) out[out.lastIndex] += line.substring(1) else out.add(line)
            out
        }
        require(lines.count { it.equals("BEGIN:VTODO", true) } == 1 && !hasUnsafe(lines, "VTODO", setOf("RRULE", "RDATE", "EXDATE", "RECURRENCE-ID", "ATTENDEE", "ORGANIZER"))) { "Recurring or shared tasks cannot be edited safely" }
        val originalStatus = VTodoReader.read(raw).single().status
        val completionChanged = (originalStatus == "COMPLETED") != completed
        val out = mutableListOf<String>()
        var inside = false
        var nested = 0
        for (line in lines) {
            if (line.equals("BEGIN:VTODO", true)) { inside = true; out.add(line); continue }
            if (line.equals("END:VTODO", true)) {
                out.add("SUMMARY:${escape(title)}")
                if (date.isNotEmpty()) out.add("DUE;VALUE=DATE:$date")
                if (completionChanged) {
                    out.add("STATUS:${if (completed) "COMPLETED" else "NEEDS-ACTION"}")
                    if (completed) { out.add("COMPLETED:${format.format(Instant.now())}"); out.add("PERCENT-COMPLETE:100") }
                }
                out.add(line); inside = false; continue
            }
            if (inside && line.startsWith("BEGIN:", true)) nested++
            if (inside && line.startsWith("END:", true)) nested--
            val property = line.substringBefore(':').substringBefore(';').uppercase()
            if (!(inside && nested == 0 && (property in setOf("SUMMARY", "DUE") || (completionChanged && property in setOf("STATUS", "COMPLETED", "PERCENT-COMPLETE"))))) out.add(line)
        }
        return serialize(out)
    }
}
