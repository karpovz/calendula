package ru.caldavtask.protocol

/** A read-only projection. Keep the original resource when persisting it. */
data class VTodo(
    val uid: String?,
    val summary: String?,
    val status: String?,
    val due: String?,
    val dueParameters: String?,
    val completed: String?,
    val percentComplete: Int?
)

object VTodoReader {
    fun read(resource: String): List<VTodo> {
        val lines = resource.replace("\r\n", "\n").split('\n')
        val unfolded = mutableListOf<String>()
        for (line in lines) {
            if (line.startsWith(" ") || line.startsWith("\t")) {
                require(unfolded.isNotEmpty()) { "Invalid folded line" }
                unfolded[unfolded.lastIndex] += line.substring(1)
            } else unfolded.add(line)
        }
        val result = mutableListOf<VTodo>()
        var properties: MutableMap<String, Pair<String, String>>? = null
        var nested = 0
        for (line in unfolded) {
            when (line.uppercase()) {
                "BEGIN:VTODO" -> { require(properties == null); properties = mutableMapOf() }
                "END:VTODO" -> {
                    val p = requireNotNull(properties)
                    fun value(name: String) = p[name]?.second
                    result.add(VTodo(value("UID"), value("SUMMARY")?.let(::unescape), value("STATUS"), value("DUE"), p["DUE"]?.first, value("COMPLETED"), value("PERCENT-COMPLETE")?.toIntOrNull()))
                    properties = null
                    nested = 0
                }
                else -> {
                    if (properties != null) {
                        if (line.startsWith("BEGIN:", true)) { nested++; continue }
                        if (line.startsWith("END:", true)) { if (nested > 0) nested--; continue }
                        if (nested != 0) continue
                        val colon = line.indexOf(':')
                        if (colon > 0) {
                            val head = line.substring(0, colon)
                            val name = head.substringBefore(';').uppercase()
                            properties.putIfAbsent(name, head.substringAfter(';', "") to line.substring(colon + 1))
                        }
                    }
                }
            }
        }
        require(properties == null) { "Unterminated VTODO" }
        return result
    }

    private fun unescape(text: String): String {
        val out = StringBuilder()
        var i = 0
        while (i < text.length) {
            if (text[i] == '\\' && i + 1 < text.length) {
                val next = text[++i]
                when (next) { 'n', 'N' -> out.append('\n'); '\\', ';', ',' -> out.append(next); else -> { out.append('\\'); out.append(next) } }
            } else out.append(text[i])
            i++
        }
        return out.toString()
    }
}
