package ru.caldavtask.protocol

import org.junit.Assert.*
import org.junit.Test

class VTodoReaderTest {
    @Test fun parsesFoldedTaskAndIgnoresAlarmProperties() {
        val raw = "BEGIN:VCALENDAR\r\nBEGIN:VTODO\r\nUID:42\r\nSUMMARY:First\\,\r\n second\r\nDUE;VALUE=DATE:20261215\r\nSTATUS:NEEDS-ACTION\r\nBEGIN:VALARM\r\nSUMMARY:Alarm\r\nEND:VALARM\r\nEND:VTODO\r\nEND:VCALENDAR\r\n"
        val task = VTodoReader.read(raw).single()
        assertEquals("42", task.uid)
        assertEquals("First,second", task.summary)
        assertEquals("20261215", task.due)
        assertEquals("VALUE=DATE", task.dueParameters)
    }

    @Test fun rejectsUnterminatedTask() {
        assertThrows(IllegalArgumentException::class.java) { VTodoReader.read("BEGIN:VTODO\r\nUID:1\r\n") }
    }
}
