package io.opendroid.engine.api

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Test

class CompletionRuntimeTest {
    private fun exercise(block: suspend CoroutineScope.(CompletionRuntime) -> Unit) = runBlocking {
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            withTimeout(5_000) { block(CompletionRuntime(owner, capacity = 96, controlReserve = 1)) }
        } finally {
            owner.cancel()
        }
    }

    @Test
    fun batchesMatchReverseCompletionsAndRejectDuplicates() = exercise { runtime ->
        val queue = Channel<Pair<Int, CompletionRuntime.Request<Int>>>(96)
        val work = List(96) { i -> async { runtime.submit<Int> { queue.trySend(i to it) } } }
        val tickets = List(96) { queue.receive() }
        assertEquals(96, tickets.map { it.second.id }.distinct().size)
        for ((i, request) in tickets.reversed()) {
            assertTrue(request.complete(i))
            assertFalse(request.complete(-1))
        }
        assertEquals((0 until 96).toList(), work.awaitAll())
    }

    @Test
    fun synchronousBurstHandsOverflowToWorkerWithoutRecursiveDispatch() = exercise { runtime ->
        val queue = Channel<CompletionRuntime.Request<Int>>(96)
        val work = List(96) { async { runtime.submit<Int> { queue.trySend(it) } } }
        val tickets = List(96) { queue.receive() }
        runtime.submit<Unit>(CompletionRuntime.Lane.CONTROL) { batch ->
            tickets.forEachIndexed { i, request -> request.complete(i) }
            batch.complete(Unit)
        }
        assertEquals((0 until 96).toList(), work.awaitAll().sorted())
    }

    @Test
    fun controlSurvivesSaturatedDataAndCancelledWaiter() = exercise { runtime ->
        val started = Channel<Unit>(96)
        val work = List(96) { async { runtime.submit<Unit> { started.trySend(Unit) } } }
        repeat(96) { started.receive() }
        assertNull(withTimeoutOrNull(50) { runtime.submit<Unit> { fail("no available data slot") } })
        assertEquals("stop", runtime.submit<String>(CompletionRuntime.Lane.CONTROL) { it.complete("stop") })
        work.forEach { it.cancelAndJoin() }
        assertEquals(1, runtime.submit<Int> { it.complete(1) })
    }

    @Test
    fun cancellationInvalidatesLateCallbacksAndReleasesRegistration() = exercise { runtime ->
        val registered = CompletableDeferred<CompletionRuntime.Request<Unit>>()
        val cancelled = CompletableDeferred<Unit>()
        val job = async {
            runtime.submit<Unit> {
                it.onCancel { cancelled.complete(Unit) }
                registered.complete(it)
            }
        }
        val ticket = registered.await()
        job.cancelAndJoin()
        cancelled.await()
        assertFalse(ticket.complete(Unit))
        var immediate = false
        ticket.onCancel { immediate = true }
        assertTrue(immediate)
        assertTrue(runCatching { runtime.submit<Unit>(timeoutMs = 30) {} }.exceptionOrNull() is kotlinx.coroutines.TimeoutCancellationException)
    }

    @Test
    fun registrationFailureDoesNotStopTheQueue() = exercise { runtime ->
        val failure = IllegalStateException("registration failed")
        val error = runCatching { runtime.submit<Unit> { throw failure } }.exceptionOrNull()
        assertTrue(error is IllegalStateException)
        assertEquals(failure.message, error?.message)
        runtime.awaitSignal(CompletableDeferred(Unit))
    }

    @Test
    fun shutdownReleasesPendingAndQueuedRequests() = runBlocking {
        withTimeout(5_000) {
            val owner = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val runtime = CompletionRuntime(owner, capacity = 1)
            val armed = CompletableDeferred<Unit>()
            val work = List(3) { async { runtime.submit<Unit> { armed.complete(Unit) } } }
            armed.await()
            owner.cancel()
            for (job in work) {
                assertTrue(runCatching { job.await() }.exceptionOrNull() is CancellationException)
            }
        }
    }
}
