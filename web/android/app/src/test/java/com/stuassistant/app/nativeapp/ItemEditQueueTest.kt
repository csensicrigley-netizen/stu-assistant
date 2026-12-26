package com.stuassistant.app.nativeapp

import java.io.IOException
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ItemEditQueueTest {
    @Test
    fun quickDraftOnlyClearsAfterItsOwnSuccessfulWrite() {
        val draft = QuickDraftSubmission()
        draft.begin("one")
        assertFalse(draft.saved("one", success = false))
        assertFalse(draft.saved("one", success = true))
        draft.begin("retry")
        assertTrue(draft.saved("retry", success = true))
        assertFalse(draft.saved("retry", success = true))
    }

    @Test
    fun delayedAcknowledgementCannotDiscardNewInputOrASecondSubmission() {
        val draft = QuickDraftSubmission()
        draft.begin("one")
        draft.resumeEditing()
        assertFalse(draft.saved("one", success = true))
        draft.begin("two")
        draft.begin("three")
        assertFalse(draft.saved("two", success = true))
        assertTrue(draft.saved("three", success = true))
    }

    private fun CoroutineScope.queue() = ItemEditQueue(
        scope = this,
        callbacks = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher,
        io = Dispatchers.IO,
    )

    @Test
    fun tapUndoRetapWritesOffThreadAndAcknowledgesInOrder() = runBlocking {
        val ui = Thread.currentThread()
        val queue = queue()
        val firstEntered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        val log = mutableListOf<String>()
        for ((index, value) in listOf(true, false, true).withIndex()) {
            queue.submit(onFinished = { failure ->
                assertNull(failure)
                assertSame(ui, Thread.currentThread())
                log.add("ack $value")
                if (index == 2) finished.complete(Unit)
            }) {
                assertFalse(Thread.currentThread() === ui)
                log.add("write $value")
                if (index == 0) {
                    firstEntered.complete(Unit)
                    release.await()
                }
            }
        }
        withTimeout(5_000L) {
            firstEntered.await()
            assertEquals(listOf("write true"), log)
            release.complete(Unit)
            finished.await()
        }
        assertEquals(listOf("write true", "ack true", "write false", "ack false", "write true", "ack true"), log)
    }

    @Test
    fun failureIsDeliveredOnceAndFollowingEditStillRuns() = runBlocking {
        val queue = queue()
        val failure = IOException("storage unavailable")
        val finished = CompletableDeferred<Unit>()
        val callbacks = mutableListOf<Exception?>()
        queue.submit({ callbacks.add(it) }) { throw failure }
        queue.submit({
            callbacks.add(it)
            finished.complete(Unit)
        }) {
            // Stack-trace recovery may wrap an IOException when it crosses dispatchers.
            val delivered = callbacks.single()
            assertTrue(delivered is IOException)
            assertEquals(failure.message, delivered?.message)
            assertTrue(generateSequence<Throwable>(delivered) { it.cause }.any { it === failure })
        }
        withTimeout(5_000L) { finished.await() }
        assertEquals(2, callbacks.size)
        assertNull(callbacks.last())
    }

    @Test
    fun closingOwnerCancelsWaitingEditsWithoutReportingSuccess() = runBlocking {
        val owner = Job(coroutineContext[Job])
        val queue = CoroutineScope(coroutineContext + owner).queue()
        val entered = CompletableDeferred<Unit>()
        val hold = CompletableDeferred<Unit>()
        var acknowledged = false
        var secondRan = false
        queue.submit({ acknowledged = true }) { entered.complete(Unit); hold.await() }
        queue.submit({ acknowledged = true }) { secondRan = true }
        try {
            withTimeout(5_000L) { entered.await() }
        } finally {
            owner.cancelAndJoin()
        }
        assertFalse(acknowledged)
        assertFalse(secondRan)
    }

    @Test
    fun rollbackWaitsForBurstAndRetainsLastConfirmedRecordsUntilReadback() {
        val confirmed = listOf(JSONObject().put("id", "one"))
        val waiting = CalendarEditState(confirmed).begin().begin().finish(failed = true)
        assertNull(waiting.rollback(null))
        val failed = waiting.finish(failed = false)
        assertTrue(failed.needsReadback)
        assertSame(confirmed, failed.rollback(null))
        val cleared = emptyList<JSONObject>()
        assertSame(cleared, failed.rollback(cleared))
        val recovered = CalendarEditState(cleared)
        assertFalse(recovered.needsReadback)
        assertNull(recovered.begin().finish(failed = false).rollback(null))
    }
}
