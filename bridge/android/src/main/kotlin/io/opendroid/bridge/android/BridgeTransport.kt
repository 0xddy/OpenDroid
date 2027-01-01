package io.opendroid.bridge.android

import io.opendroid.engine.api.CompletionRuntime
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.AsynchronousChannelGroup
import java.nio.channels.AsynchronousServerSocketChannel
import java.nio.channels.AsynchronousSocketChannel
import java.nio.channels.CompletionHandler
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

/** An accept/read/write occupies a queue slot, never an IO dispatcher thread. */
internal class BridgeTransport(private val runtime: CompletionRuntime) {
    // All runs share the same two completion threads. No parked thread per
    // accepted socket and no unbounded pool growth when many peers arrive.
    private companion object {
        val group: AsynchronousChannelGroup by lazy {
            AsynchronousChannelGroup.withFixedThreadPool(2) { task ->
                Thread(task, "OD-Bridge").apply { isDaemon = true }
            }
        }
    }

    fun listen(address: InetAddress, backlog: Int): AsynchronousServerSocketChannel {
        val server = AsynchronousServerSocketChannel.open(group)
        try {
            return server.bind(InetSocketAddress(address, 0), backlog)
        } catch (error: Exception) {
            server.close()
            throw error
        }
    }

    suspend fun accept(server: AsynchronousServerSocketChannel): AsynchronousSocketChannel {
        // Cancellation can win after the CQ has delivered a socket but
        // before the accept coroutine resumes and takes ownership.
        val accepted = AtomicReference<AsynchronousSocketChannel?>()
        try {
            return runtime.submit(CompletionRuntime.Lane.CONTROL) { ticket ->
                ticket.onCancel { runCatching { server.close() } }
                server.accept(Unit, object : CompletionHandler<AsynchronousSocketChannel, Unit> {
                    override fun completed(client: AsynchronousSocketChannel, ignored: Unit) {
                        accepted.set(client)
                        if (!ticket.complete(client)) runCatching { client.close() }
                    }

                    override fun failed(error: Throwable, ignored: Unit) {
                        ticket.fail(error)
                    }
                })
            }
        } catch (error: Exception) {
            runCatching { accepted.get()?.close() }
            throw error
        }
    }

    inner class Peer(private val channel: AsynchronousSocketChannel) {
        private val input = ByteBuffer.allocate(8192).apply { limit(0) }

        private suspend fun transfer(buffer: ByteBuffer, writing: Boolean): Int =
            runtime.submit { ticket ->
                ticket.onCancel { runCatching { channel.close() } }
                val handler = object : CompletionHandler<Int, Unit> {
                    override fun completed(count: Int, ignored: Unit) {
                        ticket.complete(count)
                    }
                    override fun failed(error: Throwable, ignored: Unit) {
                        ticket.fail(error)
                    }
                }
                if (writing) channel.write(buffer, Unit, handler) else channel.read(buffer, Unit, handler)
            }

        // A single writer owns this peer. Partial writes keep the frame
        // boundary and share one deadline for header and payload.
        suspend fun write(vararg parts: ByteArray) = withTimeout(3000L) {
            for (bytes in parts) {
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) {
                    if (transfer(buffer, writing = true) < 0) throw IOException("Bridge peer closed")
                }
            }
        }

        suspend fun readLine(maxBytes: Int): Result<String>? {
            var partial: ByteArrayOutputStream? = null
            while (true) {
                if (!input.hasRemaining()) {
                    input.clear()
                    val count = transfer(input, writing = false)
                    input.flip()
                    if (count < 0) {
                        val last = partial ?: return null
                        return Result.success(last.toString(Charsets.UTF_8.name()).trimEnd('\r'))
                    }
                    if (count == 0) continue
                }
                val bytes = input.array()
                val start = input.position()
                var end = start
                while (end < input.limit() && bytes[end] != 10.toByte()) end++
                val size = end - start
                if (size > maxBytes - (partial?.size() ?: 0)) {
                    return Result.failure(IllegalStateException("控制消息超过 ${maxBytes} B 上限"))
                }
                if (end < input.limit()) {
                    input.position(end + 1)
                    // Most control lines occupy one buffer. Decode once,
                    // without allocating a stream or copying one byte at a time.
                    val line = partial?.let {
                        it.write(bytes, start, size)
                        it.toString(Charsets.UTF_8.name())
                    } ?: String(bytes, start, size, Charsets.UTF_8)
                    return Result.success(line.trimEnd('\r'))
                }
                val pending = partial ?: ByteArrayOutputStream(size).also { partial = it }
                pending.write(bytes, start, size)
                input.position(end)
            }
        }
    }
}

/**
 * Serializes producers from the client's Default-dispatcher coroutines.
 * The first producer starts the write immediately, with no scheduler hop.
 * Additional messages queue behind the pending write and drain in batches.
 */
internal class BridgeOutbox<T>(
    private val scope: CoroutineScope,
    private val write: suspend (List<T>) -> Unit,
) {
    private val queue = ArrayDeque<T>()
    private var writing = false

    fun offer(message: T): Boolean {
        synchronized(queue) {
            if (queue.size >= 64) return false
            queue.addLast(message)
            if (writing) return true
            writing = true
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            while (true) {
                val batch = synchronized(queue) {
                    if (queue.isEmpty()) {
                        writing = false
                        return@launch
                    }
                    List(minOf(16, queue.size)) { queue.removeFirst() }
                }
                write(batch)
                if (synchronized(queue) { queue.isNotEmpty() }) yield()
            }
        }
        return true
    }
}
