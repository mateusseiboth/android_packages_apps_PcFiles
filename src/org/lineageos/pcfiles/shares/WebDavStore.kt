package org.lineageos.pcfiles.shares

import android.util.Base64
import android.util.Xml
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.net.URI
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import org.lineageos.pcfiles.core.CertificatePins
import org.lineageos.pcfiles.core.HttpShares
import org.lineageos.pcfiles.core.Paths
import org.lineageos.pcfiles.core.RemoteItem
import org.lineageos.pcfiles.core.ShareConnection
import org.lineageos.pcfiles.core.ShareCredentials
import org.lineageos.pcfiles.core.ShareException
import org.lineageos.pcfiles.core.ShareFailure
import org.lineageos.pcfiles.core.ShareStore
import org.xmlpull.v1.XmlPullParser

/** WebDAV (RFC 4918) over [HttpLink]: Basic login or none; files are read by range and written whole. */
class WebDavStore private constructor(private val link: HttpLink, private val base: String) : ShareStore {
    override fun stat(path: String): RemoteItem? {
        val asked = Paths.normalize(base + path)
        val found = propfind(path, depth = 0)
        return (found.firstOrNull { it.first == asked } ?: found.firstOrNull())?.second
    }

    override fun list(path: String): List<RemoteItem> {
        val asked = Paths.normalize(base + path)
        return propfind(path, depth = 1).filter { it.first != asked }.map { it.second }
    }

    override fun makeDirectory(path: String) {
        send("MKCOL", path).use { check(it, path, OK_CREATE) }
    }

    override fun delete(path: String, isDirectory: Boolean) {
        send("DELETE", path).use { check(it, path, OK_DELETE) }
    }

    override fun rename(from: String, to: String) {
        val destination = absolute(to)
        send("MOVE", from, mapOf("Destination" to destination, "Overwrite" to "T")).use { check(it, from, OK_CREATE) }
    }

    override fun read(path: String, offset: Long, length: Int): ByteArray {
        val range = mapOf("Range" to "bytes=$offset-${offset + length - 1}")
        send("GET", path, range).use { answer ->
            if (answer.status == RANGE_NOT_SATISFIABLE) return ByteArray(0)
            check(answer, path, OK_READ)
            if (answer.status == PARTIAL) return answer.body.readNBytesCompat(length)
            answer.body.skipFully(offset)
            return answer.body.readNBytesCompat(length)
        }
    }

    override fun write(path: String, source: File) {
        FileInputStream(source).use { input ->
            link.request("PUT", base + path, stream = input, streamLength = source.length()).use { check(it, path, OK_CREATE) }
        }
    }

    override fun close() = Unit

    private fun send(method: String, path: String, headers: Map<String, String> = emptyMap()): HttpAnswer =
        link.request(method, base + path, headers)

    private fun absolute(path: String): String = link.absoluteUrl(base + path)

    private fun check(answer: HttpAnswer, path: String, accepted: IntRange) {
        if (answer.status in accepted) return
        throw when (answer.status) {
            NOT_FOUND -> FileNotFoundException(path)
            UNAUTHORIZED, FORBIDDEN -> ShareException(ShareFailure.DENIED)
            else -> ShareException(ShareFailure.FAILED, "HTTP ${answer.status}")
        }
    }

    /** Each response of the answer: its path on the server and the item. */
    private fun propfind(path: String, depth: Int): List<Pair<String, RemoteItem>> {
        val headers = mapOf("Depth" to depth.toString(), "Content-Type" to "application/xml")
        link.request("PROPFIND", base + path, headers, body = PROPFIND_BODY.toByteArray()).use { answer ->
            if (answer.status == NOT_FOUND) return emptyList()
            check(answer, path, MULTI_STATUS)
            return parse(answer.readBytes())
        }
    }

    private class Response {
        var href = ""
        var isDirectory = false
        var size = 0L
        var modified = 0L
    }

    private fun parse(xml: ByteArray): List<Pair<String, RemoteItem>> {
        val parser = Xml.newPullParser().apply { setInput(xml.inputStream(), "UTF-8") }
        val items = mutableListOf<Pair<String, RemoteItem>>()
        var current = Response()
        var text = ""
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    if (parser.name == "response") current = Response()
                    if (parser.name == "collection") current.isDirectory = true
                    text = ""
                }
                XmlPullParser.TEXT -> text += parser.text
                XmlPullParser.END_TAG -> {
                    when (parser.name) {
                        "href" -> current.href = text.trim()
                        "getcontentlength" -> current.size = text.trim().toLongOrNull() ?: 0
                        "getlastmodified" -> current.modified = parseDate(text.trim())
                        "response" -> items += toItem(current)
                    }
                    text = ""
                }
            }
            event = parser.next()
        }
        return items
    }

    private fun toItem(response: Response): Pair<String, RemoteItem> {
        val raw = runCatching { URI(response.href).rawPath }.getOrDefault(response.href).orEmpty()
        val path = Paths.normalize(URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8"))
        return path to RemoteItem(Paths.name(path), response.isDirectory, response.size, response.modified)
    }

    private fun parseDate(text: String): Long = DATE_FORMATS.firstNotNullOfOrNull { pattern ->
        runCatching { SimpleDateFormat(pattern, Locale.US).apply { timeZone = TimeZone.getTimeZone("GMT") }.parse(text)?.time }.getOrNull()
    } ?: 0L

    companion object {
        private const val PROPFIND_BODY = "<?xml version=\"1.0\"?><propfind xmlns=\"DAV:\"><prop><resourcetype/>" +
            "<getcontentlength/><getlastmodified/></prop></propfind>"
        private val DATE_FORMATS = listOf("EEE, dd MMM yyyy HH:mm:ss zzz", "EEEE, dd-MMM-yy HH:mm:ss zzz", "EEE MMM d HH:mm:ss yyyy")
        private val MULTI_STATUS = 200..299
        private val OK_CREATE = 200..299
        private val OK_DELETE = 200..299
        private val OK_READ = 200..299
        private const val PARTIAL = 206
        private const val RANGE_NOT_SATISFIABLE = 416
        private const val UNAUTHORIZED = 401
        private const val FORBIDDEN = 403
        private const val NOT_FOUND = 404

        private const val PRINCIPAL_BODY = "<?xml version=\"1.0\"?><propfind xmlns=\"DAV:\"><prop><current-user-principal/></prop></propfind>"
        private val PRINCIPAL_FAILURES = mapOf(
            UNAUTHORIZED to ShareFailure.DENIED,
            FORBIDDEN to ShareFailure.DENIED,
            NOT_FOUND to ShareFailure.SITE_NOT_FOUND,
        )

        /** Checks the login and the folder before the share is mounted. */
        fun open(connection: ShareConnection, password: String, pins: CertificatePins): WebDavStore =
            openOn(linkFor(connection, password, pins), connection.path)

        /**
         * Basic login in UTF-8 (none for a guest), over TLS for the secure kinds and port 443. [pins]: the
         * certificates the person trusted for this connection (see [HttpLink]).
         */
        fun linkFor(connection: ShareConnection, password: String, pins: CertificatePins): HttpLink {
            val secret = ShareCredentials.stripPastedNewlines(password)
            val login = "${connection.user}:$secret".takeUnless { connection.isGuest || connection.user.isEmpty() }
            val authorization = login?.let { "Basic " + Base64.encodeToString(it.toByteArray(Charsets.UTF_8), Base64.NO_WRAP) }
            return HttpLink(connection.host, connection.effectivePort, HttpShares.isSecure(connection), authorization, pins)
        }

        /** The store on [path] of the server, once the server answered for it. */
        fun openOn(link: HttpLink, path: String): WebDavStore {
            val base = "/" + path.trim().trim('/')
            val store = WebDavStore(link, base.trimEnd('/'))
            if (store.stat("/") == null) throw ShareException(ShareFailure.NOT_FOUND)
            return store
        }

        /**
         * The href of the signed in user's principal (RFC 5397) at [path]; null when the server does not say.
         * A wrong login is [ShareFailure.DENIED], no DAV server at [path] is [ShareFailure.SITE_NOT_FOUND].
         */
        fun findPrincipal(link: HttpLink, path: String): String? {
            val headers = mapOf("Depth" to "0", "Content-Type" to "application/xml")
            link.request("PROPFIND", path, headers, body = PRINCIPAL_BODY.toByteArray()).use { answer ->
                PRINCIPAL_FAILURES[answer.status]?.let { throw ShareException(it) }
                if (answer.status !in MULTI_STATUS) return null
                return parsePrincipal(answer.readBytes())
            }
        }

        private fun parsePrincipal(xml: ByteArray): String? {
            val parser = Xml.newPullParser().apply { setInput(xml.inputStream(), "UTF-8") }
            var isInPrincipal = false
            var text = ""
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> {
                        if (parser.name == "current-user-principal") isInPrincipal = true
                        text = ""
                    }
                    XmlPullParser.TEXT -> text += parser.text
                    XmlPullParser.END_TAG -> {
                        if (isInPrincipal && parser.name == "href") return text.trim()
                        if (parser.name == "current-user-principal") isInPrincipal = false
                    }
                }
                event = parser.next()
            }
            return null
        }
    }
}

internal fun java.io.InputStream.readNBytesCompat(length: Int): ByteArray {
    val buffer = ByteArray(length)
    var done = 0
    while (done < length) {
        val count = read(buffer, done, length - done)
        if (count < 0) break
        done += count
    }
    return buffer.copyOf(done)
}

internal fun java.io.InputStream.skipFully(count: Long) {
    var left = count
    val scratch = ByteArray(minOf(count, SKIP_BUFFER.toLong()).toInt().coerceAtLeast(1))
    while (left > 0) {
        val read = read(scratch, 0, minOf(left, scratch.size.toLong()).toInt())
        if (read < 0) return
        left -= read
    }
}

private const val SKIP_BUFFER = 64 * 1024
