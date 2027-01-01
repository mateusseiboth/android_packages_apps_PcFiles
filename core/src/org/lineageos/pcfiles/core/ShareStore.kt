package org.lineageos.pcfiles.core

import java.io.Closeable
import java.io.File
import java.io.IOException

/** One item of a remote folder. [modified] is epoch milliseconds. */
data class RemoteItem(val name: String, val isDirectory: Boolean, val size: Long, val modified: Long)

/**
 * A remote file system as [FuseServer] needs it: whole paths from the share's root ("/" and "/a/b"), one call
 * at a time (a store serializes its own connection). Failures are IOExceptions; [FileNotFoundException] means
 * the item is not there.
 */
interface ShareStore : Closeable {
    /** Null when the item does not exist. */
    fun stat(path: String): RemoteItem?

    fun list(path: String): List<RemoteItem>

    fun makeDirectory(path: String)

    fun delete(path: String, isDirectory: Boolean)

    fun rename(from: String, to: String)

    /** Up to [length] bytes from [offset]; fewer only at the end of the file. */
    fun read(path: String, offset: Long, length: Int): ByteArray

    /** Replaces the file with the content of [source]. */
    fun write(path: String, source: File)

    /**
     * False while the size of the file is not known (a provider's virtual document before it is exported): the
     * kernel then reads it to the end instead of stopping at the size it was told.
     */
    fun isSizeKnown(path: String): Boolean = true
}

/**
 * Failures a store reports for the person: what the server said is not shown. [certificate]: the server's TLS
 * certificate the person may trust ([ShareFailure.UNTRUSTED] or [ShareFailure.CERTIFICATE_CHANGED]).
 */
class ShareException(
    val failure: ShareFailure,
    message: String? = null,
    cause: Throwable? = null,
    val certificate: ServerCertificate? = null,
) : IOException(message, cause)
