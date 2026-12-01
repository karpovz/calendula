package ru.caldavtask.protocol

import org.junit.Assert.*
import org.junit.Test

class MoveVerificationTest {
    private val source = "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VEVENT\r\nUID:1\r\nSUMMARY:Test\r\nCATEGORIES:Old\r\nX-CUSTOM:keep\r\nDTSTART;VALUE=DATE:20300101\r\nDTEND;VALUE=DATE:20300102\r\nBEGIN:VALARM\r\nACTION:DISPLAY\r\nTRIGGER:-PT15M\r\nEND:VALARM\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n"
    @Test fun acceptsOnlyKnownYandexCalendarCategoryChange() {
        val target = source.replace("CATEGORIES:Old", "CATEGORIES:New")
        assertTrue(MoveVerification.preserves(source, target, "Old", "New", true))
        assertFalse(MoveVerification.preserves(source, target, "Old", "New", false))
    }
    @Test fun missingUnknownFieldsOrAlarmsPreventDeletion() {
        val target = source.replace("CATEGORIES:Old", "CATEGORIES:New").replace("X-CUSTOM:keep\r\n", "")
        assertFalse(MoveVerification.preserves(source, target, "Old", "New", true))
        assertFalse(MoveVerification.preserves(source, source.replace("TRIGGER:-PT15M", "TRIGGER:-PT10M"), "Old", "Old", true))
    }
    @Test fun sharedOrAmbiguousEventsAreRejected() {
        val shared = source.replace("UID:1", "UID:1\r\nATTENDEE:mailto:test@example.org")
        assertFalse(MoveVerification.preserves(shared, shared, "Old", "Old", true))
        assertFalse(MoveVerification.preserves(source, source.replace("UID:1", "UID:2"), "Old", "Old", true))
    }
}
