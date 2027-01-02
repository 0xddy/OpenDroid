package io.opendroid.bridge.android

import io.opendroid.engine.api.BridgeChannel
import io.opendroid.engine.api.EngineErrorCode
import io.opendroid.engine.api.InstanceId
import io.opendroid.engine.api.OpenRequest
import io.opendroid.engine.api.OpenResult
import io.opendroid.engine.api.RunId
import io.opendroid.engine.api.StopReason
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.AsynchronousSocketChannel
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

internal class BridgeClientConnection(
    val socket: AsynchronousSocketChannel,
    val runId: String,
    val ownedChannels: ConcurrentHashMap<String, BridgeChannel> = ConcurrentHashMap(),
)

/**
 * Binary frame stream handler for guest AIDL `opendroid-camera` (R07).
 * Every open/frame/still strictly passes through [CameraHardwareBroker] so host toggle,
 * runtime permission, and background revocation are enforced uniformly.
 */
internal class CameraStreamSession(
    private val broker: CompositeHardwareBroker,
    private val transport: BridgeTransport,
    private val onClosed: (BridgeClientConnection) -> Unit,
) {
    private data class Frame(val kind: Int, val bytes: ByteArray?, val w: Int = 0, val h: Int = 0, val cr: Int = 0)

    suspend fun handle(conn: BridgeClientConnection, instanceId: String, runId: String) {
        val socket = conn.socket
        var sessionId: String? = null
        try {
            val peer = transport.Peer(socket)
            val openLine = peer.readLine(1024)?.getOrNull()?.trim() ?: return
            val parts = openLine.split(' ')
            if (parts.size < 3 || parts[0] != "OPEN" || parts[1] != runId) {
                writeAsciiLine(peer, "ERR STALE_SESSION invalid_open")
                return
            }
            val cameraId = parts[2]
            val req = OpenRequest(
                instanceId = InstanceId(instanceId),
                runId = RunId(runId),
                channel = BridgeChannel.CAMERA,
                parameters = mapOf("cameraId" to cameraId),
            )
            var result = broker.open(req)
            // Handle brief async close-before-reopen overlap when Camera2 switches BACK <-> FRONT.
            if (result is OpenResult.Rejected && result.errorCode == EngineErrorCode.BUSY) {
                withTimeoutOrNull(120L) { broker.camera.awaitRelease() }
                result = broker.open(req)
            }
            when (result) {
                is OpenResult.Rejected -> {
                    writeAsciiLine(peer, "ERR ${result.errorCode.name} ${result.message.replace('\n', ' ')}")
                    return
                }
                is OpenResult.Granted -> {
                    sessionId = result.sessionId
                    conn.ownedChannels[result.sessionId] = BridgeChannel.CAMERA
                    if (!broker.camera.hasActiveSession(result.sessionId)) {
                        writeAsciiLine(peer, "ERR REVOKED revoked_during_open")
                        return
                    }
                    writeAsciiLine(peer, "OK ${result.sessionId}")
                }
            }

            val sid = sessionId
            coroutineScope {
                val preview = Channel<Frame>(Channel.CONFLATED)
                val replies = Channel<Frame>(2)
                var stream: Job? = null
                val writer = launch {
                    try {
                        while (socket.isOpen) {
                            val frame = select<Frame> {
                                replies.onReceive { it }
                                preview.onReceive { it }
                            }
                            if (!broker.camera.hasActiveSession(sid)) break
                            val payload = frame.bytes ?: ByteArray(0)
                            val header = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
                                .putInt(if (payload.isEmpty()) 0 else frame.kind)
                                .putInt(frame.w).putInt(frame.h).putInt(frame.cr).putInt(payload.size)
                            peer.write(header.array(), payload)
                        }
                    } finally {
                        runCatching { socket.close() }
                    }
                }
                try {
                    while (socket.isOpen) {
                        val line = peer.readLine(512)?.getOrNull()?.trim() ?: break
                        if (line == "CLOSE" || !broker.camera.hasActiveSession(sid)) break
                        when {
                            line == "STREAM" && stream == null -> {
                                stream = launch {
                                    try {
                                        broker.camera.previewFrames(sid).collect { frame ->
                                            preview.trySend(Frame(1, frame.nv21Bytes, frame.width, frame.height, if (frame.crFirst) 1 else 0))
                                        }
                                    } finally {
                                        runCatching { socket.close() }
                                    }
                                }
                            }
                            line == "FRAME" && stream == null -> {
                                val frame = withTimeoutOrNull(225L) { broker.camera.previewFrames(sid).first() }
                                if (frame == null) replies.send(Frame(0, null))
                                else replies.send(Frame(1, frame.nv21Bytes, frame.width, frame.height, if (frame.crFirst) 1 else 0))
                            }
                            line.startsWith("STILL") -> {
                                val stillParts = line.split(' ')
                                val quality = stillParts.getOrNull(1)?.toIntOrNull() ?: 85
                                val orientation = stillParts.getOrNull(2)?.toIntOrNull() ?: 0
                                replies.send(Frame(2, broker.camera.capturePhoto(sid, quality, orientation).getOrNull()))
                            }
                            else -> replies.send(Frame(0, null))
                        }
                    }
                } finally {
                    stream?.cancel()
                    writer.cancel()
                    replies.cancel()
                    preview.cancel()
                    runCatching { socket.close() }
                }
            }
        } catch (_: Exception) {
            // Client closed or server stopped
        } finally {
            onClosed(conn)
            sessionId?.let { sid ->
                conn.ownedChannels.remove(sid)
                runCatching { broker.close(sid, StopReason.DISCONNECTED) }
            }
            runCatching { socket.close() }
        }
    }

    private suspend fun writeAsciiLine(peer: BridgeTransport.Peer, line: String) {
        peer.write((line + "\n").toByteArray(Charsets.UTF_8))
    }
}
