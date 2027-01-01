package org.lineageos.pcfiles.shares

import com.jcraft.jsch.SignatureEdDSA
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import org.lineageos.pcfiles.core.SshEd25519
import org.lineageos.pcfiles.core.android.annotation.Keep

/**
 * JSch's ssh-ed25519 signature on Android: the key goes to Conscrypt encoded ([SshEd25519]), the form its EdDSA
 * key factory accepts. JSch creates it by name (SftpStore registers it), so R8 has to keep it.
 */
@Keep
class SshEd25519Signature : SignatureEdDSA {
    private lateinit var signature: Signature
    private lateinit var keys: KeyFactory

    override fun init() {
        signature = Signature.getInstance(ALGORITHM)
        keys = KeyFactory.getInstance(ALGORITHM)
    }

    override fun setPubKey(y_arr: ByteArray) = signature.initVerify(keys.generatePublic(X509EncodedKeySpec(SshEd25519.buildX509(y_arr))))

    override fun setPrvKey(bytes: ByteArray) = signature.initSign(keys.generatePrivate(PKCS8EncodedKeySpec(SshEd25519.buildPkcs8(bytes))))

    override fun update(H: ByteArray) = signature.update(H)

    override fun verify(sig: ByteArray): Boolean = signature.verify(SshEd25519.readRawSignature(sig))

    override fun sign(): ByteArray = signature.sign()

    private companion object {
        const val ALGORITHM = "Ed25519"
    }
}
