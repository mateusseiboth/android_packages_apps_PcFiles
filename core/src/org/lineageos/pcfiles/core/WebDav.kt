package org.lineageos.pcfiles.core

import java.net.URI

/** Where an HTTP request goes. [path] is decoded (the link encodes it); [query] is already encoded. */
data class HttpTarget(val isSecure: Boolean, val host: String, val port: Int, val path: String, val query: String? = null)

/** Which redirects the WebDAV link follows: the same host only, and never from https back to http. */
object HttpRedirects {
    const val MAX_FOLLOWED = 5
    private val STATUSES = setOf(301, 302, 303, 307, 308)
    private val SCHEMES = mapOf("http" to false, "https" to true)
    private val DEFAULT_PORTS = mapOf(false to 80, true to 443)

    fun isRedirect(status: Int): Boolean = status in STATUSES

    /** Where [location] (absolute or relative) sends a request made to [from]; null when it must not be followed. */
    fun follow(from: HttpTarget, location: String): HttpTarget? {
        val base = runCatching { URI(schemeOf(from.isSecure), null, from.host, from.port, from.path.ifEmpty { "/" }, null, null) }.getOrNull()
        val next = runCatching { base?.resolve(location.trim()) }.getOrNull() ?: return null
        val isSecure = SCHEMES[next.scheme?.lowercase()] ?: return null
        if (from.isSecure && !isSecure) return null
        if (!bare(next.host.orEmpty()).equals(bare(from.host), ignoreCase = true)) return null
        val port = next.port.takeIf { it > 0 } ?: DEFAULT_PORTS.getValue(isSecure)
        return HttpTarget(isSecure, from.host, port, next.path.orEmpty().ifEmpty { "/" }, next.rawQuery)
    }

    private fun schemeOf(isSecure: Boolean) = SCHEMES.entries.first { it.value == isSecure }.key

    private fun bare(host: String) = host.removeSurrounding("[", "]")
}

object HttpShares {
    private const val HTTPS_PORT = 443
    private val SECURE_KINDS = setOf(ShareProtocol.WEBDAVS, ShareProtocol.NEXTCLOUDS)

    /** Each HTTP kind and its twin, by whether it uses TLS (like FTP and FTP with TLS). */
    private val WEBDAV_KINDS = mapOf(false to ShareProtocol.WEBDAV, true to ShareProtocol.WEBDAVS)
    private val NEXTCLOUD_KINDS = mapOf(false to ShareProtocol.NEXTCLOUD, true to ShareProtocol.NEXTCLOUDS)
    private val TWINS: Map<ShareProtocol, Map<Boolean, ShareProtocol>> = mapOf(
        ShareProtocol.WEBDAV to WEBDAV_KINDS,
        ShareProtocol.WEBDAVS to WEBDAV_KINDS,
        ShareProtocol.NEXTCLOUD to NEXTCLOUD_KINDS,
        ShareProtocol.NEXTCLOUDS to NEXTCLOUD_KINDS,
    )

    /** The secure kinds use TLS on any port, and so does port 443 with the plain kind: a server there only speaks TLS. */
    fun isSecure(connection: ShareConnection): Boolean =
        connection.protocol in SECURE_KINDS || connection.effectivePort == HTTPS_PORT

    /** The kind of [protocol]'s family with or without TLS; null for a kind that is not HTTP. */
    fun kindFor(protocol: ShareProtocol, isSecure: Boolean): ShareProtocol? = TWINS[protocol]?.get(isSecure)
}

/**
 * A server typed as a URL ("https://nas.local:8443/dav", or "davs://..." as other file managers write it) goes into
 * the form's fields: the scheme picks the kind with or without TLS, the port and the folder fill theirs. Nextcloud's
 * folder is the one its site lives in. Anything else is left as typed.
 */
object ServerAddresses {
    private val SCHEMES = mapOf("http" to false, "https" to true, "dav" to false, "davs" to true)

    private val FOLDER_FIELDS: Map<Boolean, (ShareConnection, String) -> ShareConnection> = mapOf(
        true to { connection, folder -> connection.copy(domain = folder) },
        false to { connection, folder -> connection.copy(path = folder) },
    )

    fun applyTo(connection: ShareConnection): ShareConnection {
        val uri = runCatching { URI(connection.host.trim()) }.getOrNull() ?: return connection
        val isSecure = SCHEMES[uri.scheme?.lowercase()] ?: return connection
        val kind = HttpShares.kindFor(connection.protocol, isSecure) ?: return connection
        val host = uri.host?.takeIf { it.isNotEmpty() } ?: return connection
        val moved = connection.copy(protocol = kind, host = host, port = uri.port.takeIf { it > 0 } ?: connection.port)
        val folder = uri.path.orEmpty().trimEnd('/')
        if (folder.isEmpty()) return moved
        return FOLDER_FIELDS.getValue(kind.isBrowserLogin)(moved, folder)
    }
}

/**
 * A plain HTTP request sent to a port that only speaks TLS: the server answers 400 with its own words (nginx, Apache,
 * Go servers such as Caddy), or a TLS record (an alert) instead of an HTTP answer.
 */
object HttpsRefusals {
    /** How much of a 400 answer's body is read to find the server's words. */
    const val BODY_PEEK = 4096

    /** The first bytes of an answer enough to tell a TLS record: content type and major version. */
    const val HEAD_PEEK = 2

    private const val BAD_REQUEST = 400
    private const val TLS_MAJOR = 0x03
    private val TLS_RECORD_TYPES = 0x14..0x17
    private val MARKERS = listOf(
        "plain HTTP request was sent to HTTPS port",
        "speaking plain HTTP to an SSL-enabled server",
        "HTTP request to an HTTPS server",
    )

    fun isRefusal(status: Int, body: String): Boolean =
        status == BAD_REQUEST && MARKERS.any { body.contains(it, ignoreCase = true) }

    fun isTlsRecord(head: ByteArray): Boolean =
        head.size >= HEAD_PEEK && head[0].toInt() in TLS_RECORD_TYPES && head[1].toInt() == TLS_MAJOR
}

object ShareCredentials {
    /** A password copied from a password manager may end in a newline; only that is dropped, never spaces. */
    fun stripPastedNewlines(text: String): String = text.trimEnd('\r', '\n')
}
