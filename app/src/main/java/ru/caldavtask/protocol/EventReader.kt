package ru.caldavtask.protocol

data class EventSummary(val title: String, val start: String?, val end: String?, val allDay: Boolean, val recurring: Boolean = false, val description: String = "", val location: String = "", val url: String = "")

object EventReader {
    fun read(resource: String): EventSummary? {
        val lines = resource.replace("\r\n", "\n").split('\n').fold(mutableListOf<String>()) { output, line ->
            if ((line.startsWith(' ') || line.startsWith('\t')) && output.isNotEmpty()) output[output.lastIndex] += line.substring(1) else output.add(line)
            output
        }
        var inEvent = false
        var nested = 0
        var title: String? = null
        var start: String? = null
        var end: String? = null
        var allDay = false
        var recurring = false
        var description = ""; var location = ""; var url = ""
        fun unescape(value: String): String {
            val out = StringBuilder(); var i = 0
            while (i < value.length) {
                if (value[i] == '\\' && i + 1 < value.length) {
                    when (val c = value[++i]) { 'n', 'N' -> out.append('\n'); '\\', ',', ';' -> out.append(c); else -> { out.append('\\'); out.append(c) } }
                } else out.append(value[i])
                i++
            }
            return out.toString()
        }
        for (line in lines) {
            if (line.equals("BEGIN:VEVENT", true)) { inEvent = true; continue }
            if (line.equals("END:VEVENT", true) && inEvent) return EventSummary(title ?: "", start, end, allDay, recurring, description, location, url)
            if (!inEvent) continue
            if (line.startsWith("BEGIN:", true)) { nested++; continue }
            if (line.startsWith("END:", true)) { nested--; continue }
            if (nested != 0) continue
            val key = line.substringBefore(':').substringBefore(';').uppercase()
            when (key) {
                "SUMMARY" -> title = unescape(line.substringAfter(':'))
                "DESCRIPTION" -> description = unescape(line.substringAfter(':'))
                "LOCATION" -> location = unescape(line.substringAfter(':'))
                "URL" -> url = line.substringAfter(':')
                "DTSTART" -> { start = line.substringAfter(':'); allDay = line.substringBefore(':').contains("VALUE=DATE", true) && !line.substringBefore(':').contains("VALUE=DATE-TIME", true) }
                "DTEND" -> end = line.substringAfter(':')
                "RRULE", "RDATE" -> recurring = true
            }
        }
        return null
    }
}
