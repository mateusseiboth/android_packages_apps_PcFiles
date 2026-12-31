package org.lineageos.pcfiles.core

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files

/** What to do when the target already has an item with that name. Two folders REPLACE by merging. */
enum class ConflictChoice { REPLACE, SKIP, KEEP_BOTH, CANCEL }

data class ConflictAnswer(val choice: ConflictChoice, val applyToAll: Boolean = false)

data class Conflict(val source: FileEntry, val target: FileEntry) {
    val isFolderMerge: Boolean get() = source.isDirectory && target.isDirectory
}

/** Asks the user; called on the operation's thread, so it may block until the answer comes. */
fun interface ConflictResolver {
    fun resolve(conflict: Conflict): ConflictAnswer
}

data class TransferProgress(
    val bytesDone: Long,
    val bytesTotal: Long,
    val itemsDone: Int,
    val itemsTotal: Int,
    val currentName: String,
)

fun interface ProgressListener {
    fun onProgress(progress: TransferProgress)
}

/** [done]: each top item that arrived, with the path it got. */
data class TransferResult(val done: List<Pair<String, String>>, val errors: List<TransferError>, val isCancelled: Boolean)

/**
 * Copies or moves items with java.io. Within a volume a move is a rename; otherwise files are copied
 * to a hidden ".name.part" file that replaces the target only when complete. [copyWord] names copies
 * made in the same folder, in the user's language.
 */
class TransferEngine(
    private val resolver: ConflictResolver,
    private val listener: ProgressListener = ProgressListener {},
    private val cancel: CancelToken = CancelToken(),
    private val copyWord: String = "copy",
) {
    private var bytesDone = 0L
    private var bytesTotal = 0L
    private var itemsDone = 0
    private var itemsTotal = 0
    private val errors = mutableListOf<TransferError>()

    /** Answers given "for all", one for folder merges and one for the rest. */
    private val remembered = mutableMapOf<Boolean, ConflictChoice>()

    private val conflictActions: Map<ConflictChoice, (TransferKind, File, File) -> String?> = mapOf(
        ConflictChoice.SKIP to { _, source, _ -> skip(source) },
        ConflictChoice.CANCEL to { _, _, _ -> throw CancelledException() },
        ConflictChoice.KEEP_BOTH to { kind, source, target -> place(kind, source, keepBothTarget(source, target)) },
        ConflictChoice.REPLACE to { kind, source, target -> replace(kind, source, target) },
    )

    fun run(request: TransferRequest): TransferResult {
        val (inside, valid) = request.sources.partition { Paths.isInside(request.targetDir, it) }
        errors += inside.map { TransferError(it, TransferFailure.INTO_ITSELF) }
        val totals = DirectoryStats.measure(valid.map(::File), cancel)
        bytesTotal = totals.bytes
        itemsTotal = totals.files
        val done = mutableListOf<Pair<String, String>>()
        try {
            valid.forEach { source ->
                transferTop(request.kind, File(source), File(request.targetDir))?.let { done += source to it }
            }
        } catch (_: CancelledException) {
            return TransferResult(done, errors.toList(), isCancelled = true)
        }
        return TransferResult(done, errors.toList(), isCancelled = false)
    }

    private fun transferTop(kind: TransferKind, source: File, targetDir: File): String? {
        if (!source.exists() && !source.isSymlink()) {
            errors += TransferError(source.path, TransferFailure.NOT_FOUND)
            return null
        }
        val isSameFolder = Paths.normalize(source.parent ?: "/") == Paths.normalize(targetDir.path)
        if (isSameFolder && kind == TransferKind.MOVE) return null
        if (isSameFolder) return place(kind, source, File(targetDir, copyName(source, targetDir)))
        return placeResolving(kind, source, File(targetDir, source.name))
    }

    private fun copyName(source: File, targetDir: File): String =
        ConflictNames.copyOf(source.name, copyWord, { File(targetDir, it).exists() }, source.isDirectory)

    private fun placeResolving(kind: TransferKind, source: File, target: File): String? {
        if (!target.exists() && !target.isSymlink()) return place(kind, source, target)
        return conflictActions.getValue(decide(source, target))(kind, source, target)
    }

    private fun decide(source: File, target: File): ConflictChoice {
        val isMerge = source.isDirectory && target.isDirectory
        remembered[isMerge]?.let { return it }
        val answer = resolver.resolve(Conflict(DirectoryLister.entryFor(source, true), DirectoryLister.entryFor(target, true)))
        if (answer.applyToAll) remembered[isMerge] = answer.choice
        return answer.choice
    }

    private fun skip(source: File): String? {
        val stats = DirectoryStats.measure(listOf(source), cancel)
        bytesDone += stats.bytes
        itemsDone += stats.files
        report(source.name)
        return null
    }

    private fun keepBothTarget(source: File, target: File): File {
        val dir = target.parentFile
        return File(dir, ConflictNames.keepBoth(target.name, source.isDirectory) { File(dir, it).exists() })
    }

    private fun replace(kind: TransferKind, source: File, target: File): String? {
        if (source.isDirectory && target.isDirectory) return merge(kind, source, target)
        return guarded(source, target) {
            if (target.isDirectory && !target.isSymlink()) Deleter.deleteTree(target, cancel)
            if (source.isDirectory && !target.delete()) throw IOException("Cannot replace ${target.path}")
            placeUnguarded(kind, source, target, overwrite = true)
        }
    }

    /** Two folders: the source's items go into the target one by one, each with its own conflicts. */
    private fun merge(kind: TransferKind, source: File, target: File): String? = guarded(source, target) {
        source.readChildren().forEach { child -> placeResolving(kind, child, File(target, child.name)) }
        if (kind == TransferKind.MOVE) source.delete()
        target.path
    }

    private fun place(kind: TransferKind, source: File, target: File): String? =
        guarded(source, target) { placeUnguarded(kind, source, target, overwrite = false) }

    private fun placeUnguarded(kind: TransferKind, source: File, target: File, overwrite: Boolean): String {
        cancel.check()
        if (kind == TransferKind.MOVE && isRenamable(source, target, overwrite)) {
            val stats = DirectoryStats.measure(listOf(source), cancel)
            if (source.renameTo(target)) {
                bytesDone += stats.bytes
                itemsDone += stats.files
                report(source.name)
                return target.path
            }
        }
        val isFolder = source.isDirectory && !source.isSymlink()
        if (isFolder) placeFolder(kind, source, target) else placeFile(kind, source, target)
        return target.path
    }

    private fun isRenamable(source: File, target: File, overwrite: Boolean): Boolean =
        !target.exists() || (overwrite && source.isFile && target.isFile)

    private fun placeFolder(kind: TransferKind, source: File, target: File) {
        if (!target.isDirectory && !target.mkdir()) throw IOException("Cannot create ${target.path}")
        source.readChildren().forEach { child -> place(kind, child, File(target, child.name)) }
        target.setLastModified(source.lastModified())
        if (kind == TransferKind.MOVE) source.delete()
    }

    private fun placeFile(kind: TransferKind, source: File, target: File) {
        if (source.isSymlink()) copyLink(source, target) else copyFile(source, target)
        if (kind == TransferKind.MOVE && !source.delete()) throw IOException("Cannot remove ${source.path}")
        itemsDone++
        report(source.name)
    }

    private fun copyLink(source: File, target: File) {
        target.delete()
        Files.createSymbolicLink(target.toPath(), Files.readSymbolicLink(source.toPath()))
    }

    private fun copyFile(source: File, target: File) {
        val part = File(target.parentFile, ".${target.name}.part")
        try {
            FileInputStream(source).use { input ->
                FileOutputStream(part).use { output -> input.copyCounting(output, source.name) }
            }
            part.setLastModified(source.lastModified())
            if (!part.renameTo(target)) throw IOException("Cannot write ${target.path}")
        } catch (error: Throwable) {
            part.delete()
            throw error
        }
    }

    private fun FileInputStream.copyCounting(output: FileOutputStream, name: String) {
        val buffer = ByteArray(BUFFER_BYTES)
        while (true) {
            cancel.check()
            val count = read(buffer)
            if (count < 0) return
            output.write(buffer, 0, count)
            bytesDone += count
            report(name)
        }
    }

    private fun report(name: String) =
        listener.onProgress(TransferProgress(bytesDone, bytesTotal, itemsDone, itemsTotal, name))

    /** One item failing (unreadable, no space) is recorded and the rest goes on; a cancel stops all. */
    private fun guarded(source: File, target: File, action: () -> String?): String? = try {
        action()
    } catch (error: IOException) {
        errors += failureOf(source, target, error)
        null
    } catch (error: SecurityException) {
        errors += failureOf(source, target, error)
        null
    }

    private fun failureOf(source: File, target: File, error: Exception): TransferError {
        val folder = target.parentFile
        val failure = WriteFailures.classify(error, folder)
        return TransferError(source.path, failure, error.message, folder?.path.takeIf { failure in FOLDER_FAILURES })
    }

    private companion object {
        const val BUFFER_BYTES = 256 * 1024
        val FOLDER_FAILURES = setOf(TransferFailure.NO_PERMISSION, TransferFailure.READ_ONLY, TransferFailure.NO_SPACE)
    }
}
