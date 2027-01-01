package org.lineageos.pcfiles.core

import java.io.File

/**
 * Why an item could not be written into [folder]. java.io gives no errno, only the system's text, "open failed:
 * EROFS (Read-only file system)" on Android and "path (Read-only file system)" on a desktop JVM, so read-only and
 * full disks are told by that text. A folder the person may not write in (a Linux system's root-owned folders on
 * a disk from Disks) also fails mkdir and rename with no text at all, so that case is asked to the folder itself;
 * asking the folder also keeps an unreadable source from being blamed on the target.
 */
object WriteFailures {
    private val BY_MESSAGE = listOf(
        "(Read-only file system)" to TransferFailure.READ_ONLY,
        "(No space left on device)" to TransferFailure.NO_SPACE,
        "(Disk quota exceeded)" to TransferFailure.NO_SPACE,
    )

    fun classify(error: Throwable, folder: File?): TransferFailure {
        val message = error.message.orEmpty()
        BY_MESSAGE.firstOrNull { (text, _) -> message.contains(text) }?.let { return it.second }
        if (folder != null && folder.isDirectory && !folder.canWrite()) return TransferFailure.NO_PERMISSION
        return TransferFailure.IO
    }
}
