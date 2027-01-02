package org.lineageos.pcfiles.core

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** One audio track of a CD: its number, first sector (LBA) and length in sectors, and its CD-Text when the disc has it. */
data class CdTrack(val number: Int, val start: Int, val sectors: Int, val title: String = "", val performer: String = "") {
    val pcmBytes: Long get() = sectors.toLong() * AudioCds.SECTOR_BYTES
    val seconds: Long get() = sectors.toLong() / AudioCds.SECTORS_PER_SECOND
}

/**
 * An audio CD in a drive ("sr0"): its audio tracks, the disc's CD-Text, and its FreeDB id, which tells one disc from
 * another in the same drive (README, "Audio CDs").
 */
data class AudioDisc(
    val drive: String,
    val discId: String,
    val tracks: List<CdTrack>,
    val album: String = "",
    val performer: String = "",
) {
    /** The documents provider's root id, and the document id of the disc's folder. */
    val rootId: String get() = "$drive.$discId"
    val seconds: Long get() = tracks.sumOf { it.sectors.toLong() } / AudioCds.SECTORS_PER_SECOND

    fun track(number: Int): CdTrack? = tracks.firstOrNull { it.number == number }
}

/** What CD_LIST found: the audio discs, and whether a drive is still reading a disc it was just given. */
data class DriveScan(val discs: List<AudioDisc>, val isSettling: Boolean)

object AudioCds {
    const val AUTHORITY = "org.lineageos.pcfiles.audiocd"
    const val SECTOR_BYTES = 2352
    const val SECTORS_PER_SECOND = 75
    const val SAMPLE_RATE = 44_100
    const val CHANNELS = 2
    const val BITS = 16
    const val FRAME_BYTES = CHANNELS * BITS / 8
    const val WAV_MIME = "audio/x-wav"

    /** A track's document id under its disc's ("sr0.8a0b2c0c/3"), and back. */
    fun trackDocument(disc: AudioDisc, track: CdTrack): String = "${disc.rootId}/${track.number}"

    fun rootOf(documentId: String): String = documentId.substringBefore('/')

    fun trackOf(documentId: String): Int? = documentId.substringAfter('/', "").toIntOrNull()

    /** "3:07", or "1:02:45" past an hour. */
    fun formatDuration(seconds: Long): String {
        val (hours, minutes, rest) = Triple(seconds / 3600, seconds / 60 % 60, seconds % 60)
        return if (hours > 0) "%d:%02d:%02d".format(hours, minutes, rest) else "%d:%02d".format(minutes, rest)
    }
}

/** The audio CD requests of pc-sharesd (README, "Audio CDs"). Values are percent-coded UTF-8. */
object CdDaemon {
    private val SETTLING_STATES = setOf("busy")

    fun buildList(): String = "CD_LIST\n"

    /** [isLenient]: a sector that does not read comes as silence (playback) instead of ending the answer (ripping). */
    fun buildRead(drive: String, lba: Int, count: Int, isLenient: Boolean): String =
        "CD_READ drive=$drive lba=$lba count=$count lenient=${if (isLenient) 1 else 0}\n"

    fun buildEject(drive: String): String = "CD_EJECT drive=$drive\n"

    /** "OK bytes=N": the length of the PCM that follows; null for an error. */
    fun parseByteCount(line: String): Long? =
        line.takeIf { it.startsWith("OK") }?.let { fieldsOf(it)["bytes"]?.toLongOrNull() }

    /** The DRIVE, DISC, TRACK and TEXT lines of a CD_LIST answer. */
    fun parseList(lines: List<String>): DriveScan {
        val parsed = lines.map { line -> line.substringBefore(' ') to fieldsOf(line) }
        val byKind = parsed.groupBy({ it.first }, { it.second })
        val isSettling = byKind["DRIVE"].orEmpty().any { it["state"] in SETTLING_STATES }
        val discs = byKind["DISC"].orEmpty().mapNotNull { disc ->
            val drive = disc["drive"].orEmpty()
            val leadout = disc["leadout"]?.toIntOrNull() ?: return@mapNotNull null
            buildDisc(drive, leadout, byKind["TRACK"].orEmpty().filter { it["drive"] == drive }, byKind["TEXT"].orEmpty().filter { it["drive"] == drive })
        }
        return DriveScan(discs.sortedBy { it.drive }, isSettling)
    }

    private fun buildDisc(drive: String, leadout: Int, trackLines: List<Map<String, String>>, textLines: List<Map<String, String>>): AudioDisc? {
        val texts = textLines.associateBy { it["track"]?.toIntOrNull() ?: -1 }
        val all = trackLines.mapNotNull { line ->
            val number = line["number"]?.toIntOrNull() ?: return@mapNotNull null
            val start = line["start"]?.toIntOrNull() ?: return@mapNotNull null
            Triple(number, start, line)
        }
        val tracks = all.filter { (_, _, line) -> line["audio"] == "1" && (line["sectors"]?.toIntOrNull() ?: 0) > 0 }.map { (number, start, line) ->
            CdTrack(number, start, line.getValue("sectors").toInt(), texts[number]?.get("title").orEmpty(), texts[number]?.get("performer").orEmpty())
        }
        if (tracks.isEmpty()) return null
        val discId = DiscIds.freedb(all.map { it.second }, leadout)
        return AudioDisc(drive, discId, tracks, texts[0]?.get("title").orEmpty(), texts[0]?.get("performer").orEmpty())
    }

    private fun fieldsOf(line: String): Map<String, String> = line.trim().split(' ').drop(1).associate {
        it.substringBefore('=') to (PercentCoding.decode(it.substringAfter('=', "")) ?: "")
    }
}

object DiscIds {
    private const val LEAD_IN = 150

    /**
     * The FreeDB (CDDB) id of a disc from the first sector of every track, data tracks too, and the lead-out: the same
     * disc always has the same id, another disc almost never does.
     */
    fun freedb(starts: List<Int>, leadout: Int): String {
        if (starts.isEmpty()) return "00000000"
        val seconds = { lba: Int -> (lba + LEAD_IN) / AudioCds.SECTORS_PER_SECOND }
        val digits = starts.sumOf { start -> seconds(start).toString().sumOf { it - '0' } }
        val length = seconds(leadout) - seconds(starts.first())
        val id = (digits % 255).toLong() shl 24 or (length.toLong() shl 8) or starts.size.toLong()
        return "%08x".format(id and 0xFFFFFFFFL)
    }
}

/** Names of an audio CD's files and of the folder a rip goes to. */
object CdNames {
    /** "01 Title.wav" with CD-Text, else "Track 01.wav" ([trackWord] is "Track" in the user's language). */
    fun track(track: CdTrack, trackWord: String, extension: String): String {
        val number = "%02d".format(track.number)
        val base = track.title.trim().takeIf { it.isNotEmpty() }?.let { "$number $it" } ?: "$trackWord $number"
        return DocumentNames.sanitize("$base.$extension")
    }

    /** The disc's title: its CD-Text album, else [fallback] ("Audio CD"). */
    fun title(disc: AudioDisc, fallback: String): String = disc.album.trim().ifEmpty { fallback }

    /** The rip's folder in Music: the album ("Performer - Album" when CD-Text names both), else [fallback] ("Audio CD 2027-01-02"). */
    fun ripFolder(disc: AudioDisc, fallback: String): String {
        val album = disc.album.trim()
        val performer = disc.performer.trim()
        val name = album.takeIf { it.isNotEmpty() }?.let { if (performer.isEmpty()) it else "$performer - $it" } ?: fallback
        return DocumentNames.sanitize(name)
    }

    /** The FLAC tags of a track (Vorbis comments). */
    fun tags(disc: AudioDisc, track: CdTrack, title: String, album: String): List<Pair<String, String>> = listOfNotNull(
        "TITLE" to title,
        "ALBUM" to album,
        "TRACKNUMBER" to track.number.toString(),
        "TRACKTOTAL" to disc.tracks.size.toString(),
        track.performer.trim().ifEmpty { disc.performer.trim() }.takeIf { it.isNotEmpty() }?.let { "ARTIST" to it },
        disc.performer.trim().takeIf { it.isNotEmpty() }?.let { "ALBUMARTIST" to it },
    )
}

/** The 44-byte header of a WAV file of CD audio: PCM, 44.1 kHz, 16-bit, stereo. */
object WavHeader {
    const val BYTES = 44

    fun build(dataBytes: Long): ByteArray = ByteBuffer.allocate(BYTES).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("RIFF".toByteArray(Charsets.US_ASCII))
        putInt((36 + dataBytes).toInt())
        put("WAVEfmt ".toByteArray(Charsets.US_ASCII))
        putInt(16)
        putShort(1)
        putShort(AudioCds.CHANNELS.toShort())
        putInt(AudioCds.SAMPLE_RATE)
        putInt(AudioCds.SAMPLE_RATE * AudioCds.FRAME_BYTES)
        putShort(AudioCds.FRAME_BYTES.toShort())
        putShort(AudioCds.BITS.toShort())
        put("data".toByteArray(Charsets.US_ASCII))
        putInt(dataBytes.toInt())
    }.array()
}

/**
 * A track as a WAV file, read at any offset: the header, then the track's PCM, which [fetch] reads from the disc by
 * sector (first LBA, count) a chunk at a time. The last chunk stays for the reads that follow, which a player makes in
 * small pieces.
 */
class WavTrack(private val track: CdTrack, private val fetch: (Int, Int) -> ByteArray) {
    private val header = WavHeader.build(track.pcmBytes)
    private var chunkStart = 0
    private var chunk = ByteArray(0)

    val size: Long = WavHeader.BYTES + track.pcmBytes

    /** Fills [into] from [offset] with up to [length] bytes; the count, 0 at the end. */
    @Synchronized
    fun read(offset: Long, length: Int, into: ByteArray): Int {
        if (offset < 0 || offset >= size || length <= 0) return 0
        val count = minOf(length.toLong(), size - offset, into.size.toLong()).toInt()
        var done = 0
        while (done < count) {
            val position = offset + done
            done += if (position < WavHeader.BYTES) copyHeader(position.toInt(), count - done, into, done) else copyPcm(position - WavHeader.BYTES, count - done, into, done)
        }
        return count
    }

    private fun copyHeader(position: Int, wanted: Int, into: ByteArray, at: Int): Int {
        val count = minOf(wanted, WavHeader.BYTES - position)
        System.arraycopy(header, position, into, at, count)
        return count
    }

    private fun copyPcm(position: Long, wanted: Int, into: ByteArray, at: Int): Int {
        val sector = (position / AudioCds.SECTOR_BYTES).toInt()
        val chunkSectors = chunk.size / AudioCds.SECTOR_BYTES
        if (sector < chunkStart || sector >= chunkStart + chunkSectors) load(sector)
        val inChunk = (position - chunkStart.toLong() * AudioCds.SECTOR_BYTES).toInt()
        val count = minOf(wanted, chunk.size - inChunk)
        System.arraycopy(chunk, inChunk, into, at, count)
        return count
    }

    private fun load(sector: Int) {
        val count = minOf(CHUNK_SECTORS, track.sectors - sector)
        val data = fetch(track.start + sector, count)
        if (data.size != count * AudioCds.SECTOR_BYTES) throw IOException("Track ${track.number}: ${data.size} of ${count * AudioCds.SECTOR_BYTES} bytes")
        chunk = data
        chunkStart = sector
    }

    private companion object {
        /** Two seconds of audio per request to the drive. */
        const val CHUNK_SECTORS = 2 * AudioCds.SECTORS_PER_SECOND
    }
}

/**
 * The header of a FLAC file from Android's FLAC encoder. The encoder's codec config is "fLaC", STREAMINFO and libFLAC's
 * own VORBIS_COMMENT; the file gets that STREAMINFO with the track's length in it (the encoder cannot go back to write
 * it) and a VORBIS_COMMENT with the track's tags. The encoded frames follow as they come.
 */
object FlacHeader {
    private const val MAGIC = "fLaC"
    private const val STREAMINFO = 0
    private const val VORBIS_COMMENT = 4
    private const val STREAMINFO_BYTES = 34
    private const val TOTAL_SAMPLES_AT = 10
    private const val TOTAL_SAMPLES_MASK = (1L shl 36) - 1
    private const val LAST_BLOCK = 0x80
    private const val DEFAULT_VENDOR = "libFLAC"

    private class Block(val type: Int, val data: ByteArray)

    fun build(codecConfig: ByteArray, totalSamples: Long, tags: List<Pair<String, String>>): ByteArray {
        if (codecConfig.size < 4 || String(codecConfig, 0, 4, Charsets.US_ASCII) != MAGIC) throw IOException("Not a FLAC header")
        val blocks = readBlocks(codecConfig)
        val info = blocks.firstOrNull { it.type == STREAMINFO && it.data.size == STREAMINFO_BYTES }?.data?.copyOf()
            ?: throw IOException("FLAC header without STREAMINFO")
        writeTotalSamples(info, totalSamples)
        val vendor = blocks.firstOrNull { it.type == VORBIS_COMMENT }?.let(::readVendor) ?: DEFAULT_VENDOR
        val comment = buildComment(vendor, tags)
        return ByteArrayOutputStream().apply {
            write(MAGIC.toByteArray(Charsets.US_ASCII))
            write(blockHeader(STREAMINFO, info.size, isLast = false))
            write(info)
            write(blockHeader(VORBIS_COMMENT, comment.size, isLast = true))
            write(comment)
        }.toByteArray()
    }

    private fun readBlocks(config: ByteArray): List<Block> {
        val blocks = mutableListOf<Block>()
        var at = 4
        while (at + 4 <= config.size) {
            val flags = config[at].toInt() and 0xFF
            val length = (config[at + 1].toInt() and 0xFF shl 16) or (config[at + 2].toInt() and 0xFF shl 8) or (config[at + 3].toInt() and 0xFF)
            if (at + 4 + length > config.size) break
            blocks += Block(flags and 0x7F, config.copyOfRange(at + 4, at + 4 + length))
            at += 4 + length
            if (flags and LAST_BLOCK != 0) break
        }
        return blocks
    }

    /** The low 36 bits of the 64 bits after the frame sizes: sample rate (20), channels (3), bits (5), total samples (36). */
    private fun writeTotalSamples(info: ByteArray, totalSamples: Long) {
        val buffer = ByteBuffer.wrap(info)
        val packed = buffer.getLong(TOTAL_SAMPLES_AT)
        buffer.putLong(TOTAL_SAMPLES_AT, (packed and TOTAL_SAMPLES_MASK.inv()) or (totalSamples and TOTAL_SAMPLES_MASK))
    }

    private fun readVendor(block: Block): String? {
        if (block.data.size < 4) return null
        val length = ByteBuffer.wrap(block.data).order(ByteOrder.LITTLE_ENDIAN).getInt(0)
        if (length < 0 || 4 + length > block.data.size) return null
        return String(block.data, 4, length, Charsets.UTF_8)
    }

    private fun buildComment(vendor: String, tags: List<Pair<String, String>>): ByteArray {
        val entries = listOf(vendor.toByteArray(Charsets.UTF_8)) + tags.map { (key, value) -> "$key=$value".toByteArray(Charsets.UTF_8) }
        val buffer = ByteBuffer.allocate(entries.sumOf { 4 + it.size } + 4).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(entries.first().size).put(entries.first())
        buffer.putInt(tags.size)
        entries.drop(1).forEach { buffer.putInt(it.size).put(it) }
        return buffer.array()
    }

    private fun blockHeader(type: Int, length: Int, isLast: Boolean): ByteArray = byteArrayOf(
        ((if (isLast) LAST_BLOCK else 0) or type).toByte(),
        (length shr 16).toByte(),
        (length shr 8).toByte(),
        length.toByte(),
    )
}
