package org.lineageos.pcfiles.apps

import android.content.ContentProviderClient
import android.content.ContentResolver
import android.database.Cursor
import android.os.Bundle
import android.os.CancellationSignal
import android.os.DeadObjectException
import android.os.OperationCanceledException
import java.io.Closeable
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.lineageos.pcfiles.core.ShareException
import org.lineageos.pcfiles.core.ShareFailure

/**
 * The binder to one app's documents provider. The client is unstable: when the provider's process dies, calls fail
 * with DeadObjectException and the next call takes a new client, instead of Android ending this app (which serves
 * the FUSE folders and the vaults) along with it. That is also why the DocumentsContract helpers that go through
 * ContentResolver.call (a stable reference) are not used: [callMethod] sends the same methods on this client.
 *
 * Every call runs on [pool] and waits at most its time limit: a provider that hangs gives an error to the folder
 * that asked, the window stays responsive, and the call is cancelled. A slow binder thread may linger until the
 * provider answers.
 */
class ProviderLink(private val resolver: ContentResolver, val authority: String, private val pool: ExecutorService) : Closeable {
    private var client: ContentProviderClient? = null

    @Synchronized
    private fun client(): ContentProviderClient =
        client ?: resolver.acquireUnstableContentProviderClient(authority)?.also { client = it }
            ?: throw ShareException(ShareFailure.UNREACHABLE, "No provider for $authority")

    @Synchronized
    private fun drop(dead: ContentProviderClient) {
        if (client !== dead) return
        client = null
        runCatching { dead.close() }
    }

    fun <T> call(timeoutMillis: Long, action: (ContentProviderClient, CancellationSignal) -> T): T {
        val current = client()
        val signal = CancellationSignal()
        val future = pool.submit(Callable { action(current, signal) })
        try {
            return future.get(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            signal.cancel()
            future.cancel(true)
            throw ShareException(ShareFailure.UNREACHABLE, "$authority did not answer in $timeoutMillis ms")
        } catch (error: ExecutionException) {
            throw translate(error.cause ?: error, current)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            future.cancel(true)
            throw InterruptedIOException("$authority: interrupted")
        }
    }

    /** A DocumentsContract method ("android:createDocument" and the like) on this client. */
    fun callMethod(method: String, extras: Bundle): Bundle? = call(CALL_MILLIS) { client, _ -> client.call(method, null, extras) }

    private fun translate(error: Throwable, current: ContentProviderClient): IOException = when (error) {
        is DeadObjectException -> ShareException(ShareFailure.UNREACHABLE, "$authority died", error).also { drop(current) }
        is IOException -> error
        is SecurityException, is UnsupportedOperationException -> ShareException(ShareFailure.DENIED, error.message, error)
        is OperationCanceledException -> ShareException(ShareFailure.UNREACHABLE, error.message, error)
        else -> (error.cause as? FileNotFoundException) ?: IOException("$authority: ${error.message}", error)
    }

    @Synchronized
    override fun close() {
        client?.let { runCatching { it.close() } }
        client = null
    }

    companion object {
        const val CALL_MILLIS = 30_000L
    }
}

/** The rows of a cursor, one after the other (the same cursor, moved). */
fun Cursor.rows(): Sequence<Cursor> = generateSequence { takeIf { it.moveToNext() } }

fun Cursor.text(column: String): String? = getColumnIndex(column).takeIf { it >= 0 && !isNull(it) }?.let(::getString)

fun Cursor.number(column: String): Long? = getColumnIndex(column).takeIf { it >= 0 && !isNull(it) }?.let(::getLong)
