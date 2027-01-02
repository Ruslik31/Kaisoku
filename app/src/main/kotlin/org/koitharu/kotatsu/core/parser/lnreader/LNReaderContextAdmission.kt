package org.koitharu.kotatsu.core.parser.lnreader

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** Limits native VM memory while independent operations retain their own context and cancellation. */
internal class LNReaderContextAdmission(maxContexts: Int = 4) {
    private val permits = Semaphore(maxContexts)

    suspend fun <T : AutoCloseable, R> use(create: suspend () -> T, block: suspend (T) -> R): R = permits.withPermit {
        val operation = currentCoroutineContext()
        var owned: T? = null
        var failure: Throwable? = null
        try {
            operation.ensureActive()
            // Record ownership before cancellation can discard a freshly created native context.
            // The factory retains responsibility for cleaning up an unsuccessful construction.
            withContext(NonCancellable) { owned = create() }
            operation.ensureActive()
            block(checkNotNull(owned))
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            owned?.let { context ->
                try {
                    withContext(NonCancellable) { context.close() }
                } catch (closeError: Throwable) {
                    val prior = failure
                    if (prior != null) prior.addSuppressed(closeError) else throw closeError
                }
            }
        }
    }
}
