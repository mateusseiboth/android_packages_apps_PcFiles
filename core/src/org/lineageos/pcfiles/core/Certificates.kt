package org.lineageos.pcfiles.core

import java.net.Socket
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Locale
import javax.security.auth.x500.X500Principal
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedTrustManager
import javax.net.ssl.X509TrustManager

/** The SHA-256 fingerprint of a certificate as people compare it: the hex of its DER bytes, in pairs, with colons. */
object CertificateFingerprints {
    fun sha256(certificate: X509Certificate): String =
        MessageDigest.getInstance("SHA-256").digest(certificate.encoded).joinToString(":") { "%02X".format(it) }

    /** Colons and case do not matter when two fingerprints are compared. */
    fun isSame(one: String, other: String): Boolean = normalize(one) == normalize(other)

    private fun normalize(fingerprint: String): String = fingerprint.replace(":", "").uppercase(Locale.ROOT)
}

/**
 * What the person checks before trusting a server's certificate: where it was shown ([host] and [port]), its
 * fingerprint, whom it was issued to and when it is valid (milliseconds since the epoch).
 */
data class ServerCertificate(
    val host: String,
    val port: Int,
    val fingerprint: String,
    val subject: String,
    val validFrom: Long,
    val validUntil: Long,
) {
    /** host:port, with brackets around an IPv6 address. */
    val address: String get() = "${if (':' in host) "[$host]" else host}:$port"

    companion object {
        fun of(host: String, port: Int, certificate: X509Certificate) = ServerCertificate(
            host,
            port,
            CertificateFingerprints.sha256(certificate),
            certificate.subjectX500Principal.getName(X500Principal.RFC2253),
            certificate.notBefore.time,
            certificate.notAfter.time,
        )
    }
}

/**
 * A certificate neither the system nor a pin trusts. [isChanged]: a different certificate was trusted for this server
 * and port before, so the person is warned instead of just asked.
 */
class UntrustedCertificateException(val certificate: ServerCertificate, val isChanged: Boolean, cause: Throwable? = null) :
    CertificateException("Certificate ${certificate.fingerprint} of ${certificate.address} is not trusted", cause)

/**
 * The certificates the person trusted for one saved connection, one per server and port (a redirect may move the
 * connection to another port of the same server). Saved as lines "host port fingerprint".
 */
data class CertificatePins(val all: Map<Pair<String, Int>, String>) {
    fun pinFor(host: String, port: Int): String? = all[keyOf(host, port)]

    /** Trusts [certificate] for the server and port it was shown on, instead of what was trusted there before. */
    fun with(certificate: ServerCertificate) = CertificatePins(all + (keyOf(certificate.host, certificate.port) to certificate.fingerprint))

    /** After the connection moved to [host]: the pins of the old server no longer apply. */
    fun onlyHost(host: String) = CertificatePins(all.filterKeys { it.first == host.trim().lowercase(Locale.ROOT) })

    fun encode(): String = all.entries.joinToString("\n") { (key, fingerprint) -> "${key.first} ${key.second} $fingerprint" }

    companion object {
        val EMPTY = CertificatePins(emptyMap())
        private const val FIELDS = 3

        fun parse(text: String?): CertificatePins = CertificatePins(
            text.orEmpty().lines().mapNotNull { line ->
                val fields = line.trim().split(' ').takeIf { it.size == FIELDS } ?: return@mapNotNull null
                val port = fields[1].toIntOrNull() ?: return@mapNotNull null
                keyOf(fields[0], port) to fields[2]
            }.toMap(),
        )

        private fun keyOf(host: String, port: Int) = host.trim().lowercase(Locale.ROOT) to port
    }
}

/**
 * Trust for a server that may have a certificate of its own (self-signed, or not naming an IP address): the system
 * check first, exactly as without this class, and only when the system refuses, the fingerprint the person trusted
 * for [host] and [port] ([pinned]). Nothing else is ever accepted. A refusal is an [UntrustedCertificateException]
 * with what the person needs to decide; the last one is also kept in [rejection], for a TLS stack that drops the
 * cause.
 */
class PinnedTrustManager(
    private val system: X509TrustManager,
    private val host: String,
    private val port: Int,
    private val pinned: String?,
) : X509ExtendedTrustManager() {
    @Volatile var rejection: UntrustedCertificateException? = null
        private set

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) =
        withPinFallback(chain) { system.checkServerTrusted(chain, authType) }

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, socket: Socket?) =
        withPinFallback(chain) { (system as? X509ExtendedTrustManager)?.checkServerTrusted(chain, authType, socket) ?: system.checkServerTrusted(chain, authType) }

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, engine: SSLEngine?) =
        withPinFallback(chain) { (system as? X509ExtendedTrustManager)?.checkServerTrusted(chain, authType, engine) ?: system.checkServerTrusted(chain, authType) }

    /** After the handshake: a certificate that does not name the host ([isNamed] false) needs the pin too. */
    fun checkNamed(chain: Array<X509Certificate>, isNamed: Boolean) {
        if (isNamed) return
        requirePinned(chain, null)
    }

    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = system.checkClientTrusted(chain, authType)

    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String, socket: Socket?) = system.checkClientTrusted(chain, authType)

    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String, engine: SSLEngine?) = system.checkClientTrusted(chain, authType)

    override fun getAcceptedIssuers(): Array<X509Certificate> = system.acceptedIssuers

    private inline fun withPinFallback(chain: Array<X509Certificate>, systemCheck: () -> Unit) {
        try {
            systemCheck()
        } catch (error: CertificateException) {
            requirePinned(chain, error)
        }
    }

    private fun requirePinned(chain: Array<X509Certificate>, cause: CertificateException?) {
        val leaf = chain.firstOrNull() ?: throw cause ?: CertificateException("No certificate")
        val shown = ServerCertificate.of(host, port, leaf)
        if (pinned != null && CertificateFingerprints.isSame(pinned, shown.fingerprint)) return
        val refused = UntrustedCertificateException(shown, isChanged = pinned != null, cause)
        rejection = refused
        throw refused
    }
}
