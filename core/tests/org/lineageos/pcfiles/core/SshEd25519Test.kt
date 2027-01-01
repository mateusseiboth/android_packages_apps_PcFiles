package org.lineageos.pcfiles.core

import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SshEd25519Test {
    private val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private val rawPublic = pair.public.encoded.takeLast(SshEd25519.KEY_BYTES).toByteArray()
    private val rawPrivate = pair.private.encoded.takeLast(SshEd25519.KEY_BYTES).toByteArray()

    @Test
    fun x509OfRawKeyIsTheStandardEncoding() {
        assertArrayEquals(pair.public.encoded, SshEd25519.buildX509(rawPublic))
    }

    @Test
    fun x509KeyVerifiesWhatThePrivateKeySigned() {
        val message = "exchange hash".toByteArray()
        val signer = Signature.getInstance("Ed25519").apply { initSign(pair.private) }
        signer.update(message)
        val signature = signer.sign()
        val key = KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(SshEd25519.buildX509(rawPublic)))
        val verifier = Signature.getInstance("Ed25519").apply { initVerify(key) }
        verifier.update(message)
        assertTrue(verifier.verify(signature))
    }

    @Test
    fun pkcs8OfRawKeySigns() {
        val key = KeyFactory.getInstance("Ed25519").generatePrivate(PKCS8EncodedKeySpec(SshEd25519.buildPkcs8(rawPrivate)))
        val message = "login".toByteArray()
        val signer = Signature.getInstance("Ed25519").apply { initSign(key) }
        signer.update(message)
        val verifier = Signature.getInstance("Ed25519").apply { initVerify(pair.public) }
        verifier.update(message)
        assertTrue(verifier.verify(signer.sign()))
    }

    @Test
    fun rawSignatureDropsTheSshFraming() {
        val signature = ByteArray(64) { it.toByte() }
        val name = "ssh-ed25519".toByteArray()
        val framed = lengthOf(name.size) + name + lengthOf(signature.size) + signature
        assertArrayEquals(signature, SshEd25519.readRawSignature(framed))
    }

    @Test
    fun rawSignatureKeepsAnUnframedSignature() {
        val signature = ByteArray(64) { (it * 3).toByte() }
        assertArrayEquals(signature, SshEd25519.readRawSignature(signature))
    }

    private fun lengthOf(size: Int) = byteArrayOf((size ushr 24).toByte(), (size ushr 16).toByte(), (size ushr 8).toByte(), size.toByte())
}
