package org.lineageos.pcfiles.core

import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.Files

/** Stops a long operation from another thread; the operation checks it between steps. */
class CancelToken {
    @Volatile
    var isCancelled: Boolean = false
        private set

    fun cancel() {
        isCancelled = true
    }

    internal fun check() {
        if (isCancelled) throw CancelledException()
    }
}

internal class CancelledException : RuntimeException()

enum class TransferFailure { INTO_ITSELF, NOT_FOUND, EXISTS, IO, NO_PERMISSION, READ_ONLY, NO_SPACE }

/**
 * An item an operation could not handle; [detail] is the system's message, for the log; [folder] is the folder it
 * was going into, when the failure is about that folder (no permission, read only, full).
 */
data class TransferError(val path: String, val failure: TransferFailure, val detail: String? = null, val folder: String? = null)

internal fun File.isSymlink(): Boolean = Files.isSymbolicLink(toPath())

/** The children of a folder, by name, or an error when it cannot be read. */
internal fun File.readChildren(): List<File> =
    listFiles()?.sortedBy { it.name } ?: throw IOException("Cannot read $path")

object DirectoryLister {
    /** The items of [dir]; folders carry how many items they hold. */
    fun list(dir: File, includeHidden: Boolean): List<FileEntry> {
        if (!dir.isDirectory) throw FileNotFoundException(dir.path)
        val children = dir.listFiles() ?: throw IOException("Cannot read ${dir.path}")
        return children.filter { includeHidden || !it.name.startsWith(".") }.map { entryFor(it, includeHidden) }
    }

    fun entryFor(file: File, includeHidden: Boolean = false): FileEntry {
        val isDirectory = file.isDirectory
        val count = file.takeIf { isDirectory }?.list()?.count { includeHidden || !it.startsWith(".") }
        return FileEntry(file.path, file.name, isDirectory, if (isDirectory) 0 else file.length(), file.lastModified(), count)
    }
}

data class DeleteResult(val errors: List<TransferError>, val isCancelled: Boolean)

/** Permanent deletion (no trash): symbolic links are removed, never followed. */
object Deleter {
    fun delete(paths: List<String>, cancel: CancelToken, onProgress: (done: Int, total: Int) -> Unit): DeleteResult {
        val total = paths.sumOf { countItems(File(it)) }
        var done = 0
        val errors = mutableListOf<TransferError>()
        try {
            paths.forEach { path ->
                try {
                    deleteTree(File(path), cancel) { onProgress(++done, total) }
                } catch (error: IOException) {
                    errors += TransferError(path, TransferFailure.IO, error.message)
                }
            }
        } catch (_: CancelledException) {
            return DeleteResult(errors, isCancelled = true)
        }
        return DeleteResult(errors, isCancelled = false)
    }

    fun deleteTree(file: File, cancel: CancelToken = CancelToken(), onEach: () -> Unit = {}) {
        cancel.check()
        if (!file.exists() && !file.isSymlink()) throw FileNotFoundException(file.path)
        if (file.isDirectory && !file.isSymlink()) file.readChildren().forEach { deleteTree(it, cancel, onEach) }
        if (!file.delete()) throw IOException("Cannot delete ${file.path}")
        onEach()
    }

    private fun countItems(file: File): Int {
        if (!file.isDirectory || file.isSymlink()) return 1
        return 1 + file.listFiles().orEmpty().sumOf { countItems(it) }
    }
}

/** Bytes, files and folders of a selection (the selected folders themselves are not counted). */
data class DirStats(val bytes: Long, val files: Int, val folders: Int) {
    operator fun plus(other: DirStats) = DirStats(bytes + other.bytes, files + other.files, folders + other.folders)

    companion object {
        val ZERO = DirStats(0, 0, 0)
    }
}

object DirectoryStats {
    private const val UPDATE_EVERY = 100

    /** Counts below [files]; [onUpdate] gets the running total now and then and the final one. */
    fun measure(files: List<File>, cancel: CancelToken, onUpdate: (DirStats) -> Unit = {}): DirStats {
        var stats = DirStats.ZERO
        var seen = 0
        val pending = ArrayDeque<File>()
        files.forEach { top ->
            if (top.isDirectory && !top.isSymlink()) pending.addAll(top.listFiles().orEmpty()) else stats += sizeOf(top)
        }
        while (pending.isNotEmpty() && !cancel.isCancelled) {
            val file = pending.removeFirst()
            val isFolder = file.isDirectory && !file.isSymlink()
            if (isFolder) pending.addAll(file.listFiles().orEmpty())
            stats += if (isFolder) DirStats(0, 0, 1) else sizeOf(file)
            if (++seen % UPDATE_EVERY == 0) onUpdate(stats)
        }
        onUpdate(stats)
        return stats
    }

    private fun sizeOf(file: File) = DirStats(file.length(), 1, 0)
}

object FolderSearch {
    /** Items of [root] (and below it when [recursive]) whose names match [query]; the trash is left out. */
    fun search(root: File, query: String, recursive: Boolean, includeHidden: Boolean, cancel: CancelToken): Sequence<FileEntry> =
        sequence {
            val pending = ArrayDeque<File>().apply { add(root) }
            while (pending.isNotEmpty() && !cancel.isCancelled) {
                val children = pending.removeFirst().listFiles()?.sortedBy { it.name } ?: continue
                for (child in children) {
                    if (cancel.isCancelled) return@sequence
                    if (!isSearchable(child, includeHidden)) continue
                    if (SearchText.matches(child.name, query)) yield(DirectoryLister.entryFor(child, includeHidden))
                    if (recursive && child.isDirectory && !child.isSymlink()) pending.addLast(child)
                }
            }
        }

    private fun isSearchable(file: File, includeHidden: Boolean): Boolean =
        file.name != TrashCan.FOLDER && (includeHidden || !file.name.startsWith("."))
}

object RecentFiles {
    /** The newest files, without folders and without anything inside a hidden folder (the trash, caches). */
    fun pick(entries: List<FileEntry>, limit: Int): List<FileEntry> = pickBy(entries, limit) { it.modified }

    /** Files changed lately and files opened from the app, newest change or use first. */
    fun merge(changed: List<FileEntry>, opened: List<FileEntry>, uses: RecentUses, limit: Int): List<FileEntry> {
        val usedAt = uses.items.associate { it.path to it.usedAt }
        val all = (opened + changed).distinctBy { it.path }
        return pickBy(all, limit) { maxOf(it.modified, usedAt[it.path] ?: 0L) }
    }

    private fun pickBy(entries: List<FileEntry>, limit: Int, time: (FileEntry) -> Long): List<FileEntry> =
        entries.filter { !it.isDirectory && it.path.split('/').none { part -> part.startsWith(".") } }
            .sortedByDescending(time)
            .take(limit)
}

/** A file opened from the app and when. */
data class RecentUse(val path: String, val usedAt: Long)

/** Files opened from the app, latest first. */
data class RecentUses(val items: List<RecentUse>) {
    fun add(path: String, usedAt: Long) =
        RecentUses((listOf(RecentUse(path, usedAt)) + items.filterNot { it.path == path }).take(LIMIT))

    fun remove(path: String) = RecentUses(items.filterNot { it.path == path })

    fun encode(): String = items.joinToString("\n") { "${it.usedAt}\t${PercentCoding.encode(it.path)}" }

    companion object {
        const val LIMIT = 100
        val EMPTY = RecentUses(emptyList())

        fun parse(text: String) = RecentUses(
            text.lines().mapNotNull { line ->
                val time = line.substringBefore('\t').toLongOrNull() ?: return@mapNotNull null
                PercentCoding.decode(line.substringAfter('\t'))?.let { RecentUse(it, time) }
            },
        )
    }
}
