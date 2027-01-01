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
import kotlinx.coroutines.withTimeout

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
            val line = ByteArrayOutputStream(256)
            while (true) {
                if (!input.hasRemaining()) {
                    input.clear()
                    val count = transfer(input, writing = false)
                    input.flip()
                    if (count < 0) {
                        if (line.size() == 0) return null
                        break
                    }
                    continue
                }
                val byte = input.get().toInt() and 255
                if (byte == 10) break
                if (line.size() >= maxBytes) return Result.failure(IllegalStateException("控制消息超过 ${maxBytes} B 上限"))
                line.write(byte)
            }
            return Result.success(line.toString(Charsets.UTF_8.name()).trimEnd('\r'))
        }
    }
}
