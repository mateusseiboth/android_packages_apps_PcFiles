package org.lineageos.pcfiles.audiocd

import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.DiskInfo
import android.os.storage.StorageEventListener
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.system.ErrnoException
import android.system.OsConstants
import android.util.Log
import java.io.FileNotFoundException
import java.io.IOException
import org.lineageos.pcfiles.R
import org.lineageos.pcfiles.core.AudioCds
import org.lineageos.pcfiles.core.AudioDisc
import org.lineageos.pcfiles.core.CdNames
import org.lineageos.pcfiles.core.CdTrack
import org.lineageos.pcfiles.core.WavHeader
import org.lineageos.pcfiles.core.WavTrack

/**
 * Audio CDs as roots of the system's file picker and of the sidebar's Apps section (README, "Audio CDs"): one root per
 * disc, named after its CD-Text album or "Audio CD", with its tracks as WAV files read from the disc while they are
 * read. A music app plays a track from the picker; Files mounts the disc at ~/mnt like another app's root, where copying
 * a track saves it as WAV. The roots change when vold scans a drive again (a disc put in or taken out).
 */
class AudioCdProvider : DocumentsProvider() {
    private val thread by lazy { HandlerThread(THREAD).apply { start() } }
    private val handler by lazy { Handler(thread.looper) }

    @Volatile
    private var settleTries = 0

    override fun onCreate(): Boolean {
        val context = context ?: return false
        context.getSystemService(StorageManager::class.java).registerListener(object : StorageEventListener() {
            override fun onDiskScanned(disk: DiskInfo, volumeCount: Int) = onDrivesChanged(context, resetTries = true)

            override fun onDiskDestroyed(disk: DiskInfo) = onDrivesChanged(context, resetTries = true)
        })
        return true
    }

    private fun onDrivesChanged(context: Context, resetTries: Boolean) {
        if (resetTries) settleTries = 0
        notifyDrivesChanged(context)
    }

    override fun queryRoots(projection: Array<String>?): Cursor {
        val context = requireContext()
        val cursor = MatrixCursor(projection ?: ROOT_COLUMNS)
        val scan = AudioCdDrives.scan()
        scan.discs.forEach { disc ->
            cursor.newRow()
                .add(Root.COLUMN_ROOT_ID, disc.rootId)
                .add(Root.COLUMN_DOCUMENT_ID, disc.rootId)
                .add(Root.COLUMN_TITLE, CdNames.title(disc, context.getString(R.string.audio_cd)))
                .add(Root.COLUMN_SUMMARY, summaryOf(context, disc))
                .add(Root.COLUMN_FLAGS, Root.FLAG_LOCAL_ONLY)
                .add(Root.COLUMN_ICON, R.drawable.ic_audio_cd)
                .add(Root.COLUMN_MIME_TYPES, AudioCds.WAV_MIME)
        }
        cursor.setNotificationUri(context.contentResolver, DocumentsContract.buildRootsUri(AudioCds.AUTHORITY))
        if (scan.isSettling) checkAgainLater(context)
        return cursor
    }

    /** A drive that was just given a disc reads it for a few seconds: look again until it settles. */
    private fun checkAgainLater(context: Context) {
        if (settleTries++ >= MAX_SETTLE_TRIES) return
        handler.postDelayed({ onDrivesChanged(context, resetTries = false) }, SETTLE_DELAY_MILLIS)
    }

    override fun queryDocument(documentId: String, projection: Array<String>?): Cursor {
        val disc = discOf(documentId)
        val cursor = MatrixCursor(projection ?: DOCUMENT_COLUMNS)
        val number = AudioCds.trackOf(documentId)
        if (number == null) addFolder(cursor, disc) else addTrack(cursor, disc, disc.track(number) ?: throw FileNotFoundException(documentId))
        return cursor
    }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<String>?, sortOrder: String?): Cursor {
        val disc = discOf(parentDocumentId)
        val cursor = MatrixCursor(projection ?: DOCUMENT_COLUMNS)
        disc.tracks.forEach { addTrack(cursor, disc, it) }
        return cursor
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean =
        AudioCds.rootOf(documentId) == parentDocumentId && AudioCds.trackOf(documentId) != null

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        if (ParcelFileDescriptor.parseMode(mode) != ParcelFileDescriptor.MODE_READ_ONLY) throw UnsupportedOperationException("An audio CD is read only")
        val disc = discOf(documentId)
        val track = AudioCds.trackOf(documentId)?.let(disc::track) ?: throw FileNotFoundException(documentId)
        val wav = WavTrack(track) { lba, count -> CdLink.read(disc.drive, lba, count, isLenient = true) }
        return requireContext().getSystemService(StorageManager::class.java)
            .openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, TrackCallback(wav, documentId), handler)
    }

    private fun discOf(documentId: String): AudioDisc =
        AudioCdDrives.find(AudioCds.rootOf(documentId)) ?: throw FileNotFoundException(documentId)

    private fun addFolder(cursor: MatrixCursor, disc: AudioDisc) {
        cursor.newRow()
            .add(Document.COLUMN_DOCUMENT_ID, disc.rootId)
            .add(Document.COLUMN_DISPLAY_NAME, CdNames.title(disc, requireContext().getString(R.string.audio_cd)))
            .add(Document.COLUMN_MIME_TYPE, Document.MIME_TYPE_DIR)
            .add(Document.COLUMN_SIZE, null)
            .add(Document.COLUMN_LAST_MODIFIED, null)
            .add(Document.COLUMN_FLAGS, 0)
    }

    private fun addTrack(cursor: MatrixCursor, disc: AudioDisc, track: CdTrack) {
        cursor.newRow()
            .add(Document.COLUMN_DOCUMENT_ID, AudioCds.trackDocument(disc, track))
            .add(Document.COLUMN_DISPLAY_NAME, CdNames.track(track, requireContext().getString(R.string.audio_cd_track), WAV_EXTENSION))
            .add(Document.COLUMN_MIME_TYPE, AudioCds.WAV_MIME)
            .add(Document.COLUMN_SIZE, WavHeader.BYTES + track.pcmBytes)
            .add(Document.COLUMN_LAST_MODIFIED, null)
            .add(Document.COLUMN_SUMMARY, AudioCds.formatDuration(track.seconds))
            .add(Document.COLUMN_FLAGS, 0)
    }

    private fun summaryOf(context: Context, disc: AudioDisc): String =
        context.resources.getQuantityString(R.plurals.audio_cd_summary, disc.tracks.size, disc.tracks.size, AudioCds.formatDuration(disc.seconds))

    /** Serves a track's reads on the provider's thread; a disc that stops reading gives EIO to the reader. */
    private class TrackCallback(private val wav: WavTrack, private val documentId: String) : ProxyFileDescriptorCallback() {
        override fun onGetSize(): Long = wav.size

        override fun onRead(offset: Long, size: Int, data: ByteArray): Int = try {
            wav.read(offset, size, data)
        } catch (error: IOException) {
            Log.w(TAG, "$documentId: ${error.message}")
            throw ErrnoException("onRead", OsConstants.EIO)
        }

        override fun onRelease() = Unit
    }

    companion object {
        private const val TAG = "PcFiles"
        private const val THREAD = "pcfiles-audiocd"
        private const val WAV_EXTENSION = "wav"
        private const val SETTLE_DELAY_MILLIS = 3_000L
        private const val MAX_SETTLE_TRIES = 10

        private val ROOT_COLUMNS = arrayOf(
            Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE, Root.COLUMN_SUMMARY, Root.COLUMN_FLAGS,
            Root.COLUMN_ICON, Root.COLUMN_MIME_TYPES,
        )
        private val DOCUMENT_COLUMNS = arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE,
            Document.COLUMN_LAST_MODIFIED, Document.COLUMN_SUMMARY, Document.COLUMN_FLAGS,
        )

        /** The cached list is dropped and the roots' readers (DocumentsUI, the sidebar) ask again. */
        fun notifyDrivesChanged(context: Context) {
            AudioCdDrives.forget()
            context.contentResolver.notifyChange(DocumentsContract.buildRootsUri(AudioCds.AUTHORITY), null)
        }
    }
}
