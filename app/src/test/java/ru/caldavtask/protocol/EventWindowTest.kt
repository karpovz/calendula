package ru.caldavtask.protocol

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class EventWindowTest {
    private val zone = ZoneId.of("Europe/Moscow")
    @Test fun multiDayEventsOverlapAndEndIsExclusive() {
        val raw = ICalendarWriter.create("VEVENT", "Test", "20300101", "20300103").second
        assertEquals(true, EventWindow.overlaps(raw, LocalDate.of(2030, 1, 2), LocalDate.of(2030, 1, 3), zone))
        assertEquals(false, EventWindow.overlaps(raw, LocalDate.of(2030, 1, 3), LocalDate.of(2030, 1, 4), zone))
    }
    @Test fun recurrenceExclusionChangesWindowResult() {
        val raw = ICalendarWriter.addRecurrence(ICalendarWriter.create("VEVENT", "Test", "20300101", "20300102").second, "DAILY", 1, 3)
        val excluded = ICalendarWriter.excludeAllDayOccurrence(raw, LocalDate.of(2030, 1, 2))
        assertEquals(false, EventWindow.overlaps(excluded, LocalDate.of(2030, 1, 2), LocalDate.of(2030, 1, 3), zone))
        assertEquals(true, EventWindow.overlaps(excluded, LocalDate.of(2030, 1, 3), LocalDate.of(2030, 1, 4), zone))
    }
    @Test fun utcEventUsesLocalCalendarDate() {
        val raw = ICalendarWriter.createTimedEvent("Test", java.time.LocalDateTime.of(2030, 1, 2, 1, 0), zone).second
        assertEquals(true, EventWindow.overlaps(raw, LocalDate.of(2030, 1, 2), LocalDate.of(2030, 1, 3), zone))
        assertEquals(false, EventWindow.overlaps(raw, LocalDate.of(2030, 1, 1), LocalDate.of(2030, 1, 2), zone))
    }
}
