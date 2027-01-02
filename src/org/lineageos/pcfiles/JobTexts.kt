package org.lineageos.pcfiles

import android.content.Context

/** "Copying 3 items to Downloads" and the like, for the progress popup and the notification. */
object JobTexts {
    private val TITLES: Map<JobKind, Int> = mapOf(
        JobKind.COPY to R.plurals.job_copy,
        JobKind.MOVE to R.plurals.job_move,
        JobKind.TRASH to R.plurals.job_trash,
        JobKind.DELETE to R.plurals.job_delete,
        JobKind.RESTORE to R.plurals.job_restore,
        JobKind.EMPTY_TRASH to R.plurals.job_empty_trash,
        JobKind.COMPRESS to R.plurals.job_compress,
        JobKind.EXTRACT to R.plurals.job_extract,
        JobKind.IMPORT to R.plurals.job_import,
        JobKind.RIP to R.plurals.job_rip,
    )

    fun title(context: Context, job: JobState): String =
        context.resources.getQuantityString(TITLES.getValue(job.kind), job.count, job.count, job.target.orEmpty())
}
