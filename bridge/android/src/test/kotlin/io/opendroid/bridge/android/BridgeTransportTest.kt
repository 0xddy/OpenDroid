package io.opendroid.bridge.android

import io.opendroid.engine.api.CompletionRuntime
import java.net.InetAddress
import java.net.Socket
import java.nio.channels.AsynchronousSocketChannel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Test

class BridgeTransportTest {
    private fun exercise(block: suspend CoroutineScope.(Socket, AsynchronousSocketChannel, BridgeTransport.Peer) -> Unit) =
        runBlocking {
            val owner = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val transport = BridgeTransport(CompletionRuntime(owner))
            try {
                withTimeout(5_000) {
                    transport.listen(InetAddress.getLoopbackAddress(), 4).use { server ->
                        Socket().use { client ->
                            client.soTimeout = 2_000
                            client.connect(server.localAddress)
                            transport.accept(server).use { channel ->
                                block(client, channel, transport.Peer(channel))
                            }
                        }
                    }
                }
            } finally {
                owner.cancel()
            }
        }

    @Test
    fun readsAcrossBuffersAndPreservesBoundaries() = exercise { client, _, peer ->
        val line = "x".repeat(8191) + "连接"
        client.getOutputStream().write("$line\r\n1234\n12345\n".toByteArray())
        assertEquals(line, peer.readLine(9000)?.getOrThrow())
        assertEquals("1234", peer.readLine(4)?.getOrThrow())
        assertTrue(peer.readLine(4)?.isFailure == true)
    }

    @Test
    fun writesDuringPendingReadAndClosesOnTimeout() = exercise { client, channel, peer ->
        val read = async { withTimeoutOrNull(300) { peer.readLine(128) } }
        peer.write("header".toByteArray(), "body\n".toByteArray())
        assertEquals("headerbody", client.getInputStream().bufferedReader().readLine())
        assertNull(read.await())
        assertFalse(channel.isOpen)
    }

    @Test
    fun halfCloseDeliversRemainingBytesOnce() = exercise { client, _, peer ->
        client.getOutputStream().write("last".toByteArray())
        client.shutdownOutput()
        assertEquals("last", peer.readLine(4)?.getOrThrow())
        assertNull(peer.readLine(4))
    }
}
