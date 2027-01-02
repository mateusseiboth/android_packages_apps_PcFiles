package org.lineageos.pcfiles.shares

import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import com.jcraft.jsch.SftpException
import com.jcraft.jsch.UserInfo
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Base64
import org.lineageos.pcfiles.core.RemoteItem
import org.lineageos.pcfiles.core.ShareConnection
import org.lineageos.pcfiles.core.ShareException
import org.lineageos.pcfiles.core.ShareFailure
import org.lineageos.pcfiles.core.ShareStore

/**
 * SFTP over SSH (JSch). Password or keyboard-interactive login. The server's key is remembered the first time and
 * every later connection has to show the same one; a different key stops the login before the password is sent.
 */
class SftpStore private constructor(private val session: Session, private val channel: ChannelSftp, private val base: String) : ShareStore {
    private val lock = Any()

    override fun stat(path: String): RemoteItem? = synchronized(lock) {
        try {
            channel.stat(remote(path)).let { RemoteItem(name(path), it.isDir, it.size, it.mTime * MILLIS) }
        } catch (error: SftpException) {
            if (error.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) null else throw IOException(error)
        }
    }

    override fun list(path: String): List<RemoteItem> = synchronized(lock) {
        try {
            channel.ls(remote(path)).filterIsInstance<ChannelSftp.LsEntry>()
                .filterNot { it.filename == "." || it.filename == ".." }
                .map { RemoteItem(it.filename, it.attrs.isDir, it.attrs.size, it.attrs.mTime * MILLIS) }
        } catch (error: SftpException) {
            throw asIo(error, path)
        }
    }

    override fun makeDirectory(path: String) = run(path) { channel.mkdir(remote(path)) }

    override fun delete(path: String, isDirectory: Boolean) =
        run(path) { if (isDirectory) channel.rmdir(remote(path)) else channel.rm(remote(path)) }

    override fun rename(from: String, to: String) = run(from) { channel.rename(remote(from), remote(to)) }

    override fun read(path: String, offset: Long, length: Int): ByteArray = synchronized(lock) {
        try {
            channel.get(remote(path), null, offset).use { input ->
                val buffer = ByteArray(length)
                var done = 0
                while (done < length) {
                    val count = input.read(buffer, done, length - done)
                    if (count < 0) break
                    done += count
                }
                buffer.copyOf(done)
            }
        } catch (error: SftpException) {
            throw asIo(error, path)
        }
    }

    override fun write(path: String, source: File) = run(path) {
        FileInputStream(source).use { channel.put(it, remote(path), ChannelSftp.OVERWRITE) }
    }

    override fun close() {
        channel.disconnect()
        session.disconnect()
    }

    private inline fun run(path: String, action: () -> Unit) = synchronized(lock) {
        try {
            action()
        } catch (error: SftpException) {
            throw asIo(error, path)
        }
    }

    private fun remote(path: String): String = (base + path).ifEmpty { "/" }

    private fun name(path: String): String = path.trimEnd('/').substringAfterLast('/').ifEmpty { "/" }

    private fun asIo(error: SftpException, path: String): IOException = when (error.id) {
        ChannelSftp.SSH_FX_NO_SUCH_FILE -> FileNotFoundException(path)
        ChannelSftp.SSH_FX_PERMISSION_DENIED -> ShareException(ShareFailure.DENIED, cause = error)
        else -> IOException(error)
    }

    /** The host key the first connection saw, kept in the preferences; [isKnown] tells the session how strict to be. */
    // JSch calls these with null arguments (getHostKey(host, null) in send_kexinit), so every parameter is nullable.
    private class RememberedKey(private val saved: String?, private val onSave: (String) -> Unit) : HostKeyRepository {
        override fun check(host: String?, key: ByteArray?): Int = when {
            saved == null || key == null -> HostKeyRepository.NOT_INCLUDED
            saved == Base64.getEncoder().encodeToString(key) -> HostKeyRepository.OK
            else -> HostKeyRepository.CHANGED
        }

        override fun add(hostkey: HostKey?, ui: UserInfo?) {
            hostkey?.key?.let(onSave)
        }

        override fun remove(host: String?, type: String?) = Unit

        override fun remove(host: String?, type: String?, key: ByteArray?) = Unit

        override fun getKnownHostsRepositoryID(): String = "pcfiles"

        override fun getHostKey(): Array<HostKey> = emptyArray()

        override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()
    }

    companion object {
        private const val MILLIS = 1000L
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val KEEP_ALIVE_MS = 15_000

        init {
            // JSch's own ssh-ed25519 check builds a key Android's provider refuses; this one hands it over encoded.
            JSch.setConfig("ssh-ed25519", SshEd25519Signature::class.java.name)
        }

        fun open(connection: ShareConnection, password: String, repository: ShareRepository): SftpStore {
            val jsch = JSch()
            val saved = repository.hostKey(connection.id)
            jsch.hostKeyRepository = RememberedKey(saved) { repository.saveHostKey(connection.id, it) }
            val session = jsch.getSession(connection.user.ifEmpty { "anonymous" }, connection.host, connection.effectivePort)
            session.setPassword(password)
            session.setConfig("StrictHostKeyChecking", if (saved == null) "no" else "yes")
            session.setConfig("PreferredAuthentications", "password,keyboard-interactive")
            session.setServerAliveInterval(KEEP_ALIVE_MS)
            try {
                session.connect(CONNECT_TIMEOUT_MS)
                val channel = session.openChannel("sftp") as ChannelSftp
                channel.connect(CONNECT_TIMEOUT_MS)
                val base = connection.path.trim().trimEnd('/').let { if (it.isEmpty() || it.startsWith("/")) it else "/$it" }
                return SftpStore(session, channel, base)
            } catch (error: JSchException) {
                session.disconnect()
                throw ShareException(failureOf(error), cause = error)
            }
        }

        private fun failureOf(error: JSchException): ShareFailure {
            val message = error.message.orEmpty()
            return when {
                "Auth" in message || "auth" in message -> ShareFailure.DENIED
                "HostKey" in message || "host key" in message -> ShareFailure.HOST_KEY_CHANGED
                error.cause is UnknownHostException || error.cause is ConnectException || error.cause is SocketTimeoutException ||
                    "timeout" in message || "refused" in message -> ShareFailure.UNREACHABLE
                else -> ShareFailure.FAILED
            }
        }
    }
}
