package org.lineageos.pcfiles.shares

import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.SequenceInputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import org.lineageos.pcfiles.core.CertificatePins
import org.lineageos.pcfiles.core.HttpRedirects
import org.lineageos.pcfiles.core.HttpTarget
import org.lineageos.pcfiles.core.HttpsRefusals
import org.lineageos.pcfiles.core.PinnedTrustManager
import org.lineageos.pcfiles.core.UntrustedCertificateException
import org.lineageos.pcfiles.core.ShareFailure
import org.lineageos.pcfiles.core.ShareException

/** An HTTP answer: the status, the headers (names in lower case) and the body, read as it is used. */
class HttpAnswer(val status: Int, val headers: Map<String, String>, private val socket: Socket, val body: InputStream) : Closeable {
    override fun close() = socket.close()

    fun readBytes(): ByteArray = body.readBytes()
}

/**
 * HTTP/1.1 over a plain or TLS socket, one request per connection. WebDAV needs methods (PROPFIND, MKCOL, MOVE)
 * that HttpURLConnection refuses, and bodies that stream from a file. Redirects on the same host are followed
 * ([HttpRedirects]); a move to https or another port sticks, so later requests go there directly.
 *
 * TLS: with [pins] (the certificates the person trusted for this connection) a certificate the system refuses, or one
 * that does not name the host, is accepted only when its fingerprint is pinned for the host and port
 * ([PinnedTrustManager]); otherwise the failure carries the certificate so the person can decide. Without [pins]
 * only the system decides.
 */
class HttpLink(
    private val host: String,
    port: Int,
    isSecure: Boolean,
    private val pins: CertificatePins? = null,
    private val authorization: () -> String?,
) {
    constructor(host: String, port: Int, isSecure: Boolean, authorization: String?, pins: CertificatePins? = null) :
        this(host, port, isSecure, pins, { authorization })

    /** One TLS setup per port, so sessions are resumed between the requests of a store. */
    private val pinnedTls = ConcurrentHashMap<Int, Pair<PinnedTrustManager, SSLSocketFactory>>()

    @Volatile private var port = port
    @Volatile private var isSecure = isSecure

    fun request(
        method: String,
        path: String,
        headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null,
        stream: InputStream? = null,
        streamLength: Long = 0,
        query: String? = null,
    ): HttpAnswer {
        var target = HttpTarget(isSecure, host, port, path, query)
        repeat(HttpRedirects.MAX_FOLLOWED) {
            val answer = send(method, target, headers, body, stream, streamLength)
            // A streamed body cannot be sent twice; the first request of a store (a PROPFIND) already moved the link.
            val location = answer.headers["location"]?.takeIf { HttpRedirects.isRedirect(answer.status) && stream == null }
            val next = location?.let { HttpRedirects.follow(target, it) } ?: return answer
            answer.close()
            isSecure = next.isSecure
            port = next.port
            target = next
        }
        return send(method, target, headers, body, stream, streamLength)
    }

    private fun send(
        method: String,
        target: HttpTarget,
        headers: Map<String, String>,
        body: ByteArray?,
        stream: InputStream?,
        streamLength: Long,
    ): HttpAnswer {
        val socket = open()
        try {
            val length = body?.size?.toLong() ?: streamLength
            val out = socket.getOutputStream()
            val head = buildHead(method, target.path, target.query, headers, if (body != null || stream != null) length else null)
            out.write(head.toByteArray(Charsets.UTF_8))
            body?.let { out.write(it) }
            stream?.copyTo(out)
            out.flush()
            return readAnswer(socket, target.isSecure)
        } catch (error: IOException) {
            socket.close()
            throw error
        }
    }

    /** [query] is already encoded (the caller knows its parts); the path is encoded here. */
    private fun buildHead(method: String, path: String, query: String?, headers: Map<String, String>, length: Long?): String = buildString {
        append("$method ${encodePath(path)}${query?.let { "?$it" }.orEmpty()} HTTP/1.1\r\n")
        append("Host: $host${if (port == defaultPort()) "" else ":$port"}\r\n")
        append("User-Agent: PcFiles\r\nConnection: close\r\n")
        authorization()?.let { append("Authorization: $it\r\n") }
        length?.let { append("Content-Length: $it\r\n") }
        headers.forEach { (name, value) -> append("$name: $value\r\n") }
        append("\r\n")
    }

    /** The URL of a path on this server (the destination of a MOVE). */
    fun absoluteUrl(path: String): String =
        "${if (isSecure) "https" else "http"}://$host${if (port == defaultPort()) "" else ":$port"}${encodePath(path)}"

    private fun defaultPort() = if (isSecure) HTTPS_PORT else HTTP_PORT

    private fun open(): Socket {
        val plain = Socket()
        try {
            plain.connect(InetSocketAddress(host, port), TIMEOUT_MS)
            plain.soTimeout = TIMEOUT_MS
        } catch (error: IOException) {
            plain.close()
            throw ShareException(ShareFailure.UNREACHABLE, cause = error)
        }
        if (!isSecure) return plain
        val trust = pins?.let { pinnedTlsFor(port) }
        val factory = trust?.second ?: SSLSocketFactory.getDefault() as SSLSocketFactory
        val tls = factory.createSocket(plain, host, port, true) as SSLSocket
        try {
            tls.startHandshake()
            checkHostName(tls, trust?.first)
        } catch (error: IOException) {
            tls.close()
            throw failureOfHandshake(error, trust?.first)
        } catch (error: CertificateException) {
            tls.close()
            throw failureOfHandshake(error, trust?.first)
        }
        return tls
    }

    private fun pinnedTlsFor(port: Int) = pinnedTls.getOrPut(port) {
        val trust = PinnedTrustManager(systemTrust, host, port, pins?.pinFor(host, port))
        trust to SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }.socketFactory
    }

    /** The system's host name check; with pins, a certificate that does not name the host may still be the pinned one. */
    private fun checkHostName(tls: SSLSocket, trust: PinnedTrustManager?) {
        val isNamed = HttpsURLConnection.getDefaultHostnameVerifier().verify(host, tls.session)
        if (trust == null) {
            if (!isNamed) throw SSLPeerUnverifiedException("Wrong host")
            return
        }
        trust.checkNamed(tls.session.peerCertificates.filterIsInstance<X509Certificate>().toTypedArray(), isNamed)
    }

    /**
     * A certificate that is not trusted or names another host is not a wrong password: with pins it comes with the
     * certificate for the person to check (changed when another one was trusted). Other TLS errors just fail.
     */
    private fun failureOfHandshake(error: Exception, trust: PinnedTrustManager?): ShareException {
        val causes = generateSequence<Throwable>(error) { it.cause }
        // The TLS stack may not keep the trust manager's exception as a cause; the trust manager kept it too.
        val isHandshake = causes.any { it is SSLHandshakeException || it is CertificateException }
        val untrusted = causes.filterIsInstance<UntrustedCertificateException>().firstOrNull() ?: trust?.rejection?.takeIf { isHandshake }
        untrusted?.let { return ShareException(failureOf(it), cause = error, certificate = it.certificate) }
        val isCertificate = causes.any { it is CertificateException || it is SSLPeerUnverifiedException }
        return ShareException(ShareFailure.UNTRUSTED.takeIf { isCertificate } ?: ShareFailure.FAILED, cause = error)
    }

    private fun failureOf(untrusted: UntrustedCertificateException): ShareFailure = UNTRUSTED_FAILURES.getValue(untrusted.isChanged)

    /** Plain HTTP answered by a port that only speaks TLS is [ShareFailure.NEEDS_HTTPS], not a vague failure. */
    private fun readAnswer(socket: Socket, isSecure: Boolean): HttpAnswer {
        val input = socket.getInputStream().buffered()
        if (!isSecure) requireNotTls(input)
        val status = readLine(input).split(' ').getOrNull(1)?.toIntOrNull() ?: throw IOException("Not an HTTP answer")
        val headers = generateSequence { readLine(input).takeIf { it.isNotEmpty() } }
            .associate { it.substringBefore(':').lowercase(Locale.ROOT) to it.substringAfter(':').trim() }
        val body = when {
            headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true -> ChunkedInput(input)
            headers["content-length"] != null -> LimitedInput(input, headers.getValue("content-length").toLong())
            else -> input
        }
        return HttpAnswer(status, headers, socket, body.takeIf { isSecure } ?: requireNotRefused(status, body))
    }

    private fun requireNotTls(input: BufferedInputStream) {
        input.mark(HttpsRefusals.HEAD_PEEK)
        val head = input.readNBytesCompat(HttpsRefusals.HEAD_PEEK)
        input.reset()
        if (HttpsRefusals.isTlsRecord(head)) throw ShareException(ShareFailure.NEEDS_HTTPS)
    }

    /** Only a 400 is read ahead; the bytes read go back in front of the rest of the body. */
    private fun requireNotRefused(status: Int, body: InputStream): InputStream {
        if (status != BAD_REQUEST) return body
        val start = body.readNBytesCompat(HttpsRefusals.BODY_PEEK)
        if (HttpsRefusals.isRefusal(status, start.toString(Charsets.UTF_8))) throw ShareException(ShareFailure.NEEDS_HTTPS)
        return SequenceInputStream(ByteArrayInputStream(start), body)
    }

    private fun readLine(input: InputStream): String {
        val line = ByteArrayOutputStream()
        while (true) {
            val byte = input.read()
            if (byte < 0 || byte == '\n'.code) break
            if (byte != '\r'.code) line.write(byte)
        }
        return line.toString(Charsets.UTF_8.name())
    }

    private fun encodePath(path: String): String = path.split('/').joinToString("/") { part ->
        java.net.URLEncoder.encode(part, "UTF-8").replace("+", "%20").replace("%3A", ":")
    }

    /** The body of a chunked answer. */
    private inner class ChunkedInput(private val source: InputStream) : InputStream() {
        private var left = 0L
        private var isDone = false

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (isDone) return -1
            if (left == 0L) {
                left = readLine(source).substringBefore(';').trim().toLongOrNull(CHUNK_RADIX) ?: return -1.also { isDone = true }
                if (left == 0L) {
                    isDone = true
                    return -1
                }
            }
            val count = source.read(buffer, offset, minOf(length.toLong(), left).toInt())
            if (count < 0) return -1.also { isDone = true }
            left -= count
            if (left == 0L) readLine(source)
            return count
        }
    }

    private class LimitedInput(private val source: InputStream, private var left: Long) : InputStream() {
        override fun read(): Int = if (left <= 0) -1 else source.read().also { if (it >= 0) left-- }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (left <= 0) return -1
            val count = source.read(buffer, offset, minOf(length.toLong(), left).toInt())
            if (count > 0) left -= count
            return count
        }
    }

    private companion object {
        /** The platform's own trust (system and user certificates, the network security config), checked first. */
        val systemTrust: X509TrustManager by lazy {
            TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(null as KeyStore?) }
                .trustManagers.filterIsInstance<X509TrustManager>().first()
        }

        /** By [UntrustedCertificateException.isChanged]. */
        val UNTRUSTED_FAILURES = mapOf(false to ShareFailure.UNTRUSTED, true to ShareFailure.CERTIFICATE_CHANGED)

        const val TIMEOUT_MS = 20_000
        const val HTTP_PORT = 80
        const val HTTPS_PORT = 443
        const val CHUNK_RADIX = 16
        const val BAD_REQUEST = 400
    }
}
