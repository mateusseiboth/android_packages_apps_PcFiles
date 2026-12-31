package org.lineageos.pcfiles.apps

import android.content.ContentResolver
import android.database.ContentObserver
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.lineageos.pcfiles.core.DocumentNames
import org.lineageos.pcfiles.core.DocumentTree
import org.lineageos.pcfiles.core.ExportTypes
import org.lineageos.pcfiles.core.FileTypes
import org.lineageos.pcfiles.core.NamedDocument
import org.lineageos.pcfiles.core.Paths
import org.lineageos.pcfiles.core.ProviderDocument
import org.lineageos.pcfiles.core.ProviderRoot
import org.lineageos.pcfiles.core.RemoteItem
import org.lineageos.pcfiles.core.ShareException
import org.lineageos.pcfiles.core.ShareFailure
import org.lineageos.pcfiles.core.ShareStore

/**
 * One root of another app's documents provider (Google Drive, Nextcloud, Termux) as a [ShareStore], so it is served
 * at ~/mnt/<name> like a network share (README, "Other apps' files"). Paths become document ids through a
 * [DocumentTree] filled by the folder listings; what the document's flags do not allow fails with EACCES.
 *
 * Reads: a descriptor that can seek is read in place; a pipe (most cloud apps) and the export of a virtual document
 * (Google Docs, as .docx and the like) are copied to [spoolDir] first. Copies close after a while without reads.
 * Writes replace the document's content ("wt"), or create it first. A folder that changes in the provider (its
 * notify on the children URI, or the end of a listing that was still loading) is reported to [onFolderChanged].
 */
class ProviderStore private constructor(
    private val link: ProviderLink,
    private val resolver: ContentResolver,
    root: ProviderDocument,
    private val spoolDir: File,
    private val onFolderChanged: (String) -> Unit,
) : ShareStore {
    private val authority = link.authority
    private val tree = DocumentTree(root, System::currentTimeMillis)
    private val readables = ConcurrentHashMap<String, Readable>()
    private val watched = ConcurrentHashMap<String, ContentObserver>()
    private val idle = Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "pcfiles-provider-idle").apply { isDaemon = true } }

    init {
        idle.scheduleWithFixedDelay(::closeIdle, IDLE_CHECK_SECONDS, IDLE_CHECK_SECONDS, TimeUnit.SECONDS)
    }

    override fun stat(path: String): RemoteItem? = find(path)?.let { toItem(path, it) }

    override fun list(path: String): List<RemoteItem> = folderContents(path).map { toItem(Paths.child(path, it.name), it) }

    override fun makeDirectory(path: String) {
        create(path, Document.MIME_TYPE_DIR)
        Paths.parent(path)?.let(tree::invalidate)
    }

    override fun delete(path: String, isDirectory: Boolean) {
        val document = find(path)?.document ?: throw FileNotFoundException(path)
        if (!document.canDelete) throw ShareException(ShareFailure.DENIED)
        link.callMethod(METHOD_DELETE_DOCUMENT, Bundle().apply { putParcelable(EXTRA_URI, uriOf(document)) })
        dropReadable(path)
        tree.forget(path)
    }

    override fun rename(from: String, to: String) {
        val document = find(from)?.document ?: throw FileNotFoundException(from)
        val fromParent = Paths.parent(from) ?: throw FileNotFoundException(from)
        val toParent = Paths.parent(to) ?: throw FileNotFoundException(to)
        val moved = moveIfNeeded(document, fromParent, toParent)
        renameIfNeeded(document, moved, Paths.name(from), Paths.name(to))
        dropReadable(from)
        tree.forget(from)
        tree.invalidate(toParent)
    }

    override fun read(path: String, offset: Long, length: Int): ByteArray =
        readables.computeIfAbsent(path) { openReadable(it) }.read(offset, length)

    override fun write(path: String, source: File) {
        dropReadable(path)
        val existing = find(path)?.document
        val uri = existing?.let(::writableUri) ?: create(path, FileTypes.mimeFor(Paths.name(path)))
        writeInto(uri, source)
        Paths.parent(path)?.let(tree::invalidate)
    }

    /** Virtual documents before their export, and documents whose provider gives no size. */
    override fun isSizeKnown(path: String): Boolean =
        find(path)?.document?.let { it.isDirectory || (!it.isVirtual && it.size >= 0) } ?: true

    override fun close() {
        idle.shutdownNow()
        watched.values.forEach { runCatching { resolver.unregisterContentObserver(it) } }
        watched.clear()
        readables.keys.toList().forEach(::dropReadable)
        link.close()
    }

    // Paths and listings.

    /** What [path] is, from a fresh listing of its folder (listed now when needed); null when it is not there. */
    private fun find(path: String): NamedDocument? {
        tree.entry(path)?.takeIf { tree.isFresh(path) }?.let { return it }
        val parent = Paths.parent(path) ?: return tree.entry(path)
        folderContents(parent)
        return tree.entry(path)?.takeIf { tree.isFresh(path) }
    }

    private fun folderContents(path: String): List<NamedDocument> {
        tree.listing(path)?.let { return it }
        val folder = find(path)?.document?.takeIf { it.isDirectory } ?: throw FileNotFoundException(path)
        return tree.record(path, queryChildren(path, folder.documentId))
    }

    private fun queryChildren(path: String, parentId: String): List<ProviderDocument> {
        val uri = DocumentsContract.buildChildDocumentsUri(authority, parentId)
        val (documents, loading) = link.call(QUERY_MILLIS) { client, signal ->
            val cursor = client.query(uri, DOCUMENT_COLUMNS, null, signal) ?: throw FileNotFoundException(path)
            val isLoading = cursor.extras?.getBoolean(DocumentsContract.EXTRA_LOADING) == true
            val read = cursor.rows().mapNotNull(::readDocument).toList()
            cursor.takeUnless { isLoading }?.close()
            read to cursor.takeIf { isLoading }
        }
        loading?.let { watchLoading(path, it) }
        watch(path, uri)
        return documents.map(::withExport)
    }

    /** A listing still being fetched (EXTRA_LOADING): when the provider says it changed, the folder reloads. */
    private fun watchLoading(path: String, cursor: Cursor) {
        cursor.registerContentObserver(object : ContentObserver(null) {
            override fun onChange(selfChange: Boolean) {
                runCatching { cursor.close() }
                onChanged(path)
            }
        })
        idle.schedule({ runCatching { cursor.close() } }, LOADING_WAIT_SECONDS, TimeUnit.SECONDS)
    }

    /** Changes the provider announces for a folder that was listed; the most recent [MAX_WATCHED] folders. */
    private fun watch(path: String, uri: Uri) {
        if (watched.containsKey(path)) return
        if (watched.size >= MAX_WATCHED) watched.keys.firstOrNull()?.let(::unwatch)
        val observer = object : ContentObserver(null) {
            override fun onChange(selfChange: Boolean) = onChanged(path)
        }
        watched[path] = observer
        runCatching { resolver.registerContentObserver(uri, false, observer) }
            .onFailure { Log.w(TAG, "$authority: cannot watch $path: ${it.message}") }
    }

    private fun unwatch(path: String) {
        watched.remove(path)?.let { runCatching { resolver.unregisterContentObserver(it) } }
    }

    private fun onChanged(path: String) {
        tree.invalidate(path)
        onFolderChanged(path)
    }

    /** A virtual document gets the type it is read as; it is left out of the folder when it has none. */
    private fun withExport(document: ProviderDocument): ProviderDocument {
        if (!document.isVirtual) return document
        val offered = runCatching {
            link.call(QUERY_MILLIS) { client, _ -> client.getStreamTypes(uriOf(document), ANY_TYPE) }?.toList()
        }.getOrNull().orEmpty()
        return document.copy(exportMime = ExportTypes.choose(offered - document.mimeType))
    }

    private fun toItem(path: String, named: NamedDocument): RemoteItem {
        val document = named.document
        val exported = readables[path]?.copy?.length()
        val size = exported ?: document.size.coerceAtLeast(0)
        return RemoteItem(named.name, document.isDirectory, size, document.modified)
    }

    // Writing.

    private fun writableUri(document: ProviderDocument): Uri {
        if (!document.canWrite || document.isVirtual || document.isDirectory) throw ShareException(ShareFailure.DENIED)
        return uriOf(document)
    }

    private fun create(path: String, mime: String): Uri {
        val parentPath = Paths.parent(path) ?: throw FileNotFoundException(path)
        val parent = find(parentPath)?.document?.takeIf { it.isDirectory } ?: throw FileNotFoundException(parentPath)
        if (!parent.canCreate) throw ShareException(ShareFailure.DENIED)
        val extras = Bundle().apply {
            putParcelable(EXTRA_URI, uriOf(parent))
            putString(Document.COLUMN_MIME_TYPE, mime)
            putString(Document.COLUMN_DISPLAY_NAME, Paths.name(path))
        }
        return link.callMethod(METHOD_CREATE_DOCUMENT, extras)?.getParcelable(EXTRA_URI, Uri::class.java)
            ?: throw IOException("$authority did not create $path")
    }

    /** "wt" replaces the content; a provider that refuses it gets "w", and the file is cut to the new size. */
    private fun writeInto(uri: Uri, source: File) {
        val descriptor = runCatching { openFile(uri, "wt") }.getOrNull() ?: openFile(uri, "w")
        ParcelFileDescriptor.AutoCloseOutputStream(descriptor).use { output ->
            FileInputStream(source).use { it.copyTo(output, COPY_BUFFER) }
            output.flush()
            runCatching { Os.ftruncate(descriptor.fileDescriptor, source.length()) }
        }
    }

    private fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
        link.call(OPEN_MILLIS) { client, signal -> client.openFile(uri, mode, signal) } ?: throw FileNotFoundException(uri.toString())

    private fun moveIfNeeded(document: ProviderDocument, fromParent: String, toParent: String): Uri {
        val uri = uriOf(document)
        if (fromParent == toParent) return uri
        if (!document.canMove) throw ShareException(ShareFailure.DENIED)
        val source = find(fromParent)?.document ?: throw FileNotFoundException(fromParent)
        val target = find(toParent)?.document?.takeIf { it.isDirectory } ?: throw FileNotFoundException(toParent)
        val extras = Bundle().apply {
            putParcelable(EXTRA_URI, uri)
            putParcelable(EXTRA_PARENT_URI, uriOf(source))
            putParcelable(DocumentsContract.EXTRA_TARGET_URI, uriOf(target))
        }
        return link.callMethod(METHOD_MOVE_DOCUMENT, extras)?.getParcelable(EXTRA_URI, Uri::class.java) ?: uri
    }

    private fun renameIfNeeded(document: ProviderDocument, uri: Uri, fromName: String, toName: String) {
        if (fromName == toName) return
        if (!document.canRename) throw ShareException(ShareFailure.DENIED)
        val extras = Bundle().apply {
            putParcelable(EXTRA_URI, uri)
            putString(Document.COLUMN_DISPLAY_NAME, DocumentNames.displayNameFor(toName, document))
        }
        link.callMethod(METHOD_RENAME_DOCUMENT, extras)
    }

    // Reading.

    private class Readable(val channel: FileChannel, private val owner: Closeable, val copy: File?) {
        @Volatile
        var lastUsed = SystemClock.elapsedRealtime()

        fun read(offset: Long, length: Int): ByteArray {
            lastUsed = SystemClock.elapsedRealtime()
            val buffer = ByteBuffer.allocate(length)
            var position = offset
            while (buffer.hasRemaining()) {
                val count = channel.read(buffer, position)
                if (count <= 0) break
                position += count
            }
            return buffer.array().copyOf(buffer.position())
        }

        fun close() {
            runCatching { owner.close() }
            copy?.delete()
        }
    }

    private fun openReadable(path: String): Readable {
        val document = find(path)?.document?.takeUnless { it.isDirectory } ?: throw FileNotFoundException(path)
        val uri = uriOf(document)
        val exportMime = document.exportMime?.takeIf { document.isVirtual }
        return exportMime?.let { mime -> spool(path) { openExport(uri, mime) } } ?: openPlain(path, uri)
    }

    private fun openExport(uri: Uri, mime: String): InputStream =
        link.call(OPEN_MILLIS) { client, signal -> client.openTypedAssetFile(uri, mime, null, signal) }?.createInputStream()
            ?: throw FileNotFoundException(uri.toString())

    private fun openPlain(path: String, uri: Uri): Readable {
        val descriptor = openFile(uri, "r")
        val isSeekable = runCatching { Os.lseek(descriptor.fileDescriptor, 0, OsConstants.SEEK_CUR) }.isSuccess
        return isSeekable.takeIf { it }?.let { Readable(FileInputStream(descriptor.fileDescriptor).channel, descriptor, null) }
            ?: spool(path) { ParcelFileDescriptor.AutoCloseInputStream(descriptor) }
    }

    private fun spool(path: String, open: () -> InputStream): Readable {
        spoolDir.mkdirs()
        val file = File.createTempFile("doc", ".part", spoolDir)
        try {
            open().use { input -> FileOutputStream(file).use { input.copyTo(it, COPY_BUFFER) } }
        } catch (error: IOException) {
            file.delete()
            throw error
        }
        Log.d(TAG, "$authority: copied $path (${file.length()} bytes) to read it")
        val access = RandomAccessFile(file, "r")
        return Readable(access.channel, access, file)
    }

    private fun dropReadable(path: String) {
        readables.remove(path)?.close()
    }

    private fun closeIdle() {
        val now = SystemClock.elapsedRealtime()
        readables.filterValues { now - it.lastUsed > IDLE_MILLIS }.keys.forEach(::dropReadable)
    }

    private fun uriOf(document: ProviderDocument): Uri = DocumentsContract.buildDocumentUri(authority, document.documentId)

    companion object {
        private const val TAG = "PcFiles"
        const val QUERY_MILLIS = 15_000L
        const val OPEN_MILLIS = 60_000L
        private const val LOADING_WAIT_SECONDS = 60L
        private const val IDLE_CHECK_SECONDS = 15L
        private const val IDLE_MILLIS = 30_000L
        private const val MAX_WATCHED = 32
        private const val COPY_BUFFER = 256 * 1024
        private const val ANY_TYPE = "*/*"

        // DocumentsContract's provider methods and their extras (hidden constants of the platform, a fixed contract).
        private const val METHOD_CREATE_DOCUMENT = "android:createDocument"
        private const val METHOD_RENAME_DOCUMENT = "android:renameDocument"
        private const val METHOD_DELETE_DOCUMENT = "android:deleteDocument"
        private const val METHOD_MOVE_DOCUMENT = "android:moveDocument"
        private const val EXTRA_URI = "uri"
        private const val EXTRA_PARENT_URI = "parentUri"

        private val DOCUMENT_COLUMNS = arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE,
            Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS,
        )

        /** Checks that the provider answers (its root folder) before the folder is mounted. */
        fun open(link: ProviderLink, resolver: ContentResolver, root: ProviderRoot, spoolDir: File, onFolderChanged: (String) -> Unit): ProviderStore {
            val rootId = root.documentId ?: throw FileNotFoundException(root.key)
            val uri = DocumentsContract.buildDocumentUri(root.authority, rootId)
            val document = link.call(QUERY_MILLIS) { client, signal ->
                client.query(uri, DOCUMENT_COLUMNS, null, signal)?.use { cursor -> cursor.rows().firstNotNullOfOrNull(::readDocument) }
            } ?: ProviderDocument(rootId, root.title, ProviderDocument.DIRECTORY_MIME, canCreate = root.supportsCreate)
            return ProviderStore(link, resolver, document, spoolDir, onFolderChanged)
        }

        private fun readDocument(cursor: Cursor): ProviderDocument? {
            val id = cursor.text(Document.COLUMN_DOCUMENT_ID) ?: return null
            val flags = cursor.number(Document.COLUMN_FLAGS)?.toInt() ?: 0
            val has = { flag: Int -> flags and flag != 0 }
            return ProviderDocument(
                documentId = id,
                displayName = cursor.text(Document.COLUMN_DISPLAY_NAME) ?: id,
                mimeType = cursor.text(Document.COLUMN_MIME_TYPE) ?: FileTypes.UNKNOWN_MIME,
                size = cursor.number(Document.COLUMN_SIZE) ?: -1L,
                modified = cursor.number(Document.COLUMN_LAST_MODIFIED) ?: 0L,
                canWrite = has(Document.FLAG_SUPPORTS_WRITE),
                canDelete = has(Document.FLAG_SUPPORTS_DELETE),
                canRename = has(Document.FLAG_SUPPORTS_RENAME),
                canMove = has(Document.FLAG_SUPPORTS_MOVE),
                canCreate = has(Document.FLAG_DIR_SUPPORTS_CREATE),
                hasThumbnail = has(Document.FLAG_SUPPORTS_THUMBNAIL),
                isVirtual = has(Document.FLAG_VIRTUAL_DOCUMENT),
            )
        }
    }
}
