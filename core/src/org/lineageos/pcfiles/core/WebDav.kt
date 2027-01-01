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

    /** The secure kinds use TLS, and so does port 443 with the plain kind: a server there only speaks TLS. */
    fun isSecure(connection: ShareConnection): Boolean =
        connection.protocol in SECURE_KINDS || connection.effectivePort == HTTPS_PORT
}

object ShareCredentials {
    /** A password copied from a password manager may end in a newline; only that is dropped, never spaces. */
    fun stripPastedNewlines(text: String): String = text.trimEnd('\r', '\n')
}
