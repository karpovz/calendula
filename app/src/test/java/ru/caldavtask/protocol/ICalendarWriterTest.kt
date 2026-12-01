package ru.caldavtask.protocol

import org.junit.Assert.*
import org.junit.Test

class ICalendarWriterTest {
    @Test fun updatePreservesUnknownPropertiesAndAlarm() {
        val raw = "BEGIN:VCALENDAR\r\nBEGIN:VTODO\r\nUID:one\r\nSUMMARY:old\r\nX-CUSTOM:keep\r\nBEGIN:VALARM\r\nSUMMARY:alarm\r\nEND:VALARM\r\nEND:VTODO\r\nEND:VCALENDAR\r\n"
        val updated = ICalendarWriter.updateTask(raw, "new", "20261201", true)
        assertTrue(updated.contains("X-CUSTOM:keep"))
        assertTrue(updated.contains("SUMMARY:alarm"))
        assertTrue(updated.contains("STATUS:COMPLETED"))
        assertEquals("new", VTodoReader.read(updated).single().summary)
    }
    @Test fun recurringTaskCannotBeRewritten() {
        val raw = "BEGIN:VCALENDAR\r\nBEGIN:VTODO\r\nUID:x\r\nRRULE:FREQ=DAILY\r\nEND:VTODO\r\nEND:VCALENDAR\r\n"
        assertThrows(IllegalArgumentException::class.java) { ICalendarWriter.updateTask(raw, "x", "", false) }
    }
    @Test fun datesAreValidatedAndAllDayEndIsExclusive() {
        assertThrows(java.time.format.DateTimeParseException::class.java) { ICalendarWriter.create("VTODO", "bad", "20260230") }
        assertThrows(IllegalArgumentException::class.java) { ICalendarWriter.create("VEVENT", "bad", "20261201", "20261201") }
        val body = ICalendarWriter.create("VEVENT", "whole day", "20261201", "20261202").second
        assertTrue(body.contains("DTSTART;VALUE=DATE:20261201\r\n"))
        assertTrue(body.contains("DTEND;VALUE=DATE:20261202\r\n"))
    }
    @Test fun longUnicodeTextIsFoldedByOctetsAndRoundTrips() {
        val title = "Задача".repeat(25)
        val body = ICalendarWriter.create("VTODO", title, "").second
        assertTrue(body.split("\r\n").all { it.toByteArray(Charsets.UTF_8).size <= 75 })
        assertEquals(title, VTodoReader.read(body).single().summary)
    }
    @Test fun renamingKeepsExistingCompletionTime() {
        val raw = "BEGIN:VCALENDAR\r\nBEGIN:VTODO\r\nUID:one\r\nSUMMARY:old\r\nSTATUS:COMPLETED\r\nCOMPLETED:20260102T120000Z\r\nPERCENT-COMPLETE:100\r\nEND:VTODO\r\nEND:VCALENDAR\r\n"
        val updated = ICalendarWriter.updateTask(raw, "new", "", true)
        assertTrue(updated.contains("COMPLETED:20260102T120000Z"))
    }
    @Test fun allDayEventMovePreservesUnknownPropertiesAndAlarm() {
        val original = "BEGIN:VCALENDAR\r\nBEGIN:VEVENT\r\nUID:1\r\nSUMMARY:Old\r\nDTSTART;VALUE=DATE:20260101\r\nDTEND;VALUE=DATE:20260103\r\nX-FOO:bar\r\nBEGIN:VALARM\r\nSUMMARY:alarm\r\nEND:VALARM\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n"
        val result = ICalendarWriter.updateAllDayEvent(original, "New", "20260104", "20260106")
        assertTrue(result.contains("X-FOO:bar"))
        assertTrue(result.contains("SUMMARY:alarm"))
        assertEquals(EventSummary("New", "20260104", "20260106", true), EventReader.read(result))
    }
    @Test fun eventUpdateRejectsSeriesAndInvitations() {
        val raw = "BEGIN:VCALENDAR\r\nBEGIN:VEVENT\r\nDTSTART;VALUE=DATE:20260101\r\nDTEND;VALUE=DATE:20260102\r\nRRULE:FREQ=DAILY\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n"
        assertThrows(IllegalArgumentException::class.java) { ICalendarWriter.updateAllDayEvent(raw, "new", "20260102", "20260103") }
    }
    @Test fun timedEventConvertsLocalTimeToUtc() {
        val start = java.time.LocalDateTime.of(2030, 1, 1, 10, 0)
        val body = ICalendarWriter.createTimedEvent("Meeting", start, java.time.ZoneId.of("Europe/Moscow")).second
        assertTrue(body.contains("DTSTART:20300101T070000Z"))
        assertTrue(body.contains("DTEND:20300101T080000Z"))
    }
    @Test fun timedEventRejectsNonexistentOrAmbiguousLocalTime() {
        val zone = java.time.ZoneId.of("Europe/Berlin")
        assertThrows(IllegalArgumentException::class.java) { ICalendarWriter.createTimedEvent("Gap", java.time.LocalDateTime.of(2026, 3, 29, 2, 30), zone) }
        assertThrows(IllegalArgumentException::class.java) { ICalendarWriter.createTimedEvent("Overlap", java.time.LocalDateTime.of(2026, 10, 25, 2, 30), zone) }
    }
    @Test fun deletionRejectsSchedulingData() {
        assertFalse(ICalendarWriter.canDeleteWithoutScheduling("BEGIN:VEVENT\r\nORGANIZER:mailto:a@example.com\r\nEND:VEVENT\r\n"))
        assertFalse(ICalendarWriter.canDeleteWithoutScheduling("BEGIN:VEVENT\r\nATTENDEE;ROLE=REQ-PARTICIPANT:mailto:a@example.com\r\nEND:VEVENT\r\n"))
        assertTrue(ICalendarWriter.canDeleteWithoutScheduling("BEGIN:VEVENT\r\nSUMMARY:personal\r\nEND:VEVENT\r\n"))
    }
    @Test fun movingTimedEventPreservesDurationAndUnknownFields() {
        val raw = "BEGIN:VCALENDAR\r\nBEGIN:VEVENT\r\nUID:1\r\nSUMMARY:old\r\nDTSTART:20300101T070000Z\r\nDTEND:20300101T083000Z\r\nX-FOO:bar\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n"
        val result = ICalendarWriter.updateUtcEvent(raw, "new", java.time.LocalDateTime.of(2030, 1, 2, 10, 0), java.time.ZoneId.of("Europe/Moscow"))
        assertTrue(result.contains("DTSTART:20300102T070000Z"))
        assertTrue(result.contains("DTEND:20300102T083000Z"))
        assertTrue(result.contains("X-FOO:bar"))
    }
    @Test fun timedEventSupportsExplicitEndAndRejectsInvalidRanges() {
        val zone = java.time.ZoneId.of("Europe/Moscow")
        val start = java.time.LocalDateTime.of(2030, 1, 1, 10, 0)
        val raw = ICalendarWriter.createTimedEvent("Test", start, zone, start.plusMinutes(90)).second
        assertTrue(raw.contains("DTEND:20300101T083000Z"))
        val updated = ICalendarWriter.updateUtcEvent(raw, "Test", start, zone, endLocal = start.plusMinutes(120))
        assertTrue(updated.contains("DTEND:20300101T090000Z"))
        assertThrows(IllegalArgumentException::class.java) { ICalendarWriter.createTimedEvent("Test", start, zone, start.minusMinutes(1)) }
    }
    @Test fun timezoneRulesAreNotMistakenForEventRecurrence() {
        val raw = "BEGIN:VCALENDAR\r\nBEGIN:VTIMEZONE\r\nTZID:Europe/Moscow\r\nBEGIN:STANDARD\r\nRRULE:FREQ=YEARLY;BYMONTH=10\r\nEND:STANDARD\r\nEND:VTIMEZONE\r\nBEGIN:VEVENT\r\nUID:1\r\nSUMMARY:old\r\nDTSTART;VALUE=DATE:20300101\r\nDTEND;VALUE=DATE:20300102\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n"
        assertFalse(requireNotNull(EventReader.read(raw)).recurring)
        val updated = ICalendarWriter.updateAllDayEvent(raw, "new", "20300102", "20300103")
        assertTrue(updated.contains("RRULE:FREQ=YEARLY;BYMONTH=10"))
        assertEquals("new", EventReader.read(updated)?.title)
    }
    @Test fun eventDetailsRoundTripAndPreserveOtherFields() {
        val raw = ICalendarWriter.create("VEVENT", "Event", "20300101", "20300102").second.replace("END:VEVENT", "X-KEEP:yes\r\nEND:VEVENT")
        val updated = ICalendarWriter.updateEventDetails(raw, "line one\nline two", "A, B", "https://example.com/a?b=c")
        val event = requireNotNull(EventReader.read(updated))
        assertEquals("line one\nline two", event.description)
        assertEquals("A, B", event.location)
        assertEquals("https://example.com/a?b=c", event.url)
        assertTrue(updated.contains("X-KEEP:yes"))
        assertThrows(IllegalArgumentException::class.java) { ICalendarWriter.updateEventDetails(updated, "", "", "https://example.com\nATTENDEE:bad") }
    }
    @Test fun renamingSeriesPreservesRulesAndExceptions() {
        val raw = "BEGIN:VCALENDAR\r\nBEGIN:VEVENT\r\nUID:series\r\nSUMMARY:Old\r\nDTSTART;VALUE=DATE:20300101\r\nDTEND;VALUE=DATE:20300102\r\nRRULE:FREQ=DAILY;COUNT=4\r\nEXDATE;VALUE=DATE:20300102\r\nBEGIN:VALARM\r\nACTION:DISPLAY\r\nTRIGGER:-PT15M\r\nDESCRIPTION:Old alarm\r\nEND:VALARM\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n"
        val result = ICalendarWriter.renameSeries(raw, "New")
        assertTrue(result.contains("SUMMARY:New"))
        assertTrue(result.contains("RRULE:FREQ=DAILY;COUNT=4"))
        assertTrue(result.contains("EXDATE;VALUE=DATE:20300102"))
        assertTrue(result.contains("DESCRIPTION:Old alarm"))
        assertThrows(IllegalArgumentException::class.java) { ICalendarWriter.renameSeries(raw.replace("UID:series", "UID:series\r\nATTENDEE:mailto:test@example.org"), "New") }
    }
    @Test fun yandexOrganizerWithoutAttendeesCanBePreserved() {
        val raw = "BEGIN:VCALENDAR\r\nBEGIN:VEVENT\r\nUID:1\r\nSUMMARY:Old\r\nDTSTART;VALUE=DATE:20300101\r\nDTEND;VALUE=DATE:20300102\r\nRRULE:FREQ=DAILY;COUNT=3\r\nORGANIZER:mailto:owner@example.org\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n"
        assertThrows(IllegalArgumentException::class.java) { ICalendarWriter.renameSeries(raw, "New") }
        val changed = ICalendarWriter.renameSeries(raw, "New", allowOrganizerOnly = true)
        assertTrue(changed.contains("ORGANIZER:mailto:owner@example.org"))
        assertTrue(ICalendarWriter.excludeAllDayOccurrence(raw, java.time.LocalDate.of(2030, 1, 2), allowOrganizerOnly = true).contains("EXDATE;VALUE=DATE:20300102"))
        val shared = raw.replace("ORGANIZER:", "ATTENDEE:mailto:guest@example.org\r\nORGANIZER:")
        assertThrows(IllegalArgumentException::class.java) { ICalendarWriter.renameSeries(shared, "New", allowOrganizerOnly = true) }
        assertFalse(ICalendarWriter.canDeleteWithoutScheduling(shared, allowOrganizerOnly = true))
    }
}
