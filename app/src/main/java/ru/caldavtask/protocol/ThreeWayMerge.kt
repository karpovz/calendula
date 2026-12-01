package ru.caldavtask.protocol

/** Conservative property merge: an unrecognised local change is never merged automatically. */
object ThreeWayMerge {
    private val mergeable = setOf("SUMMARY", "DESCRIPTION", "LOCATION")
    private val unsafe = setOf("RRULE", "RDATE", "EXDATE", "RECURRENCE-ID", "ATTENDEE", "ORGANIZER")

    fun merge(base: String, local: String, remote: String): String? {
        fun unfold(raw: String): List<String> = raw.replace("\r\n", "\n").split('\n').fold(mutableListOf<String>()) { out, line ->
            if ((line.startsWith(' ') || line.startsWith('\t')) && out.isNotEmpty()) out[out.lastIndex] += line.substring(1) else out.add(line)
            out
        }.dropLastWhile { it.isEmpty() }
        fun key(line: String) = line.substringBefore(':').substringBefore(';').uppercase()
        fun parts(lines: List<String>): Pair<Map<String, String>, List<String>>? {
            val values = mutableMapOf<String, String>()
            val other = mutableListOf<String>()
            var components = 0
            var inside = false
            var nested = 0
            for (line in lines) {
                if (line.equals("BEGIN:VEVENT", true) || line.equals("BEGIN:VTODO", true)) { components++; inside = true; other.add(line); continue }
                if (line.equals("END:VEVENT", true) || line.equals("END:VTODO", true)) { inside = false; other.add(line); continue }
                val name = key(line)
                if (inside && nested == 0 && name in unsafe) return null
                if (inside && nested == 0 && name in mergeable) {
                    if (values.put(name, line) != null) return null
                } else other.add(line)
                if (inside && name == "BEGIN") nested++
                if (inside && name == "END") nested--
                if (nested < 0) return null
            }
            if (components != 1 || inside || nested != 0) return null
            return values to other
        }
        val b = parts(unfold(base)) ?: return null
        val l = parts(unfold(local)) ?: return null
        val remoteLines = unfold(remote)
        val r = parts(remoteLines) ?: return null
        if (b.second != l.second) return null
        // A remote scheduling or other structural change requires an explicit
        // decision even when the local edit touched only a simple property.
        // Servers commonly rewrite these bookkeeping fields on every PUT.
        val bookkeeping = setOf("DTSTAMP", "LAST-MODIFIED", "SEQUENCE")
        if (b.second.filterNot { key(it) in bookkeeping } != r.second.filterNot { key(it) in bookkeeping }) return null
        // Ensure the remote resource has the same UID and component type before rebasing.
        fun identity(lines: List<String>) = lines.filter { key(it) == "UID" || it.equals("BEGIN:VEVENT", true) || it.equals("BEGIN:VTODO", true) }
        if (identity(b.second) != identity(r.second) || identity(b.second).count { key(it) == "UID" } != 1) return null
        val localChanges = mergeable.filter { b.first[it] != l.first[it] }
        if (localChanges.isEmpty()) return null
        if (localChanges.any { b.first[it] != r.first[it] && l.first[it] != r.first[it] }) return null
        val output = mutableListOf<String>()
        var inComponent = false
        var nested = 0
        for (line in remoteLines) {
            if (line.equals("BEGIN:VEVENT", true) || line.equals("BEGIN:VTODO", true)) { inComponent = true; output.add(line); continue }
            if (line.equals("END:VEVENT", true) || line.equals("END:VTODO", true)) {
                for (name in localChanges) l.first[name]?.let(output::add)
                inComponent = false; output.add(line); continue
            }
            val name = key(line)
            if (!(inComponent && nested == 0 && name in localChanges)) output.add(line)
            if (inComponent && name == "BEGIN") nested++
            if (inComponent && name == "END") nested--
        }
        return ICalendarWriter.serialize(output)
    }
}
