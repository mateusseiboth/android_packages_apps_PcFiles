package org.lineageos.pcfiles.audiocd

import android.os.SystemClock
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import org.lineageos.pcfiles.core.AudioCds
import org.lineageos.pcfiles.core.AudioDisc
import org.lineageos.pcfiles.core.CdDaemon
import org.lineageos.pcfiles.core.DriveScan
import org.lineageos.pcfiles.shares.DaemonLink

/** pc-sharesd's audio CD requests (README, "Audio CDs"): one request per connection, like the mounts. */
object CdLink {
    private const val READ_TIMEOUT_MILLIS = 60_000
    private const val BUFFER_BYTES = 64 * 1024
    private const val MAX_LINE = 256

    /** Null when pc-sharesd cannot be reached or refuses. */
    fun scan(): DriveScan? {
        val answer = DaemonLink.ask(CdDaemon.buildList()) ?: return null
        return answer.takeIf { it.result.startsWith("OK") }?.let { CdDaemon.parseList(it.lines) }
    }

    fun eject(drive: String): Boolean = DaemonLink.ask(CdDaemon.buildEject(drive))?.result?.startsWith("OK") == true

    /** [count] sectors from [lba], read whole; a strict read that stops early throws. */
    fun read(drive: String, lba: Int, count: Int, isLenient: Boolean): ByteArray = stream(drive, lba, count, isLenient) { input ->
        val expected = count * AudioCds.SECTOR_BYTES
        val data = input.readNBytes(expected)
        if (data.size != expected) throw IOException("$drive: ${data.size} of $expected bytes at $lba")
        data
    }

    /** The PCM of [count] sectors from [lba] as a stream; it ends early when a strict read meets a bad sector. */
    fun <T> stream(drive: String, lba: Int, count: Int, isLenient: Boolean, use: (InputStream) -> T): T {
        val socket = DaemonLink.open(CdDaemon.buildRead(drive, lba, count, isLenient)) ?: throw IOException("pc-sharesd is not running")
        return socket.use {
            it.soTimeout = READ_TIMEOUT_MILLIS
            val input = BufferedInputStream(it.inputStream, BUFFER_BYTES)
            val line = readLine(input)
            CdDaemon.parseByteCount(line) ?: throw IOException("$drive: $line")
            use(input)
        }
    }

    private fun readLine(input: InputStream): String {
        val line = ByteArrayOutputStream()
        while (line.size() < MAX_LINE) {
            val byte = input.read()
            if (byte < 0 || byte == '\n'.code) break
            line.write(byte)
        }
        return line.toString(Charsets.UTF_8.name())
    }
}

/**
 * The audio CDs in the drives, asked again after [FRESH_MILLIS] or when a drive changed: the documents provider answers
 * every listing from here, so the drive is not read at each one.
 */
object AudioCdDrives {
    private const val FRESH_MILLIS = 10_000L

    private var cached: DriveScan? = null
    private var at = 0L

    @Synchronized
    fun scan(): DriveScan {
        val now = SystemClock.elapsedRealtime()
        cached?.takeIf { now - at < FRESH_MILLIS }?.let { return it }
        val found = CdLink.scan() ?: DriveScan(emptyList(), isSettling = false)
        cached = found
        at = now
        return found
    }

    fun discs(): List<AudioDisc> = scan().discs

    fun find(rootId: String): AudioDisc? = discs().firstOrNull { it.rootId == rootId }

    @Synchronized
    fun forget() {
        cached = null
    }
}
