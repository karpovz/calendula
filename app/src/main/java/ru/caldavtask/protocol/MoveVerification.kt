package ru.caldavtask.protocol

/** Fail closed if any non-server metadata or nested calendar data was lost in a copy. */
object MoveVerification {
    private data class Component(val name: String, val properties: MutableList<String> = mutableListOf(), val children: MutableList<Component> = mutableListOf())
    private val serverMetadata = setOf("PRODID", "DTSTAMP", "CREATED", "LAST-MODIFIED", "SEQUENCE")
    private fun propertyName(line: String) = line.substringBefore(':').substringBefore(';').uppercase()
    private fun parse(raw: String): Component? {
        val lines = raw.replace("\r\n", "\n").split('\n').fold(mutableListOf<String>()) { out, line ->
            if ((line.startsWith(' ') || line.startsWith('\t')) && out.isNotEmpty()) out[out.lastIndex] += line.substring(1) else out.add(line)
            out
        }
        val stack = mutableListOf<Component>(); var root: Component? = null
        for (line in lines) {
            if (line.isEmpty()) continue
            when {
                line.startsWith("BEGIN:", true) -> {
                    val item = Component(line.substringAfter(':').uppercase())
                    if (stack.isEmpty()) { if (root != null) return null; root = item } else stack.last().children.add(item)
                    stack.add(item)
                }
                line.startsWith("END:", true) -> {
                    if (stack.isEmpty() || stack.last().name != line.substringAfter(':').uppercase()) return null
                    stack.removeAt(stack.lastIndex)
                }
                else -> {
                    if (stack.isEmpty() || ':' !in line) return null
                    if (propertyName(line) !in serverMetadata) stack.last().properties.add(line)
                }
            }
        }
        if (stack.isNotEmpty() || root?.name != "VCALENDAR") return null
        return root
    }
    fun preserves(source: String, destination: String, sourceName: String, destinationName: String, yandex: Boolean): Boolean {
        val original = parse(source) ?: return false
        val copied = parse(destination) ?: return false
        val sourceEvents = original.children.filter { it.name == "VEVENT" }
        val destinationEvents = copied.children.filter { it.name == "VEVENT" }
        if (sourceEvents.size != 1 || destinationEvents.size != 1) return false
        val sourceProps = sourceEvents.single().properties
        val destinationProps = destinationEvents.single().properties
        if (sourceProps.count { propertyName(it) == "UID" } != 1 || destinationProps.count { propertyName(it) == "UID" } != 1) return false
        if (sourceProps.any { propertyName(it) in setOf("ATTENDEE", "RECURRENCE-ID") } || destinationProps.any { propertyName(it) == "ATTENDEE" }) return false
        if (!yandex && sourceProps.any { propertyName(it) == "ORGANIZER" }) return false
        if (yandex) {
            val a = sourceEvents.single().properties.filter { propertyName(it) == "CATEGORIES" }
            val b = destinationEvents.single().properties.filter { propertyName(it) == "CATEGORIES" }
            if (a == listOf("CATEGORIES:${ICalendarWriter.escape(sourceName)}") && b == listOf("CATEGORIES:${ICalendarWriter.escape(destinationName)}")) {
                sourceEvents.single().properties.remove(a.single()); destinationEvents.single().properties.remove(b.single())
            }
        }
        fun containsAll(left: Component, right: Component): Boolean {
            if (left.name != right.name) return false
            val remainingProps = right.properties.toMutableList()
            for (property in left.properties) if (!remainingProps.remove(property)) return false
            val remainingChildren = right.children.toMutableList()
            for (child in left.children) {
                val match = remainingChildren.indexOfFirst { containsAll(child, it) }
                if (match < 0) return false
                remainingChildren.removeAt(match)
            }
            return true
        }
        return containsAll(original, copied)
    }
}
