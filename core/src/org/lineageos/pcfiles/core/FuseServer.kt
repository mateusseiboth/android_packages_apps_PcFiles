package org.lineageos.pcfiles.core

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/** A failure the kernel understands: an errno, sent back as its negative. */
internal class FuseError(val errno: Int) : RuntimeException()

/** The operations of the FUSE protocol this server speaks (linux/fuse.h). */
internal object FuseOp {
    const val LOOKUP = 1
    const val FORGET = 2
    const val GETATTR = 3
    const val SETATTR = 4
    const val MKDIR = 9
    const val UNLINK = 10
    const val RMDIR = 11
    const val RENAME = 12
    const val OPEN = 14
    const val READ = 15
    const val WRITE = 16
    const val STATFS = 17
    const val RELEASE = 18
    const val FSYNC = 20
    const val FLUSH = 25
    const val INIT = 26
    const val OPENDIR = 27
    const val READDIR = 28
    const val RELEASEDIR = 29
    const val FSYNCDIR = 30
    const val ACCESS = 34
    const val CREATE = 35
    const val INTERRUPT = 36
    const val DESTROY = 38
    const val BATCH_FORGET = 42
    const val RENAME2 = 45
}

internal object Errno {
    const val ENOENT = 2
    const val EIO = 5
    const val EBADF = 9
    const val EACCES = 13
    const val EEXIST = 17
    const val EISDIR = 21
    const val EINVAL = 22
    const val ENOSYS = 38
}

/** One request: the header fields and the body that follows them. */
internal class FuseRequest(val data: ByteArray) {
    private val buffer: ByteBuffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    val opcode: Int = buffer.getInt(4)
    val unique: Long = buffer.getLong(8)
    val nodeId: Long = buffer.getLong(16)
    val body: ByteBuffer = ByteBuffer.wrap(data, HEADER, data.size - HEADER).slice().order(ByteOrder.LITTLE_ENDIAN)

    /** The NUL-ended name at [offset] of the body. */
    fun name(offset: Int = 0): String {
        var end = offset
        while (end < body.limit() && body.get(end) != 0.toByte()) end++
        return String(data, HEADER + offset, end - offset, Charsets.UTF_8)
    }

    companion object {
        const val HEADER = 40
    }
}

/**
 * Serves a [ShareStore] as a FUSE file system on the descriptor pc-sharesd opened and mounted: the person's
 * apps see a normal folder, and each request becomes a call on the store. Files are read in 1 MiB pieces;
 * a file opened for writing is kept in a temporary file and sent when it is closed (flush). Nothing is cached
 * about folders beyond the 2 seconds the kernel is told it may keep.
 */
class FuseServer(
    private val store: ShareStore,
    private val input: InputStream,
    private val output: OutputStream,
    private val spoolDir: File,
    private val ownerId: Int = MEDIA_RW,
    private val onEnded: () -> Unit = {},
) {
    private val workers = Executors.newFixedThreadPool(WORKERS) { task -> Thread(task, "pcfiles-fuse").apply { isDaemon = true } }
    private val nodes = FuseNodes()
    private val handles = HashMap<Long, Any>()
    private val handleIds = AtomicLong(1)
    private val spools = HashMap<String, SpoolFile>()

    private val handlers: Map<Int, (FuseRequest) -> ByteArray?> = mapOf(
        FuseOp.LOOKUP to ::onLookup,
        FuseOp.FORGET to ::onForget,
        FuseOp.BATCH_FORGET to ::onBatchForget,
        FuseOp.GETATTR to ::onGetAttr,
        FuseOp.SETATTR to ::onSetAttr,
        FuseOp.MKDIR to ::onMkdir,
        FuseOp.UNLINK to { r -> onRemove(r, isDirectory = false) },
        FuseOp.RMDIR to { r -> onRemove(r, isDirectory = true) },
        FuseOp.RENAME to { r -> onRename(r, namesAt = 8) },
        FuseOp.RENAME2 to { r -> onRename(r, namesAt = 16) },
        FuseOp.OPEN to ::onOpen,
        FuseOp.CREATE to ::onCreate,
        FuseOp.READ to ::onRead,
        FuseOp.WRITE to ::onWrite,
        FuseOp.FLUSH to ::onFlush,
        FuseOp.FSYNC to ::onFlush,
        FuseOp.RELEASE to ::onRelease,
        FuseOp.OPENDIR to ::onOpenDir,
        FuseOp.READDIR to ::onReadDir,
        FuseOp.RELEASEDIR to ::onRelease,
        FuseOp.FSYNCDIR to { _ -> EMPTY },
        FuseOp.STATFS to { _ -> buildStatfs() },
        FuseOp.ACCESS to { _ -> EMPTY },
        FuseOp.INTERRUPT to { _ -> null },
    )

    /** Serves until the kernel unmounts the file system (the read fails) or asks to stop. */
    fun run() {
        val buffer = ByteArray(BUFFER_BYTES)
        try {
            while (true) {
                val count = input.read(buffer)
                if (count < FuseRequest.HEADER) break
                val request = FuseRequest(buffer.copyOf(count))
                if (request.opcode == FuseOp.DESTROY) break
                if (request.opcode == FuseOp.INIT) reply(request, buildInit(request)) else workers.execute { serve(request) }
            }
        } catch (_: IOException) {
            // unmounted: ENODEV
        } finally {
            workers.shutdownNow()
            spools.values.forEach { it.discard() }
            runCatching { store.close() }
            onEnded()
        }
    }

    private fun serve(request: FuseRequest) {
        val handler = handlers[request.opcode]
        val body = try {
            handler?.invoke(request) ?: if (handler == null) throw FuseError(Errno.ENOSYS) else return
        } catch (error: FuseError) {
            return replyError(request, error.errno)
        } catch (error: FileNotFoundException) {
            return replyError(request, Errno.ENOENT)
        } catch (error: ShareException) {
            return replyError(request, if (error.failure == ShareFailure.DENIED) Errno.EACCES else Errno.EIO)
        } catch (error: IOException) {
            return replyError(request, Errno.EIO)
        } catch (error: RuntimeException) {
            return replyError(request, Errno.EIO)
        }
        reply(request, body)
    }

    private fun reply(request: FuseRequest, body: ByteArray) {
        val out = ByteBuffer.allocate(OUT_HEADER + body.size).order(ByteOrder.LITTLE_ENDIAN)
        out.putInt(OUT_HEADER + body.size).putInt(0).putLong(request.unique).put(body)
        write(out.array())
    }

    private fun replyError(request: FuseRequest, errno: Int) {
        val out = ByteBuffer.allocate(OUT_HEADER).order(ByteOrder.LITTLE_ENDIAN)
        out.putInt(OUT_HEADER).putInt(-errno).putLong(request.unique)
        write(out.array())
    }

    /** One write per reply: the kernel takes each as one message. */
    private fun write(bytes: ByteArray) = synchronized(output) {
        try {
            output.write(bytes)
        } catch (_: IOException) {
            // unmounted while answering
        }
    }

    // Messages that come back as bytes.

    private fun buildInit(request: FuseRequest): ByteArray {
        val out = ByteBuffer.allocate(INIT_OUT_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        out.putInt(MAJOR).putInt(MINOR).putInt(request.body.getInt(8)).putInt(INIT_FLAGS)
        out.putShort(MAX_BACKGROUND).putShort(CONGESTION).putInt(MAX_WRITE).putInt(1)
        return out.array()
    }

    private fun buildStatfs(): ByteArray {
        val out = ByteBuffer.allocate(STATFS_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        out.putLong(TOTAL_BLOCKS).putLong(TOTAL_BLOCKS / 2).putLong(TOTAL_BLOCKS / 2).putLong(0).putLong(0)
        out.putInt(BLOCK).putInt(NAME_MAX).putInt(BLOCK)
        return out.array()
    }

    private fun putAttr(out: ByteBuffer, nodeId: Long, item: RemoteItem) {
        val seconds = item.modified / 1000
        val nanos = (item.modified % 1000).toInt() * 1_000_000
        val mode = if (item.isDirectory) DIR_MODE else FILE_MODE
        out.putLong(nodeId).putLong(item.size).putLong((item.size + BLOCK - 1) / BLOCK * (BLOCK / 512))
        out.putLong(seconds).putLong(seconds).putLong(seconds).putInt(nanos).putInt(nanos).putInt(nanos)
        out.putInt(mode).putInt(if (item.isDirectory) 2 else 1).putInt(ownerId).putInt(ownerId).putInt(0).putInt(BLOCK).putInt(0)
    }

    private fun buildAttrOut(nodeId: Long, item: RemoteItem): ByteArray {
        val out = ByteBuffer.allocate(ATTR_OUT_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        out.putLong(VALID_SECONDS).putInt(0).putInt(0)
        putAttr(out, nodeId, item)
        return out.array()
    }

    private fun buildEntry(nodeId: Long, item: RemoteItem): ByteArray {
        val out = ByteBuffer.allocate(ENTRY_OUT_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        out.putLong(nodeId).putLong(0).putLong(VALID_SECONDS).putLong(VALID_SECONDS).putInt(0).putInt(0)
        putAttr(out, nodeId, item)
        return out.array()
    }

    private fun buildOpenOut(handle: Long, openFlags: Int = 0): ByteArray =
        ByteBuffer.allocate(OPEN_OUT_BYTES).order(ByteOrder.LITTLE_ENDIAN).putLong(handle).putInt(openFlags).putInt(0).array()

    // Folders and names.

    private fun pathOf(nodeId: Long): String = nodes.pathOf(nodeId) ?: throw FuseError(Errno.ENOENT)

    private fun itemAt(path: String): RemoteItem? =
        synchronized(spools) { spools[path]?.item() } ?: if (path == "/") ROOT else store.stat(path)

    private fun onLookup(request: FuseRequest): ByteArray {
        val path = Paths.child(pathOf(request.nodeId), request.name())
        val item = itemAt(path) ?: throw FuseError(Errno.ENOENT)
        return buildEntry(nodes.lookup(path), item)
    }

    private fun onForget(request: FuseRequest): ByteArray? {
        nodes.forget(request.nodeId, request.body.getLong(0))
        return null
    }

    private fun onBatchForget(request: FuseRequest): ByteArray? {
        val count = request.body.getInt(0)
        repeat(count) { index -> nodes.forget(request.body.getLong(8 + index * 16), request.body.getLong(16 + index * 16)) }
        return null
    }

    private fun onGetAttr(request: FuseRequest): ByteArray {
        val item = itemAt(pathOf(request.nodeId)) ?: throw FuseError(Errno.ENOENT)
        return buildAttrOut(request.nodeId, item)
    }

    private fun onSetAttr(request: FuseRequest): ByteArray {
        val path = pathOf(request.nodeId)
        val isResize = request.body.getInt(0) and FATTR_SIZE != 0
        if (isResize) resize(path, request.body.getLong(16))
        val item = itemAt(path) ?: throw FuseError(Errno.ENOENT)
        return buildAttrOut(request.nodeId, item)
    }

    /** Truncate: an open file is cut in its temporary copy; any other is fetched, cut and sent again. */
    private fun resize(path: String, size: Long) {
        val spool = synchronized(spools) { spools[path] }
        if (spool != null) return spool.resize(size)
        val temp = SpoolFile.create(spoolDir, path, store, keepContent = size > 0)
        try {
            temp.resize(size)
            store.write(path, temp.file)
        } finally {
            temp.discard()
        }
    }

    private fun onMkdir(request: FuseRequest): ByteArray {
        val path = Paths.child(pathOf(request.nodeId), request.name(MKDIR_NAME_AT))
        store.makeDirectory(path)
        return buildEntry(nodes.lookup(path), itemAt(path) ?: RemoteItem(Paths.name(path), true, 0, System.currentTimeMillis()))
    }

    private fun onRemove(request: FuseRequest, isDirectory: Boolean): ByteArray {
        val path = Paths.child(pathOf(request.nodeId), request.name())
        store.delete(path, isDirectory)
        nodes.drop(path)
        return EMPTY
    }

    private fun onRename(request: FuseRequest, namesAt: Int): ByteArray {
        val oldName = request.name(namesAt)
        val newName = request.name(namesAt + oldName.toByteArray().size + 1)
        val from = Paths.child(pathOf(request.nodeId), oldName)
        val to = Paths.child(pathOf(request.body.getLong(0)), newName)
        val flags = if (namesAt == RENAME2_NAMES_AT) request.body.getInt(8) else 0
        val existing = store.stat(to)
        if (existing != null && flags and RENAME_NOREPLACE != 0) throw FuseError(Errno.EEXIST)
        if (flags and RENAME_EXCHANGE != 0) throw FuseError(Errno.EINVAL)
        if (existing != null && !existing.isDirectory) store.delete(to, isDirectory = false)
        store.rename(from, to)
        nodes.rename(from, to)
        return EMPTY
    }

    // Files.

    private fun onOpen(request: FuseRequest): ByteArray {
        val path = pathOf(request.nodeId)
        val flags = request.body.getInt(0)
        val item = itemAt(path) ?: throw FuseError(Errno.ENOENT)
        if (item.isDirectory) throw FuseError(Errno.EISDIR)
        val isWrite = flags and ACCESS_MODE != O_RDONLY
        val handle = if (isWrite) openSpool(path, truncate = flags and O_TRUNC != 0, isNew = false) else ReadHandle(path)
        val openFlags = FOPEN_DIRECT_IO.takeUnless { isWrite || store.isSizeKnown(path) } ?: 0
        return buildOpenOut(register(handle), openFlags)
    }

    private fun onCreate(request: FuseRequest): ByteArray {
        val path = Paths.child(pathOf(request.nodeId), request.name(CREATE_NAME_AT))
        if (request.body.getInt(0) and O_EXCL != 0 && itemAt(path) != null) throw FuseError(Errno.EEXIST)
        val handle = openSpool(path, truncate = true, isNew = true)
        val entry = buildEntry(nodes.lookup(path), handle.spool.item())
        return entry + buildOpenOut(register(handle))
    }

    private fun openSpool(path: String, truncate: Boolean, isNew: Boolean): SpoolHandle = synchronized(spools) {
        val spool = spools.getOrPut(path) { SpoolFile.create(spoolDir, path, store, keepContent = !truncate && !isNew) }
        spool.users++
        if (truncate) spool.resize(0)
        if (isNew) spool.isDirty = true
        SpoolHandle(spool)
    }

    private fun register(handle: Any): Long = handleIds.getAndIncrement().also { id -> synchronized(handles) { handles[id] = handle } }

    private fun handleOf(id: Long): Any = synchronized(handles) { handles[id] } ?: throw FuseError(Errno.EBADF)

    private fun onRead(request: FuseRequest): ByteArray {
        val offset = request.body.getLong(8)
        val size = request.body.getInt(16)
        return when (val handle = handleOf(request.body.getLong(0))) {
            is ReadHandle -> handle.read(store, offset, size)
            is SpoolHandle -> handle.spool.read(offset, size)
            else -> throw FuseError(Errno.EBADF)
        }
    }

    private fun onWrite(request: FuseRequest): ByteArray {
        val handle = handleOf(request.body.getLong(0)) as? SpoolHandle ?: throw FuseError(Errno.EBADF)
        val size = request.body.getInt(16)
        handle.spool.write(request.body.getLong(8), request.data, FuseRequest.HEADER + WRITE_HEADER_BYTES, size)
        return ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(size).putInt(0).array()
    }

    private fun onFlush(request: FuseRequest): ByteArray {
        (handleOf(request.body.getLong(0)) as? SpoolHandle)?.spool?.send(store)
        return EMPTY
    }

    private fun onRelease(request: FuseRequest): ByteArray {
        val handle = synchronized(handles) { handles.remove(request.body.getLong(0)) }
        if (handle is SpoolHandle) closeSpool(handle.spool)
        return EMPTY
    }

    private fun closeSpool(spool: SpoolFile) {
        try {
            spool.send(store)
        } finally {
            synchronized(spools) {
                if (--spool.users > 0) return
                spools.remove(spool.remotePath)
            }
            spool.discard()
        }
    }

    // Folder listings.

    private fun onOpenDir(request: FuseRequest): ByteArray {
        val path = pathOf(request.nodeId)
        val items = if (path == "/" || itemAt(path)?.isDirectory == true) store.list(path) else throw FuseError(Errno.ENOENT)
        val dots = listOf(".", "..").map { RemoteItem(it, true, 0, 0) }
        return buildOpenOut(register(DirHandle(path, dots + items)))
    }

    private fun onReadDir(request: FuseRequest): ByteArray {
        val handle = handleOf(request.body.getLong(0)) as? DirHandle ?: throw FuseError(Errno.EBADF)
        val start = request.body.getLong(8).toInt()
        val limit = request.body.getInt(16)
        val out = ByteArrayOutputStream()
        for (index in start until handle.items.size) {
            val entry = buildDirent(handle, index)
            if (out.size() + entry.size > limit) break
            out.write(entry)
        }
        return out.toByteArray()
    }

    private fun buildDirent(handle: DirHandle, index: Int): ByteArray {
        val item = handle.items[index]
        val name = item.name.toByteArray(Charsets.UTF_8)
        val padded = (DIRENT_BYTES + name.size + 7) / 8 * 8
        val out = ByteBuffer.allocate(padded).order(ByteOrder.LITTLE_ENDIAN)
        out.putLong(nodes.idFor(Paths.child(handle.path, item.name))).putLong(index + 1L).putInt(name.size)
            .putInt(if (item.isDirectory) DT_DIR else DT_REG).put(name)
        return out.array()
    }

    private companion object {
        val EMPTY = ByteArray(0)
        val ROOT = RemoteItem("/", true, 0, 0)
        const val WORKERS = 4
        const val BUFFER_BYTES = 256 * 1024 + 4096
        const val OUT_HEADER = 16
        const val MAJOR = 7
        const val MINOR = 31
        const val INIT_FLAGS = 1 or 8 // ASYNC_READ, ATOMIC_O_TRUNC
        const val INIT_OUT_BYTES = 64
        const val MAX_BACKGROUND: Short = 16
        const val CONGESTION: Short = 12
        const val MAX_WRITE = 128 * 1024
        const val ATTR_OUT_BYTES = 104
        const val ENTRY_OUT_BYTES = 128
        const val OPEN_OUT_BYTES = 16
        const val STATFS_BYTES = 80
        const val BLOCK = 4096
        const val NAME_MAX = 255
        const val TOTAL_BLOCKS = 1L shl 28
        const val VALID_SECONDS = 2L
        const val MEDIA_RW = 1023
        const val DIR_MODE = 0x4000 or 0x1FF // directory, rwxrwxrwx
        const val FILE_MODE = 0x8000 or 0x1B6 // regular, rw-rw-rw-
        const val FATTR_SIZE = 8
        const val MKDIR_NAME_AT = 8
        const val CREATE_NAME_AT = 16
        const val RENAME2_NAMES_AT = 16
        const val WRITE_HEADER_BYTES = 40
        const val DIRENT_BYTES = 24
        const val DT_DIR = 4
        const val DT_REG = 8
        const val ACCESS_MODE = 3
        const val O_RDONLY = 0
        const val FOPEN_DIRECT_IO = 1
        const val O_EXCL = 0x80
        const val O_TRUNC = 0x200
        const val RENAME_NOREPLACE = 1
        const val RENAME_EXCHANGE = 2
    }
}

/** What the kernel knows of the paths: node ids, counted by lookups so a forgotten node leaves the table. */
internal class FuseNodes {
    private val pathById = HashMap<Long, String>().apply { put(ROOT_ID, "/") }
    private val idByPath = HashMap<String, Long>().apply { put("/", ROOT_ID) }
    private val counts = HashMap<Long, Long>()
    private var next = ROOT_ID + 1

    @Synchronized
    fun pathOf(id: Long): String? = pathById[id]

    /** The id for a path, without counting a lookup (folder listings). */
    @Synchronized
    fun idFor(path: String): Long = idByPath.getOrPut(path) { next++.also { pathById[it] = path } }

    @Synchronized
    fun lookup(path: String): Long = idFor(path).also { counts.merge(it, 1L, Long::plus) }

    @Synchronized
    fun forget(id: Long, count: Long) {
        if (id == ROOT_ID) return
        val left = (counts[id] ?: 0L) - count
        if (left > 0) {
            counts[id] = left
            return
        }
        counts.remove(id)
        pathById.remove(id)?.let { idByPath.remove(it) }
    }

    @Synchronized
    fun drop(path: String) {
        idByPath.remove(path)?.let { pathById.remove(it) }
    }

    /** The path and what is below it move together. */
    @Synchronized
    fun rename(from: String, to: String) {
        val moved = idByPath.keys.filter { it == from || it.startsWith("$from/") }
        moved.forEach { old ->
            val id = idByPath.remove(old) ?: return@forEach
            val path = to + old.removePrefix(from)
            idByPath.remove(path)?.let { pathById.remove(it) }
            idByPath[path] = id
            pathById[id] = path
        }
    }

    private companion object {
        const val ROOT_ID = 1L
    }
}

internal class DirHandle(val path: String, val items: List<RemoteItem>)

/** A file opened for reading: one piece read ahead, since the kernel asks in small steps. */
internal class ReadHandle(private val path: String) {
    private var start = 0L
    private var data = ByteArray(0)

    @Synchronized
    fun read(store: ShareStore, offset: Long, size: Int): ByteArray {
        val out = ByteArrayOutputStream(size)
        var position = offset
        while (out.size() < size) {
            if (position < start || position >= start + data.size) {
                data = store.read(path, position, maxOf(size - out.size(), CHUNK))
                start = position
                if (data.isEmpty()) break
            }
            val from = (position - start).toInt()
            val take = minOf(data.size - from, size - out.size())
            out.write(data, from, take)
            position += take
        }
        return out.toByteArray()
    }

    private companion object {
        const val CHUNK = 1024 * 1024
    }
}

internal class SpoolHandle(val spool: SpoolFile)

/** A file being written: its content lives in a temporary file until it is sent to the share. */
internal class SpoolFile private constructor(val remotePath: String, val file: File) {
    var users = 0
    var isDirty = false

    private val raf = RandomAccessFile(file, "rw")

    @Synchronized
    fun item(): RemoteItem = RemoteItem(Paths.name(remotePath), false, raf.length(), System.currentTimeMillis())

    @Synchronized
    fun resize(size: Long) {
        raf.setLength(size)
        isDirty = true
    }

    @Synchronized
    fun read(offset: Long, size: Int): ByteArray {
        val buffer = ByteArray(size)
        raf.seek(offset)
        val count = raf.read(buffer).coerceAtLeast(0)
        return buffer.copyOf(count)
    }

    @Synchronized
    fun write(offset: Long, source: ByteArray, from: Int, size: Int) {
        raf.seek(offset)
        raf.write(source, from, size)
        isDirty = true
    }

    /** Sends the content when it changed since the last time. */
    @Synchronized
    fun send(store: ShareStore) {
        if (!isDirty) return
        raf.fd.sync()
        store.write(remotePath, file)
        isDirty = false
    }

    fun discard() {
        runCatching { raf.close() }
        file.delete()
    }

    companion object {
        private const val PIECE = 1024 * 1024

        /** A temporary copy; with [keepContent] it starts as the file on the share. */
        fun create(dir: File, remotePath: String, store: ShareStore, keepContent: Boolean): SpoolFile {
            dir.mkdirs()
            val file = File.createTempFile("spool", ".part", dir)
            val spool = SpoolFile(remotePath, file)
            if (!keepContent) return spool
            try {
                spool.download(store)
            } catch (error: IOException) {
                spool.discard()
                throw error
            }
            return spool
        }
    }

    private fun download(store: ShareStore) {
        var offset = 0L
        while (true) {
            val piece = store.read(remotePath, offset, PIECE)
            if (piece.isEmpty()) return
            raf.seek(offset)
            raf.write(piece)
            offset += piece.size
        }
    }
}
