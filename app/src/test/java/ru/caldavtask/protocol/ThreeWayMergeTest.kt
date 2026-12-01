package ru.caldavtask.protocol

import org.junit.Assert.*
import org.junit.Test

class ThreeWayMergeTest {
    private val base = "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VEVENT\r\nUID:1\r\nSUMMARY:old\r\nLOCATION:here\r\nDTSTART:20300101T100000Z\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n"
    @Test fun independentChangesAreCombined() {
        val local = base.replace("SUMMARY:old", "SUMMARY:new")
        val remote = base.replace("LOCATION:here", "LOCATION:there")
        val merged = requireNotNull(ThreeWayMerge.merge(base, local, remote))
        assertTrue(merged.contains("SUMMARY:new\r\n"))
        assertTrue(merged.contains("LOCATION:there\r\n"))
    }
    @Test fun concurrentChangeToSamePropertyRequiresDecision() {
        assertNull(ThreeWayMerge.merge(base, base.replace("SUMMARY:old", "SUMMARY:mine"), base.replace("SUMMARY:old", "SUMMARY:theirs")))
    }
    @Test fun scheduleAndSeriesChangesAreNeverMergedAutomatically() {
        assertNull(ThreeWayMerge.merge(base, base.replace("DTSTART:20300101", "DTSTART:20300102"), base.replace("LOCATION:here", "LOCATION:there")))
        assertNull(ThreeWayMerge.merge(base, base.replace("SUMMARY:old", "SUMMARY:new"), base.replace("DTSTART:20300101", "DTSTART:20300102")))
        val recurring = base.replace("DTSTART:", "RRULE:FREQ=DAILY\r\nDTSTART:")
        assertNull(ThreeWayMerge.merge(recurring, recurring.replace("SUMMARY:old", "SUMMARY:new"), recurring))
    }
    @Test fun differentUidNeverMerged() {
        assertNull(ThreeWayMerge.merge(base, base.replace("SUMMARY:old", "SUMMARY:new"), base.replace("UID:1", "UID:2")))
    }
}
