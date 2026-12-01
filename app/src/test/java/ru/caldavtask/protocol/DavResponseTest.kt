package ru.caldavtask.protocol

import org.junit.Assert.*
import org.junit.Test

class DavResponseTest {
    @Test fun parseCalendarAndComponentCapabilities() {
        val xml = """<d:multistatus xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav">
          <d:response><d:href>/calendar/</d:href><d:propstat><d:prop>
          <d:displayname>Tasks</d:displayname><d:resourcetype><d:collection/><c:calendar/></d:resourcetype>
          <c:supported-calendar-component-set><c:comp name="VTODO"/><c:comp name="VEVENT"/></c:supported-calendar-component-set>
          </d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>"""
        val response = CalDavClient.parseMultistatus(xml).single()
        assertEquals("Tasks", response.properties[DavProperty("DAV:", "displayname")])
        assertEquals(setOf("CALENDAR", "VTODO", "VEVENT"), response.components)
    }
    @Test fun failedResourceCannotBeTreatedAsSuccessfulListing() {
        val xml = """<d:multistatus xmlns:d="DAV:"><d:response><d:href>/a</d:href><d:status>HTTP/1.1 403 Forbidden</d:status></d:response></d:multistatus>"""
        assertThrows(IllegalArgumentException::class.java) { CalDavClient.parseMultistatus(xml) }
    }
    @Test fun rejectEntityDeclarations() {
        assertThrows(IllegalArgumentException::class.java) { CalDavClient.parseMultistatus("<!DOCTYPE a [<!ENTITY a 'x'>]><a/>") }
    }
}
