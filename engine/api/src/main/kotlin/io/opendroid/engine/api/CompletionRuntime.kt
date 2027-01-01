package io.opendroid.engine.api

import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout

/**
 * Process-local submission and completion queues. Each in-flight request
 * reserves one slot until delivered or cancelled. Queue entries are indexed
 * by the same token used on the helper wire, so cancellation is O(1).
 * Registration must be non-blocking. The first producer drains one batch.
 */
class CompletionRuntime(
    private val scope: CoroutineScope,
    capacity: Int = 192,
    controlReserve: Int = 32,
) {
    enum class Lane { DATA, CONTROL }

    class Request<T> internal constructor(
        val id: Long,
        private val runtime: CompletionRuntime,
    ) {
        internal val reply = CompletableDeferred<Result<T>>()

        fun complete(value: T) = finish(Result.success(value))
        fun fail(error: Throwable) = finish(Result.failure(error))
        private fun finish(result: Result<T>) = runtime.publish(id) { reply.complete(result) }

        // Registration after a concurrent cancellation runs the hook immediately.
        fun onCancel(cancel: () -> Unit) {
            reply.invokeOnCompletion { if (it is CancellationException) cancel() }
        }
    }

    private val data = Semaphore(capacity)
    private val control = Semaphore(controlReserve)
    private val sequence = AtomicLong()
    private val gate = Any()
    private val active = HashMap<Long, Request<*>>()
    private val submissions = LinkedHashMap<Long, () -> Unit>()
    private val completions = LinkedHashMap<Long, () -> Unit>()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var draining = false
    private var closed = false

    init {
        scope.launch(Dispatchers.Default) {
            for (signal in wake) pump()
        }.invokeOnCompletion {
            val abandoned = synchronized(gate) {
                closed = true
                submissions.clear()
                completions.clear()
                active.values.toList().also { active.clear() }
            }
            wake.close()
            abandoned.forEach { it.reply.cancel() }
        }
    }

    // The caller that finds an idle queue owns its first batch. This avoids
    // a dispatcher hop on both sides of every short socket transfer. A
    // callback invoked synchronously by arm() just enqueues its completion.
    // Only overflow is handed to the worker. User code runs outside gate.
    private fun claimLocked(): Boolean {
        if (draining) return false
        draining = true
        return true
    }

    private fun pump() {
        try {
            drain(submissions)
            drain(completions)
        } finally {
            val more = synchronized(gate) {
                val pending = submissions.isNotEmpty() || completions.isNotEmpty()
                if (!pending) draining = false
                pending
            }
            if (more) wake.trySend(Unit)
        }
    }

    private fun drain(queue: LinkedHashMap<Long, () -> Unit>) {
        repeat(32) {
            val task = take(queue) ?: return
            task()
        }
    }

    private fun take(queue: LinkedHashMap<Long, () -> Unit>): (() -> Unit)? = synchronized(gate) {
        val key = queue.keys.firstOrNull() ?: return null
        if (queue === completions) active.remove(key)
        queue.remove(key)
    }

    private fun publish(id: Long, deliver: () -> Unit): Boolean {
        val owner = synchronized(gate) {
            if (id !in active || id in completions) return false
            completions[id] = deliver
            claimLocked()
        }
        if (owner) pump()
        return true
    }

    suspend fun <T> submit(
        lane: Lane = Lane.DATA,
        timeoutMs: Long = Long.MAX_VALUE,
        arm: (Request<T>) -> Unit,
    ): T = if (timeoutMs == Long.MAX_VALUE) {
        enqueue(lane, arm)
    } else {
        withTimeout(timeoutMs) { enqueue(lane, arm) }
    }

    private suspend fun <T> enqueue(lane: Lane, arm: (Request<T>) -> Unit): T {
        val permits = if (lane == Lane.DATA) data else control
        return permits.withPermit {
            val id = sequence.incrementAndGet()
            val request = Request<T>(id, this@CompletionRuntime)
            val owner = synchronized(gate) {
                if (closed || !scope.isActive) throw CancellationException("Runtime stopped")
                active[id] = request
                submissions[id] = {
                    if (request.reply.isActive) {
                        try {
                            arm(request)
                        } catch (e: Exception) {
                            request.fail(e)
                        }
                    }
                }
                claimLocked()
            }
            try {
                if (owner) pump()
                request.reply.await().getOrThrow()
            } finally {
                synchronized(gate) {
                    active.remove(id)
                    submissions.remove(id)
                    completions.remove(id)
                }
                request.reply.cancel()
            }
        }
    }

    /** A callback may have fired before its consumer became active. */
    suspend fun awaitSignal(signal: Deferred<Unit>) = submit<Unit>(Lane.CONTROL) { request ->
        val registration = signal.invokeOnCompletion { error ->
            if (error == null) request.complete(Unit) else request.fail(error)
        }
        request.onCancel { registration.dispose() }
    }

    // Native handles have to be reclaimed even after the owning scope exits.
    fun release(cleanup: () -> Unit) {
        Dispatchers.IO.dispatch(EmptyCoroutineContext, Runnable(cleanup))
    }
}
