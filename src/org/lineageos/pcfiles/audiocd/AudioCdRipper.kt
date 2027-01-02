package org.lineageos.pcfiles.audiocd

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import org.lineageos.pcfiles.JobContext
import org.lineageos.pcfiles.JobOutcome
import org.lineageos.pcfiles.core.AudioCds
import org.lineageos.pcfiles.core.AudioDisc
import org.lineageos.pcfiles.core.CdNames
import org.lineageos.pcfiles.core.CdTrack
import org.lineageos.pcfiles.core.ConflictNames
import org.lineageos.pcfiles.core.FlacHeader
import org.lineageos.pcfiles.core.TransferError
import org.lineageos.pcfiles.core.TransferFailure
import org.lineageos.pcfiles.core.TransferProgress

/** The words a rip puts in names: "Track" and the folder of a disc without CD-Text ("Audio CD 2027-01-02"). */
data class RipTexts(val trackWord: String, val folderFallback: String)

/**
 * "Rip to Music" (README, "Audio CDs"): every track of a disc as FLAC in its own folder of Music, encoded by Android's
 * FLAC encoder (MediaCodec) from the PCM pc-sharesd reads strictly (a sector that does not read fails the track instead
 * of leaving a gap). A track is written as ".part" and renamed when it is complete, so the media store only sees
 * whole files; a failed or cancelled track leaves nothing behind.
 */
class AudioCdRipper(private val disc: AudioDisc, private val texts: RipTexts) {
    fun rip(musicDir: String, job: JobContext): JobOutcome {
        val name = ConflictNames.keepBoth(CdNames.ripFolder(disc, texts.folderFallback), true) { File(musicDir, it).exists() }
        val folder = File(musicDir, name)
        if (!folder.mkdirs()) return JobOutcome(errors = listOf(TransferError(folder.path, TransferFailure.IO, "mkdirs", musicDir)))
        val total = disc.tracks.sumOf { it.pcmBytes }
        var done = 0L
        val errors = mutableListOf<TransferError>()
        disc.tracks.forEachIndexed { index, track ->
            if (job.cancel.isCancelled) return@forEachIndexed
            val file = File(folder, CdNames.track(track, texts.trackWord, FLAC_EXTENSION))
            val progress = { bytes: Long -> job.progress.onProgress(TransferProgress(done + bytes, total, index, disc.tracks.size, file.name)) }
            runCatching { ripTrack(track, file, CdNames.title(disc, name), job, progress) }.onFailure { error ->
                Log.w(TAG, "Rip of track ${track.number}: ${error.message}")
                if (!job.cancel.isCancelled) errors += TransferError(file.path, TransferFailure.IO, error.message)
            }
            done += track.pcmBytes
        }
        job.progress.onProgress(TransferProgress(total, total, disc.tracks.size, disc.tracks.size, folder.name))
        if (folder.list().isNullOrEmpty()) folder.delete()
        return JobOutcome(
            select = listOf(folder.path).filter { File(it).exists() },
            errors = errors,
            isCancelled = job.cancel.isCancelled,
            changedFolders = setOf(musicDir, folder.path),
        )
    }

    private fun ripTrack(track: CdTrack, file: File, album: String, job: JobContext, onBytes: (Long) -> Unit) {
        val part = File(file.path + PART_SUFFIX)
        val title = track.title.trim().ifEmpty { "${texts.trackWord} %02d".format(track.number) }
        try {
            CdLink.stream(disc.drive, track.start, track.sectors, isLenient = false) { input ->
                FileOutputStream(part).use { output ->
                    val header = { config: ByteArray -> FlacHeader.build(config, track.pcmBytes / AudioCds.FRAME_BYTES, CdNames.tags(disc, track, title, album)) }
                    val read = FlacEncoder(header).encode(input, output, job, onBytes)
                    if (read != track.pcmBytes) throw IOException("Track ${track.number}: read $read of ${track.pcmBytes} bytes")
                }
            }
            if (!part.renameTo(file)) throw IOException("Cannot rename ${part.name}")
        } finally {
            part.delete()
        }
    }

    private companion object {
        const val TAG = "PcFiles"
        const val FLAC_EXTENSION = "flac"
        const val PART_SUFFIX = ".part"
    }
}

/**
 * One track through MediaCodec's FLAC encoder. The codec config (BUFFER_FLAG_CODEC_CONFIG, or csd-0 of the output
 * format) becomes the file's header through [header] before the first frame; the frames follow as they come.
 */
private class FlacEncoder(private val header: (ByteArray) -> ByteArray) {
    private var config: ByteArray? = null
    private var hasHeader = false

    /** The PCM bytes read from [input]. */
    fun encode(input: InputStream, output: OutputStream, job: JobContext, onBytes: (Long) -> Unit): Long {
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_FLAC)
        try {
            codec.configure(buildFormat(), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            return pump(codec, input, output, job, onBytes)
        } finally {
            runCatching { codec.stop() }
            codec.release()
        }
    }

    private fun buildFormat(): MediaFormat =
        MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_FLAC, AudioCds.SAMPLE_RATE, AudioCds.CHANNELS).apply {
            setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            setInteger(MediaFormat.KEY_FLAC_COMPRESSION_LEVEL, COMPRESSION_LEVEL)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, INPUT_BYTES)
        }

    private fun pump(codec: MediaCodec, input: InputStream, output: OutputStream, job: JobContext, onBytes: (Long) -> Unit): Long {
        val chunk = ByteArray(INPUT_BYTES)
        val info = MediaCodec.BufferInfo()
        var read = 0L
        var isInputDone = false
        var isOutputDone = false
        while (!isOutputDone) {
            if (job.cancel.isCancelled) throw IOException("Cancelled")
            if (!isInputDone) {
                val fed = feed(codec, input, chunk, read)
                isInputDone = fed < 0
                read += fed.coerceAtLeast(0)
                if (fed > 0) onBytes(read)
            }
            isOutputDone = drain(codec, info, output)
        }
        return read
    }

    /** Bytes queued; -1 once the end of the stream was queued; 0 when no input buffer was free. */
    private fun feed(codec: MediaCodec, input: InputStream, chunk: ByteArray, read: Long): Int {
        val index = codec.dequeueInputBuffer(TIMEOUT_US)
        if (index < 0) return 0
        val buffer = codec.getInputBuffer(index) ?: throw IOException("No input buffer")
        buffer.clear()
        val wanted = minOf(buffer.remaining(), chunk.size) / AudioCds.FRAME_BYTES * AudioCds.FRAME_BYTES
        val count = input.readNBytes(chunk, 0, wanted)
        val presentationUs = read / AudioCds.FRAME_BYTES * MICROS / AudioCds.SAMPLE_RATE
        if (count <= 0) {
            codec.queueInputBuffer(index, 0, 0, presentationUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            return -1
        }
        buffer.put(chunk, 0, count)
        codec.queueInputBuffer(index, 0, count, presentationUs, 0)
        return count
    }

    /** True at the end of the stream. */
    private fun drain(codec: MediaCodec, info: MediaCodec.BufferInfo, output: OutputStream): Boolean {
        val index = codec.dequeueOutputBuffer(info, TIMEOUT_US)
        if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            config = config ?: codec.outputFormat.getByteBuffer(CSD)?.let { buffer -> ByteArray(buffer.remaining()).also { buffer.get(it) } }
            return false
        }
        if (index < 0) return false
        val buffer = codec.getOutputBuffer(index) ?: throw IOException("No output buffer")
        val bytes = ByteArray(info.size)
        buffer.position(info.offset)
        buffer.get(bytes)
        codec.releaseOutputBuffer(index, false)
        val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
        if (isConfig) config = bytes
        if (!isConfig && bytes.isNotEmpty()) writeFrames(bytes, output)
        return info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
    }

    private fun writeFrames(bytes: ByteArray, output: OutputStream) {
        if (!hasHeader) {
            output.write(header(config ?: throw IOException("The FLAC encoder gave no header")))
            hasHeader = true
        }
        output.write(bytes)
    }

    private companion object {
        const val TIMEOUT_US = 10_000L
        const val INPUT_BYTES = 64 * 1024
        const val COMPRESSION_LEVEL = 5
        const val MICROS = 1_000_000L
        const val CSD = "csd-0"
    }
}
