package ru.caldavtask.protocol

import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.StringReader
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

data class DavProperty(val namespace: String, val name: String)
data class DavResponse(val href: String, val properties: Map<DavProperty, String>, val components: Set<String>)
data class DavResource(val href: String, val etag: String?, val body: String)
class DavException(val code: Int) : Exception("CalDAV HTTP $code")

/** Performs synchronous requests; callers must dispatch onto an IO thread. */
class CalDavClient(base: String, private val login: String, private val password: String) {
    var calendarHome: String? = null
        private set
    private val origin = base.toHttpUrl().also { require(it.isHttps && it.username.isEmpty() && it.password.isEmpty()) }
    private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .callTimeout(30, TimeUnit.SECONDS).build()
    private val xml = "application/xml; charset=utf-8".toMediaType()
    private val ics = "text/calendar; charset=utf-8".toMediaType()

    private fun url(href: String): HttpUrl {
        val result = origin.resolve(href) ?: throw IllegalArgumentException("Invalid URL")
        require(result.isHttps && result.host == origin.host && result.port == origin.port) { "Cross-origin URL rejected" }
        return result
    }
    fun sameCollection(left: String, right: String): Boolean = url(left).toString().trimEnd('/') == url(right).toString().trimEnd('/')

    private fun request(method: String, href: String, body: String? = null, contentType: okhttp3.MediaType = xml, headers: Map<String, String> = emptyMap()): Pair<String, String?> {
        var target = url(href)
        repeat(6) {
        val builder = Request.Builder().url(target).header("Authorization", Credentials.basic(login, password, Charsets.UTF_8))
        headers.forEach { (k, v) -> builder.header(k, v) }
        builder.method(method, body?.toRequestBody(contentType))
        http.newCall(builder.build()).execute().use { response ->
            if (response.code in setOf(301, 302, 307, 308)) {
                val location = response.header("Location") ?: throw DavException(response.code)
                val next = target.resolve(location) ?: throw IllegalArgumentException("Invalid redirect")
                target = url(next.toString())
                return@use
            }
            if (!response.isSuccessful) throw DavException(response.code)
            val source = response.body ?: return "" to response.header("ETag")
            require(source.contentLength() <= 8L * 1024 * 1024) { "Response too large" }
            val stream = source.byteStream()
            val buffer = ByteArray(8192)
            val output = ByteArrayOutputStream()
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                require(output.size() + count <= 8 * 1024 * 1024) { "Response too large" }
                output.write(buffer, 0, count)
            }
            return output.toString("UTF-8") to response.header("ETag")
        }
        }
        throw IllegalStateException("Too many redirects")
    }

    fun propfind(href: String, depth: Int, properties: String): List<DavResponse> {
        require(depth == 0 || depth == 1)
        val body = """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav"><d:prop>$properties</d:prop></d:propfind>"""
        return parseMultistatus(request("PROPFIND", href, body, headers = mapOf("Depth" to depth.toString())).first)
    }

    fun discover(): List<DavResponse> {
        val principal = propfind(origin.toString(), 0, "<d:current-user-principal/>").firstNotNullOfOrNull { it.properties[DavProperty("DAV:", "current-user-principal")] } ?: error("No principal returned")
        val home = propfind(principal, 0, "<c:calendar-home-set/>").firstNotNullOfOrNull { it.properties[DavProperty("urn:ietf:params:xml:ns:caldav", "calendar-home-set")] } ?: error("No calendar home returned")
        calendarHome = home
        return propfind(home, 1, "<d:resourcetype/><d:displayname/><c:supported-calendar-component-set/>")
            .filter { it.components.contains("CALENDAR") }
    }

    fun list(href: String): List<DavResponse> {
        val result = propfind(href, 1, "<d:getetag/><d:resourcetype/>")
        require(result.isNotEmpty()) { "Empty DAV response cannot be used to reconcile a collection" }
        val collectionUrl = url(href).toString().trimEnd('/')
        require(result.any { url(it.href).toString().trimEnd('/') == collectionUrl }) { "Collection missing from DAV response" }
        require(result.filter { url(it.href).toString().trimEnd('/') != collectionUrl }.all { !it.properties[DavProperty("DAV:", "getetag")].isNullOrBlank() }) { "Incomplete DAV resource listing" }
        return result
    }
    private fun xmlText(value: String) = value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;")
    fun createCalendar(href: String, name: String, taskList: Boolean = false) {
        require(name.isNotBlank())
        val escaped = xmlText(name)
        val component = if (taskList) "VTODO" else "VEVENT"
        val body = """<?xml version="1.0" encoding="utf-8"?><c:mkcalendar xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav"><d:set><d:prop><d:displayname>$escaped</d:displayname><c:supported-calendar-component-set><c:comp name="$component"/></c:supported-calendar-component-set></d:prop></d:set></c:mkcalendar>"""
        request("MKCALENDAR", href, body)
    }
    fun renameCalendar(href: String, name: String) {
        require(name.isNotBlank())
        val body = """<?xml version="1.0" encoding="utf-8"?><d:propertyupdate xmlns:d="DAV:"><d:set><d:prop><d:displayname>${xmlText(name)}</d:displayname></d:prop></d:set></d:propertyupdate>"""
        val response = request("PROPPATCH", href, body).first
        require(parseMultistatus(response).any { it.properties.containsKey(DavProperty("DAV:", "displayname")) }) { "Server did not confirm calendar rename" }
        val readback = propfind(href, 0, "<d:displayname/>").firstOrNull()?.properties?.get(DavProperty("DAV:", "displayname"))
        require(readback == name) { "Calendar rename was not confirmed" }
    }
    fun deleteCalendar(href: String) { request("DELETE", href) }
    fun get(href: String): DavResource { val (body, etag) = request("GET", href); return DavResource(href, etag, body) }
    fun create(href: String, content: String): String? = request("PUT", href, content, ics, mapOf("If-None-Match" to "*")).second
    fun update(href: String, etag: String, content: String): String? = request("PUT", href, content, ics, mapOf("If-Match" to etag)).second
    fun delete(href: String, etag: String) { request("DELETE", href, headers = mapOf("If-Match" to etag)) }

    companion object {
        fun parseMultistatus(text: String): List<DavResponse> {
            require(!text.contains("<!DOCTYPE", true) && !text.contains("<!ENTITY", true))
            val parser = XmlPullParserFactory.newInstance().newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
            parser.setInput(StringReader(text))
            data class Node(val ns: String, val name: String, val attributes: Map<String, String>, val children: MutableList<Node> = mutableListOf(), var text: String = "")
            val stack = mutableListOf<Node>()
            var root: Node? = null
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                when (parser.eventType) {
                    XmlPullParser.START_TAG -> { val attrs = (0 until parser.attributeCount).associate { parser.getAttributeName(it) to parser.getAttributeValue(it) }; val node = Node(parser.namespace ?: "", parser.name, attrs); if (stack.isEmpty()) root = node else stack.last().children.add(node); stack.add(node) }
                    XmlPullParser.TEXT -> if (stack.isNotEmpty()) stack.last().text += parser.text
                    XmlPullParser.END_TAG -> stack.removeAt(stack.lastIndex)
                }
            }
            fun Node.child(name: String, ns: String = "DAV:") = children.firstOrNull { it.name == name && it.ns == ns }
            require(root?.name == "multistatus" && root?.ns == "DAV:") { "Expected DAV multistatus" }
            return requireNotNull(root).children.filter { it.name == "response" && it.ns == "DAV:" }.map { response ->
                val responseStatus = response.child("status")?.text?.trim()?.split(Regex("\\s+"))?.getOrNull(1)?.toIntOrNull()
                require(responseStatus == null || responseStatus in 200..299) { "DAV response contains a failed resource" }
                val href = response.child("href")?.text?.takeIf { it.isNotBlank() } ?: throw IllegalArgumentException("DAV response missing href")
                val props = mutableMapOf<DavProperty, String>(); val types = mutableSetOf<String>()
                var successful = false
                for (propstat in response.children.filter { it.name == "propstat" && it.ns == "DAV:" }) {
                    if (propstat.child("status")?.text?.trim()?.split(Regex("\\s+"))?.getOrNull(1) != "200") continue
                    successful = true
                    for (p in propstat.child("prop")?.children ?: emptyList()) {
                        props[DavProperty(p.ns, p.name)] = p.child("href")?.text ?: p.text
                        if (p.name == "resourcetype" && p.children.any { it.name == "calendar" && it.ns == "urn:ietf:params:xml:ns:caldav" }) types.add("CALENDAR")
                        if (p.name == "supported-calendar-component-set") {
                            p.children.filter { it.name == "comp" && it.ns == "urn:ietf:params:xml:ns:caldav" }.mapNotNullTo(types) { it.attributes["name"]?.uppercase() }
                        }
                    }
                }
                require(successful || (responseStatus != null && responseStatus in 200..299)) { "DAV response has no successful properties" }
                DavResponse(href, props, types)
            }
        }
    }
}
