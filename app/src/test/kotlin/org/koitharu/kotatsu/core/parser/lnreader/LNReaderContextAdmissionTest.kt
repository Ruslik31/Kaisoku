package org.koitharu.kotatsu.core.parser.lnreader

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class LNReaderContextAdmissionTest {
    private class Context(val chapter: String, val closeError: Throwable? = null) : AutoCloseable {
        var closed = 0
        override fun close() { closed++; closeError?.let { throw it } }
    }

    @Test fun independentChaptersCanBothStartAndKeepTheirOwnContent() = runTest {
        val admission = LNReaderContextAdmission()
        val release = CompletableDeferred<Unit>()
        val first = Context("same-plugin/title-one/chapter-one")
        val second = Context("same-plugin/title-two/chapter-two")
        val started = mutableListOf<String>()
        val jobs = listOf(first, second).map { owned -> async {
            admission.use({ owned }) { context ->
                started += context.chapter
                release.await()
                "content:${context.chapter}"
            }
        } }
        runCurrent()
        assertEquals(listOf(first.chapter, second.chapter), started)
        assertEquals(0, first.closed)
        assertEquals(0, second.closed)
        release.complete(Unit)
        assertEquals(listOf("content:${first.chapter}", "content:${second.chapter}"), jobs.map { it.await() })
        assertEquals(1, first.closed)
        assertEquals(1, second.closed)
    }

    @Test fun fifthContextWaitsForTheGlobalFourContextBudget() = runTest {
        val admission = LNReaderContextAdmission()
        val release = List(5) { CompletableDeferred<Unit>() }
        val created = mutableListOf<Context>()
        val jobs = (0..4).map { index -> async {
            admission.use({ Context("chapter-$index").also(created::add) }) { release[index].await() }
        } }
        runCurrent()
        assertEquals(4, created.size)
        release[0].complete(Unit)
        runCurrent()
        assertEquals(5, created.size)
        release.forEach { it.complete(Unit) }
        jobs.forEach { it.await() }
        assertTrue(created.all { it.closed == 1 })
    }

    @Test fun canceledWaiterDoesNotCreateOrCloseAnotherOperationsContext() = runTest {
        val admission = LNReaderContextAdmission(1)
        val release = CompletableDeferred<Unit>()
        val holder = Context("holder")
        val running = async { admission.use({ holder }) { release.await() } }
        runCurrent()
        var created = false
        val waiting = async { admission.use({ created = true; Context("waiter") }) { } }
        runCurrent()
        waiting.cancelAndJoin()
        assertFalse(created)
        assertEquals(0, holder.closed)
        release.complete(Unit)
        running.await()
        assertEquals(1, holder.closed)
        val next = Context("next")
        admission.use({ next }) { assertEquals("next", it.chapter) }
        assertEquals(1, next.closed)
    }

    @Test fun cancellationDuringCreationClosesTheReturnedContextWithoutRunningItsChapter() = runTest {
        val admission = LNReaderContextAdmission(1)
        val releaseCreation = CompletableDeferred<Unit>()
        val owned = Context("creating")
        var ran = false
        val job = async {
            admission.use({ releaseCreation.await(); owned }) { ran = true }
        }
        runCurrent()
        job.cancel()
        releaseCreation.complete(Unit)
        job.join()
        assertFalse(ran)
        assertEquals(1, owned.closed)
        val next = Context("next")
        admission.use({ next }) { }
        assertEquals(1, next.closed)
    }

    @Test fun cancelingOneRunningContextDoesNotCloseOrCancelTheOther() = runTest {
        val admission = LNReaderContextAdmission()
        val first = Context("one")
        val second = Context("two")
        val release = CompletableDeferred<Unit>()
        val canceled = async { admission.use({ first }) { awaitCancellation() } }
        val survivor = async { admission.use({ second }) { release.await(); it.chapter } }
        runCurrent()
        canceled.cancelAndJoin()
        assertEquals(1, first.closed)
        assertEquals(0, second.closed)
        assertTrue(survivor.isActive)
        release.complete(Unit)
        assertEquals("two", survivor.await())
        assertEquals(1, second.closed)
    }

    @Test fun constructionFailureReturnsThePermitForTheNextOperation() = runTest {
        val admission = LNReaderContextAdmission(1)
        try {
            admission.use<Context, Unit>({ error("construction failed") }) { fail("Must not run") }
            fail("Expected construction failure")
        } catch (error: IllegalStateException) {
            assertEquals("construction failed", error.message)
        }
        val next = Context("next")
        admission.use({ next }) { }
        assertEquals(1, next.closed)
    }

    @Test fun operationAndCloseFailuresRetainTheOriginalFailureAndReleaseThePermit() = runTest {
        val admission = LNReaderContextAdmission(1)
        val operation = IllegalArgumentException("chapter failed")
        val cleanup = IllegalStateException("close failed")
        val owned = Context("failed", cleanup)
        try {
            admission.use({ owned }) { throw operation }
            fail("Expected operation failure")
        } catch (error: IllegalArgumentException) {
            assertSame(operation, error)
            val suppressed = error.suppressed.single()
            assertEquals(cleanup.javaClass, suppressed.javaClass)
            assertEquals(cleanup.message, suppressed.message)
            // Coroutine stack recovery can copy the cleanup error while retaining its cause.
            assertTrue(generateSequence(suppressed) { it.cause }.any { it === cleanup })
        }
        assertEquals(1, owned.closed)
        val next = Context("next")
        admission.use({ next }) { }
        assertEquals(1, next.closed)
    }
}
