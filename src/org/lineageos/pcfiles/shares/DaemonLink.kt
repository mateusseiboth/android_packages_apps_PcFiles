package org.lineageos.pcfiles.shares

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.SystemProperties
import java.io.FileDescriptor
import java.io.IOException

/** What pc-sharesd answered: its lines, and the descriptor that came with them (a FUSE mount). */
class DaemonAnswer(val lines: List<String>, val descriptor: FileDescriptor?) {
    val result: String get() = lines.lastOrNull { it.startsWith("OK") || it.startsWith("ERR") }.orEmpty()
}

/** One request per connection to /dev/socket/pc_sharesd, started with ctl.start when it is not running. */
object DaemonLink {
    private const val SERVICE = "pc_sharesd"
    private const val TRIES = 25
    private const val WAIT_MS = 200L
    private const val BUFFER_BYTES = 8192

    /** Null when the service cannot be reached. */
    fun ask(request: String, startIfNeeded: Boolean = true): DaemonAnswer? {
        val socket = connect(startIfNeeded) ?: return null
        return socket.use { read(it, request) }
    }

    /**
     * A connection that already sent [request], for an answer that is not only lines (CD_READ's audio): the caller reads
     * it and closes the socket. Null when the service cannot be reached.
     */
    fun open(request: String, startIfNeeded: Boolean = true): LocalSocket? {
        val socket = connect(startIfNeeded) ?: return null
        return try {
            socket.outputStream.write(request.toByteArray(Charsets.UTF_8))
            socket.outputStream.flush()
            socket
        } catch (_: IOException) {
            socket.close()
            null
        }
    }

    private fun read(socket: LocalSocket, request: String): DaemonAnswer? = try {
        socket.outputStream.write(request.toByteArray(Charsets.UTF_8))
        socket.outputStream.flush()
        val text = StringBuilder()
        var descriptor: FileDescriptor? = null
        val buffer = ByteArray(BUFFER_BYTES)
        while (true) {
            val count = socket.inputStream.read(buffer)
            if (count < 0) break
            text.append(String(buffer, 0, count, Charsets.UTF_8))
            descriptor = descriptor ?: socket.ancillaryFileDescriptors?.firstOrNull()
        }
        DaemonAnswer(text.lines().filter { it.isNotBlank() }, descriptor)
    } catch (_: IOException) {
        null
    }

    private fun connect(startIfNeeded: Boolean): LocalSocket? {
        tryConnect()?.let { return it }
        if (!startIfNeeded) return null
        SystemProperties.set("ctl.start", SERVICE)
        repeat(TRIES) {
            Thread.sleep(WAIT_MS)
            tryConnect()?.let { return it }
        }
        return null
    }

    private fun tryConnect(): LocalSocket? {
        val socket = LocalSocket()
        return try {
            socket.connect(LocalSocketAddress(SERVICE, LocalSocketAddress.Namespace.RESERVED))
            socket
        } catch (_: IOException) {
            socket.close()
            null
        }
    }
}
