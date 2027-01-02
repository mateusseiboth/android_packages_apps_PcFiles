package org.lineageos.pcfiles

import android.os.SystemClock
import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.lineageos.pcfiles.core.CancelToken
import org.lineageos.pcfiles.core.Conflict
import org.lineageos.pcfiles.core.ConflictAnswer
import org.lineageos.pcfiles.core.ConflictChoice
import org.lineageos.pcfiles.core.ConflictResolver
import org.lineageos.pcfiles.core.ProgressListener
import org.lineageos.pcfiles.core.TransferError
import org.lineageos.pcfiles.core.TransferFailure
import org.lineageos.pcfiles.core.TransferProgress
import org.lineageos.pcfiles.core.UndoStep

enum class JobKind { COPY, MOVE, TRASH, DELETE, RESTORE, EMPTY_TRASH, COMPRESS, EXTRACT, IMPORT, RIP }

/** A running operation, for the progress popup and the notification. [target] is the folder's name. */
data class JobState(
    val id: Long,
    val kind: JobKind,
    val count: Int,
    val target: String?,
    val progress: TransferProgress? = null,
) {
    /** 0..1, or null while the size is not known yet. */
    val fraction: Float?
        get() {
            val p = progress ?: return null
            if (p.bytesTotal > 0) return (p.bytesDone.toFloat() / p.bytesTotal).coerceIn(0f, 1f)
            if (p.itemsTotal > 0) return (p.itemsDone.toFloat() / p.itemsTotal).coerceIn(0f, 1f)
            return null
        }
}

/** A conflict waiting for the user; the operation's thread waits on [answer]. */
data class PendingConflict(val jobId: Long, val conflict: Conflict, val answer: CompletableDeferred<ConflictAnswer>)

/** What an operation did: items to select, how to undo it, what failed, folders to reload. */
data class JobOutcome(
    val select: List<String> = emptyList(),
    val undo: UndoStep? = null,
    val errors: List<TransferError> = emptyList(),
    val isCancelled: Boolean = false,
    val changedFolders: Set<String> = emptySet(),
)

data class JobFinished(val jobId: Long, val kind: JobKind, val window: Int, val outcome: JobOutcome)

/** Handed to an operation: its cancel token, progress reporting and conflict questions. */
class JobContext(val cancel: CancelToken, val progress: ProgressListener, val resolver: ConflictResolver)

/**
 * Runs file operations off the main thread, two at a time, for every window. They go on when the window
 * closes; a foreground service keeps the process alive while any runs for more than a moment.
 */
class FileJobs(private val services: FilesServices) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(2))
    private val ids = AtomicLong()
    private val cancels = ConcurrentHashMap<Long, CancelToken>()
    private val lastReport = ConcurrentHashMap<Long, Long>()

    val jobs = MutableStateFlow<List<JobState>>(emptyList())
    val conflicts = MutableStateFlow<List<PendingConflict>>(emptyList())
    val finished = MutableSharedFlow<JobFinished>(extraBufferCapacity = 32)

    fun start(kind: JobKind, count: Int, target: String?, window: Int, work: (JobContext) -> JobOutcome): Long {
        val id = ids.incrementAndGet()
        val cancel = CancelToken()
        cancels[id] = cancel
        jobs.update { it + JobState(id, kind, count, target) }
        scope.launch { keepAliveIfLong(id) }
        scope.launch {
            val outcome = runSafely { work(JobContext(cancel, ProgressListener { report(id, it) }, resolverFor(id, cancel))) }
            logErrors(kind, outcome)
            cancels.remove(id)
            lastReport.remove(id)
            jobs.update { list -> list.filterNot { it.id == id } }
            outcome.undo?.let { step -> services.undo.update { it.push(step) } }
            services.changes.emit(outcome.changedFolders)
            finished.emit(JobFinished(id, kind, window, outcome))
        }
        return id
    }

    fun cancel(id: Long) {
        cancels[id]?.cancel()
        conflicts.value.filter { it.jobId == id }.forEach { it.answer.complete(ConflictAnswer(ConflictChoice.CANCEL)) }
    }

    fun answer(pending: PendingConflict, answer: ConflictAnswer) {
        pending.answer.complete(answer)
    }

    private suspend fun keepAliveIfLong(id: Long) {
        delay(KEEP_ALIVE_AFTER_MILLIS)
        if (jobs.value.any { it.id == id }) JobService.start(services.app)
    }

    private fun runSafely(work: () -> JobOutcome): JobOutcome = try {
        work()
    } catch (error: RuntimeException) {
        Log.e("PcFiles", "Operation failed", error)
        JobOutcome(errors = listOf(TransferError("", TransferFailure.IO, error.message)))
    }

    /** The screen shows a short reason; the system's own message goes to the log for reports. */
    private fun logErrors(kind: JobKind, outcome: JobOutcome) {
        outcome.errors.forEach { Log.w("PcFiles", "$kind failed: ${it.path}: ${it.failure} ${it.detail.orEmpty()}") }
    }

    /** Progress comes per buffer; the screen gets it a few times a second. */
    private fun report(id: Long, progress: TransferProgress) {
        val now = SystemClock.uptimeMillis()
        val isComplete = progress.bytesDone == progress.bytesTotal && progress.itemsDone == progress.itemsTotal
        if (!isComplete && now - (lastReport[id] ?: 0L) < REPORT_EVERY_MILLIS) return
        lastReport[id] = now
        jobs.update { list -> list.map { job -> job.takeUnless { it.id == id } ?: job.copy(progress = progress) } }
    }

    private fun resolverFor(id: Long, cancel: CancelToken) = ConflictResolver { conflict ->
        if (cancel.isCancelled) return@ConflictResolver ConflictAnswer(ConflictChoice.CANCEL)
        val pending = PendingConflict(id, conflict, CompletableDeferred())
        conflicts.update { it + pending }
        val answer = runBlocking { pending.answer.await() }
        conflicts.update { list -> list.filterNot { it === pending } }
        answer
    }

    private companion object {
        const val REPORT_EVERY_MILLIS = 150L
        const val KEEP_ALIVE_AFTER_MILLIS = 1_000L
    }
}
