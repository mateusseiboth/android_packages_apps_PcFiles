package org.lineageos.pcfiles.core

/**
 * Ed25519 keys and signatures as SSH sends them, turned into what Android's crypto provider (Conscrypt) reads.
 * Conscrypt's EdDSA key factory takes only encoded keys (X.509 or PKCS#8), not the EdECPublicKeySpec JSch builds,
 * so an ssh-ed25519 server key (OpenSSH's first choice, Fedora's default) failed every login.
 */
object SshEd25519 {
    const val KEY_BYTES = 32
    private const val LENGTH_BYTES = 4
    private const val BYTE_MASK = 0xFF
    private const val SSH_NAME = "ssh-ed25519"

    /** SubjectPublicKeyInfo of RFC 8410: the algorithm id 1.3.101.112, then the 32 bytes of the key. */
    private val X509_PREFIX = bytesOf(0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00)

    /** PrivateKeyInfo of RFC 8410: version 0, the algorithm id, then the 32 byte seed as an octet string. */
    private val PKCS8_PREFIX = bytesOf(0x30, 0x2e, 0x02, 0x01, 0x00, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x04, 0x22, 0x04, 0x20)

    fun buildX509(rawKey: ByteArray): ByteArray = X509_PREFIX + requireKey(rawKey)

    fun buildPkcs8(rawKey: ByteArray): ByteArray = PKCS8_PREFIX + requireKey(rawKey)

    /** The 64 signature bytes: an SSH signature blob ("ssh-ed25519", then the bytes) or already bare. */
    fun readRawSignature(blob: ByteArray): ByteArray {
        val name = readField(blob, 0) ?: return blob
        if (String(name, Charsets.UTF_8) != SSH_NAME) return blob
        return readField(blob, LENGTH_BYTES + name.size) ?: blob
    }

    private fun requireKey(rawKey: ByteArray): ByteArray {
        require(rawKey.size == KEY_BYTES) { "Ed25519 key of ${rawKey.size} bytes" }
        return rawKey
    }

    /** A length-prefixed field of the SSH wire format, or null when the bytes do not hold one there. */
    private fun readField(bytes: ByteArray, offset: Int): ByteArray? {
        if (bytes.size < offset + LENGTH_BYTES) return null
        val length = (0 until LENGTH_BYTES).fold(0L) { value, i -> (value shl Byte.SIZE_BITS) or (bytes[offset + i].toLong() and 0xFFL) }
        val start = offset + LENGTH_BYTES
        if (length > bytes.size - start) return null
        return bytes.copyOfRange(start, start + length.toInt())
    }

    private fun bytesOf(vararg values: Int) = ByteArray(values.size) { (values[it] and BYTE_MASK).toByte() }
}
