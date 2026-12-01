package ru.caldavtask.protocol

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

class AllDayRecurrenceTest {
    private fun event(rule: String) = "BEGIN:VCALENDAR\r\nBEGIN:VEVENT\r\nUID:1\r\nDTSTART;VALUE=DATE:20260131\r\n$rule\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n"
    @Test fun monthly31SkipsShortMonths() {
        val result = AllDayRecurrence.occurrences(event("RRULE:FREQ=MONTHLY;COUNT=3"), LocalDate.of(2026, 1, 1), LocalDate.of(2026, 7, 1))
        assertEquals(listOf(LocalDate.of(2026, 1, 31), LocalDate.of(2026, 3, 31), LocalDate.of(2026, 5, 31)), result)
    }
    @Test fun dateExceptionsAndAdditionsAreApplied() {
        val raw = event("RRULE:FREQ=DAILY;COUNT=3\r\nEXDATE;VALUE=DATE:20260201\r\nRDATE;VALUE=DATE:20260205")
        val result = AllDayRecurrence.occurrences(raw, LocalDate.of(2026, 1, 31), LocalDate.of(2026, 2, 7))
        assertEquals(listOf(LocalDate.of(2026, 1, 31), LocalDate.of(2026, 2, 2), LocalDate.of(2026, 2, 5)), result)
    }
    @Test fun multipleInstancesAreNotMisrepresented() {
        assertThrows(IllegalArgumentException::class.java) { AllDayRecurrence.occurrences(event("RRULE:FREQ=DAILY") + event(""), LocalDate.of(2026, 1, 1), LocalDate.of(2026, 2, 1)) }
    }
    @Test fun leapDayOccursOnlyInLeapYears() {
        val raw = "BEGIN:VCALENDAR\r\nBEGIN:VEVENT\r\nUID:2\r\nDTSTART;VALUE=DATE:20240229\r\nRRULE:FREQ=YEARLY;COUNT=3\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n"
        assertEquals(listOf(LocalDate.of(2024, 2, 29), LocalDate.of(2028, 2, 29), LocalDate.of(2032, 2, 29)), AllDayRecurrence.occurrences(raw, LocalDate.of(2024, 1, 1), LocalDate.of(2033, 1, 1)))
    }
    @Test fun detachedInstanceIsNotSilentlyIgnored() {
        val raw = event("RECURRENCE-ID;VALUE=DATE:20260131\r\nRRULE:FREQ=DAILY")
        assertThrows(IllegalArgumentException::class.java) { AllDayRecurrence.occurrences(raw, LocalDate.of(2026, 1, 1), LocalDate.of(2026, 2, 1)) }
    }
    @Test fun createdSeriesExpandsAndRejectsInvalidParameters() {
        val raw = ICalendarWriter.create("VEVENT", "Test", "20260101", "20260102").second
        val series = ICalendarWriter.addRecurrence(raw, "WEEKLY", 2, 3)
        val dates = AllDayRecurrence.occurrences(series, LocalDate.of(2026, 1, 1), LocalDate.of(2026, 3, 1))
        assertEquals(listOf(LocalDate.of(2026, 1, 1), LocalDate.of(2026, 1, 15), LocalDate.of(2026, 1, 29)), dates)
        assertThrows(IllegalArgumentException::class.java) { ICalendarWriter.addRecurrence(raw, "DAILY", 0, null) }
        assertThrows(IllegalArgumentException::class.java) { ICalendarWriter.addRecurrence(series, "DAILY", 1, null) }
    }
    @Test fun expandsYandexNormalizedWeeklyRule() {
        val raw = "BEGIN:VCALENDAR\r\nBEGIN:VEVENT\r\nUID:1\r\nDTSTART;VALUE=DATE:20300101\r\nRRULE:FREQ=WEEKLY;BYDAY=TU;UNTIL=20300129;INTERVAL=2\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n"
        assertEquals(listOf(LocalDate.of(2030, 1, 1), LocalDate.of(2030, 1, 15), LocalDate.of(2030, 1, 29)), AllDayRecurrence.occurrences(raw, LocalDate.of(2030, 1, 1), LocalDate.of(2030, 2, 1)))
    }
    @Test fun weeklyDaysAndInclusiveEndDate() {
        val raw = ICalendarWriter.create("VEVENT", "Test", "20300107", "20300108").second
        val series = ICalendarWriter.addRecurrence(raw, "WEEKLY", 1, null, LocalDate.of(2030, 1, 16), setOf(java.time.DayOfWeek.MONDAY, java.time.DayOfWeek.WEDNESDAY), java.time.ZoneId.of("Europe/Moscow"))
        assertEquals(listOf(LocalDate.of(2030, 1, 7), LocalDate.of(2030, 1, 9), LocalDate.of(2030, 1, 14), LocalDate.of(2030, 1, 16)), AllDayRecurrence.occurrences(series, LocalDate.of(2030, 1, 1), LocalDate.of(2030, 2, 1)))
        assertThrows(IllegalArgumentException::class.java) { ICalendarWriter.addRecurrence(raw, "DAILY", 1, 3, LocalDate.of(2030, 1, 20)) }
    }
    @Test fun timedUntilUsesUtcAndLocalEndOfDay() {
        val zone = java.time.ZoneId.of("Europe/Moscow")
        val raw = ICalendarWriter.createTimedEvent("Test", java.time.LocalDateTime.of(2030, 1, 1, 10, 0), zone).second
        val series = ICalendarWriter.addRecurrence(raw, "DAILY", 1, null, LocalDate.of(2030, 1, 2), zone = zone)
        assertTrue(series.contains("UNTIL=20300102T205959Z"))
    }
    @Test fun excludingOneOccurrencePreservesSeries() {
        val raw = ICalendarWriter.addRecurrence(ICalendarWriter.create("VEVENT", "Test", "20300101", "20300102").second, "DAILY", 1, 3)
        val edited = ICalendarWriter.excludeAllDayOccurrence(raw, LocalDate.of(2030, 1, 2))
        assertTrue(edited.contains("RRULE:FREQ=DAILY;INTERVAL=1;COUNT=3"))
        assertEquals(listOf(LocalDate.of(2030, 1, 1), LocalDate.of(2030, 1, 3)), AllDayRecurrence.occurrences(edited, LocalDate.of(2030, 1, 1), LocalDate.of(2030, 1, 5)))
        assertThrows(IllegalArgumentException::class.java) { ICalendarWriter.excludeAllDayOccurrence(edited, LocalDate.of(2030, 1, 2)) }
    }
}
