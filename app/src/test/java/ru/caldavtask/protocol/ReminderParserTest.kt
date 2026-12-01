package ru.caldavtask.protocol

import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class ReminderParserTest {
    private val zone = ZoneId.of("Europe/Moscow")
    private val event = "BEGIN:VCALENDAR\r\nBEGIN:VEVENT\r\nUID:1\r\nSUMMARY:Test\r\nDTSTART:20300101T100000Z\r\nBEGIN:VALARM\r\nACTION:DISPLAY\r\nTRIGGER:-PT15M\r\nEND:VALARM\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n"
    @Test fun parsesDisplayReminderRelativeToStart() {
        assertEquals(Instant.parse("2030-01-01T09:45:00Z"), ReminderParser.parse(event, zone).single().at)
    }
    @Test fun ignoresRecurringEventsUntilSeriesSchedulingExists() {
        assertTrue(ReminderParser.parse(event.replace("DTSTART:", "RRULE:FREQ=DAILY\r\nDTSTART:"), zone).isEmpty())
    }
    @Test fun ignoresUnsupportedActionsAndEndTriggers() {
        assertTrue(ReminderParser.parse(event.replace("ACTION:DISPLAY", "ACTION:EMAIL"), zone).isEmpty())
        assertTrue(ReminderParser.parse(event.replace("TRIGGER:", "TRIGGER;RELATED=END:"), zone).isEmpty())
    }
    @Test fun writerCreatesAlarmThatParserCanSchedule() {
        val raw = ICalendarWriter.createTimedEvent("Meeting", java.time.LocalDateTime.of(2030, 1, 1, 13, 0), zone).second
        val withAlarm = ICalendarWriter.addDisplayReminder(raw, 15)
        assertEquals(Instant.parse("2030-01-01T09:45:00Z"), ReminderParser.parse(withAlarm, zone).single().at)
    }
    @Test fun taskDueReminderIsCancelledWhenTaskCompleted() {
        val task = "BEGIN:VCALENDAR\r\nBEGIN:VTODO\r\nUID:1\r\nSUMMARY:Task\r\nDUE:20300101T100000Z\r\nSTATUS:NEEDS-ACTION\r\nBEGIN:VALARM\r\nACTION:DISPLAY\r\nTRIGGER;RELATED=END:-PT15M\r\nEND:VALARM\r\nEND:VTODO\r\nEND:VCALENDAR\r\n"
        assertEquals(Instant.parse("2030-01-01T09:45:00Z"), ReminderParser.parse(task, zone).single().at)
        assertTrue(ReminderParser.parse(task.replace("NEEDS-ACTION", "COMPLETED"), zone).isEmpty())
    }
    @Test fun writerCreatesTaskDueReminder() {
        val task = ICalendarWriter.create("VTODO", "Task", "20300101").second
        val reminder = ICalendarWriter.addTaskReminder(task, 15)
        assertEquals(Instant.parse("2029-12-31T20:45:00Z"), ReminderParser.parse(reminder, zone).single().at)
        assertTrue(ReminderParser.parse(ICalendarWriter.updateTask(reminder, "Task", "20300101", true), zone).isEmpty())
        assertThrows(IllegalArgumentException::class.java) { ICalendarWriter.addTaskReminder(ICalendarWriter.create("VTODO", "No deadline", "").second, 15) }
    }
    @Test fun phoneTaskReminderSurvivesServerRemovingValarm() {
        val task = ICalendarWriter.create("VTODO", "Task", "20300101").second
        assertEquals(Instant.parse("2029-12-31T20:45:00Z"), ReminderParser.localTaskReminder(task, 15, zone)?.at)
        assertNull(ReminderParser.localTaskReminder(ICalendarWriter.updateTask(task, "Task", "20300101", true), 15, zone))
    }
    @Test fun eventCanRemindRelativeToEnd() {
        val input = event.replace("BEGIN:VALARM", "DTEND:20300101T110000Z\r\nBEGIN:VALARM").replace("TRIGGER:", "TRIGGER;RELATED=END:")
        assertEquals(Instant.parse("2030-01-01T10:45:00Z"), ReminderParser.parse(input, zone).single().at)
    }
    @Test fun allDaySeriesProducesSeparateAlarmsAndSkipsExcludedDate() {
        val raw = ICalendarWriter.create("VEVENT", "Series", "20300101", "20300102").second
        val alarm = ICalendarWriter.addDisplayReminder(raw, 15)
        val series = ICalendarWriter.addRecurrence(alarm, "DAILY", 1, 3)
        val edited = ICalendarWriter.excludeAllDayOccurrence(series, java.time.LocalDate.of(2030, 1, 2))
        val reminders = ReminderParser.parse(edited, zone, Instant.parse("2029-12-30T00:00:00Z"))
        assertEquals(listOf(Instant.parse("2029-12-31T20:45:00Z"), Instant.parse("2030-01-02T20:45:00Z")), reminders.map { it.at })
        assertEquals(listOf("2030-01-01", "2030-01-03"), reminders.map { it.occurrence })
    }
}
