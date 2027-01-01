package io.opendroid.bridge.android

import io.opendroid.engine.api.BatterySnapshot
import io.opendroid.engine.api.BridgeChannel
import io.opendroid.engine.api.BridgeDecodeResult
import io.opendroid.engine.api.BridgeRootDecision
import io.opendroid.engine.api.BridgeWireMessage
import io.opendroid.engine.api.BridgeWireProtocol
import io.opendroid.engine.api.CameraLensFacing
import io.opendroid.engine.api.EngineErrorCode
import io.opendroid.engine.api.InstanceId
import io.opendroid.engine.api.OpenRequest
import io.opendroid.engine.api.OpenResult
import io.opendroid.engine.api.RunId
import io.opendroid.engine.api.StopReason
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.BufferedWriter
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch

/**
 * Per-run IPv4 loopback hardware & root bridge server implementing BridgeWireProtocol v1
 * (docs/OpenDroid-DEV.md §4–§6) plus the binary camera frame channel consumed by guest
 * `opendroid-camera` (AIDL ICameraProvider/internal/0).
 *
 * - Only publishes its descriptor atomically after rootless/data exists (post-provisioning), never creating guest data dirs early.
 * - Closes affected client sockets immediately on host-side channel revocation so guest HAL reconnect
 *   loops exit poll() cleanly and re-OPEN once sharing resumes.
 * - Validates accepted client registration under the lifecycle lock so server shutdown never leaks sockets.
 * - Enforces bounded line reading (MAX_LINE_BYTES) while streaming from the socket.
 */
class HardwareBridgeServer(
    private val broker: CompositeHardwareBroker,
    private val instancesDir: File,
    private val scope: CoroutineScope,
    private val rootAuthorizer: (suspend (instanceId: String, runId: String, callerUid: Int, commandPreview: String) -> BridgeRootDecision)? = null,
    private val batteryProvider: ((instanceId: String) -> BatterySnapshot)? = null,
    private val vibratorHandler: ((instanceId: String, action: String, durationMs: Int, amplitude: Int, effectId: Int) -> Unit)? = null,
) {
    private class ClientConnection(
        val socket: Socket,
        val runId: String,
        val ownedChannels: ConcurrentHashMap<String, BridgeChannel> = ConcurrentHashMap(),
    )

    private val lock = Any()
    private val activeClients = CopyOnWriteArraySet<ClientConnection>()
    private var serverSocket: ServerSocket? = null
    private var cameraServerSocket: ServerSocket? = null
    private var acceptJob: Job? = null
    private var cameraAcceptJob: Job? = null
    private var descriptorFile: File? = null
    private var activeInstanceId: String? = null
    private var activeRunId: String? = null

    private val revocationListener = CompositeHardwareBroker.RevocationListener { runId, channel, _ ->
        closeRevokedClients(runId, channel)
    }

    fun startForRun(instanceId: String, runId: String) {
        synchronized(lock) {
            if (activeInstanceId == instanceId && activeRunId == runId && serverSocket != null) return
            // Guard against creating rootless/data before Wayondroid provisioning has created rootfs.stamp.
            val guestDataDir = File(instancesDir, "$instanceId/rootless/data")
            if (!guestDataDir.isDirectory) return
            stopLocked()

            val ipv4Loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
            val socket = runCatching { ServerSocket(0, 16, ipv4Loopback) }.getOrNull() ?: return
            val camSocket = runCatching { ServerSocket(0, 8, ipv4Loopback) }.getOrNull()
            if (camSocket == null) {
                runCatching { socket.close() }
                return
            }
            val port = socket.localPort
            val camPort = camSocket.localPort

            // Clean up any legacy descriptor name in /data/local/tmp so zero container fingerprints leak.
            runCatching { File(guestDataDir, "local/tmp/opendroid-hw-bridge.json").delete() }

            val vendorDataDir = File(guestDataDir, "vendor").apply { mkdirs() }
            runCatching { vendorDataDir.setReadable(true, false); vendorDataDir.setExecutable(true, false) }
            val desc = File(vendorDataDir, DESCRIPTOR_FILENAME)
            val payload =
                """{"version":${BridgeWireProtocol.PROTOCOL_VERSION},"host":"127.0.0.1","port":$port,"cameraPort":$camPort,"instanceId":"$instanceId","runId":"$runId"}"""
            val published = writeDescriptorAtomically(desc, payload)
            if (!published) {
                runCatching { socket.close() }
                runCatching { camSocket.close() }
                return
            }

            serverSocket = socket
            cameraServerSocket = camSocket
            activeInstanceId = instanceId
            activeRunId = runId
            descriptorFile = desc
            broker.addRevocationListener(revocationListener)

            acceptJob = scope.launch(Dispatchers.IO) {
                while (!socket.isClosed) {
                    val client = runCatching { socket.accept() }.getOrNull() ?: break
                    val conn = registerAcceptedClient(socket, client, runId, isCameraStream = false) ?: continue
                    val handlerJob = launch(Dispatchers.IO) { handleClient(conn, instanceId, runId) }
                    handlerJob.invokeOnCompletion {
                        activeClients.remove(conn)
                        runCatching { conn.socket.close() }
                    }
                }
            }
            cameraAcceptJob = scope.launch(Dispatchers.IO) {
                while (!camSocket.isClosed) {
                    val client = runCatching { camSocket.accept() }.getOrNull() ?: break
                    val conn = registerAcceptedClient(camSocket, client, runId, isCameraStream = true) ?: continue
                    val handlerJob = launch(Dispatchers.IO) { handleCameraStreamClient(conn, instanceId, runId) }
                    handlerJob.invokeOnCompletion {
                        activeClients.remove(conn)
                        runCatching { conn.socket.close() }
                    }
                }
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            stopLocked()
        }
    }

    private fun registerAcceptedClient(
        expectedServer: ServerSocket,
        client: Socket,
        runId: String,
        isCameraStream: Boolean,
    ): ClientConnection? = synchronized(lock) {
        val currentServer = if (isCameraStream) cameraServerSocket else serverSocket
        if (currentServer !== expectedServer || expectedServer.isClosed) {
            runCatching { client.close() }
            return null
        }
        runCatching { client.tcpNoDelay = true }
        val conn = ClientConnection(client, runId)
        activeClients.add(conn)
        conn
    }

    private fun closeRevokedClients(runId: String, channel: BridgeChannel?) {
        for (conn in activeClients) {
            if (conn.runId != runId) continue
            val affected = if (channel == null) {
                conn.ownedChannels.isNotEmpty()
            } else {
                conn.ownedChannels.values.any { it == channel }
            }
            if (affected) {
                runCatching { conn.socket.close() }
            }
        }
    }

    private fun writeDescriptorAtomically(dest: File, content: String): Boolean {
        val tmp = File(dest.parentFile, "${dest.name}.tmp.${System.nanoTime()}")
        return try {
            tmp.writeText(content, Charsets.UTF_8)
            tmp.setReadable(true, false)
            try {
                Files.move(
                    tmp.toPath(),
                    dest.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: Exception) {
                Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            dest.setReadable(true, false)
            true
        } catch (_: Exception) {
            runCatching { tmp.delete() }
            false
        }
    }

    private fun stopLocked() {
        broker.removeRevocationListener(revocationListener)
        activeInstanceId = null
        activeRunId = null
        acceptJob?.cancel()
        acceptJob = null
        cameraAcceptJob?.cancel()
        cameraAcceptJob = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { cameraServerSocket?.close() }
        cameraServerSocket = null
        for (conn in activeClients) {
            runCatching { conn.socket.close() }
        }
        activeClients.clear()
        descriptorFile?.let { runCatching { it.delete() } }
        descriptorFile = null
    }

    private suspend fun handleClient(conn: ClientConnection, instanceId: String, runId: String) {
        val socket = conn.socket
        val ownedSessions = conn.ownedChannels
        val outbox = Channel<BridgeWireMessage>(64)
        fun sendMessage(msg: BridgeWireMessage) {
            // Isolate a stalled peer. Never silently discard a control reply.
            if (outbox.trySend(msg).isFailure) runCatching { socket.close() }
        }

        try {
            coroutineScope {
                val input = BufferedInputStream(socket.getInputStream())
                val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
                launch(Dispatchers.IO) {
                    try {
                        for (first in outbox) {
                            var next: BridgeWireMessage? = first
                            var count = 0
                            while (next != null) {
                                val msg = next
                                val sample = when (msg.type) {
                                    BridgeWireProtocol.TYPE_LOCATION, BridgeWireProtocol.TYPE_MOTION,
                                    BridgeWireProtocol.TYPE_CAMERA_FRAME -> true
                                    else -> false
                                }
                                if (!sample || (ownedSessions.containsKey(msg.sessionId) && broker.isSessionActive(msg.sessionId))) {
                                    writer.write(BridgeWireProtocol.encode(msg))
                                    writer.newLine()
                                }
                                if (++count == 16) break
                                next = outbox.tryReceive().getOrNull()
                            }
                            writer.flush()
                        }
                    } finally {
                        runCatching { socket.close() }
                    }
                }

                // Child coroutines scoped strictly to this client handler lifecycle
                val locJob = launch(Dispatchers.IO) {
                    broker.location.routedSamples.collect { routed ->
                        if (routed.runId == runId && ownedSessions.containsKey(routed.sessionId) && broker.isSessionActive(routed.sessionId)) {
                            sendMessage(
                                BridgeWireMessage(
                                    version = BridgeWireProtocol.PROTOCOL_VERSION,
                                    type = BridgeWireProtocol.TYPE_LOCATION,
                                    runId = runId,
                                    sessionId = routed.sessionId,
                                    channel = BridgeChannel.LOCATION,
                                    sequence = routed.sequence,
                                    location = routed.sample,
                                ),
                            )
                        }
                    }
                }
                val motionJob = launch(Dispatchers.IO) {
                    broker.sensors.routedSamples.collect { routed ->
                        if (routed.runId == runId && ownedSessions.containsKey(routed.sessionId) && broker.isSessionActive(routed.sessionId)) {
                            sendMessage(
                                BridgeWireMessage(
                                    version = BridgeWireProtocol.PROTOCOL_VERSION,
                                    type = BridgeWireProtocol.TYPE_MOTION,
                                    runId = runId,
                                    sessionId = routed.sessionId,
                                    channel = BridgeChannel.MOTION_SENSORS,
                                    sequence = routed.sequence,
                                    motion = routed.sample,
                                ),
                            )
                        }
                    }
                }
                val camJob = launch(Dispatchers.IO) {
                    broker.camera.routedFrames.collect { routed ->
                        if (routed.runId == runId && ownedSessions.containsKey(routed.sessionId) && broker.isSessionActive(routed.sessionId)) {
                            sendMessage(
                                BridgeWireMessage(
                                    version = BridgeWireProtocol.PROTOCOL_VERSION,
                                    type = BridgeWireProtocol.TYPE_CAMERA_FRAME,
                                    runId = runId,
                                    sessionId = routed.sessionId,
                                    channel = BridgeChannel.CAMERA,
                                    sequence = routed.frame.sequence,
                                    cameraFrame = routed.frame,
                                ),
                            )
                        }
                    }
                }

                try {
                    while (!socket.isClosed) {
                        val lineResult = readBoundedLine(input, BridgeWireProtocol.MAX_LINE_BYTES) ?: break
                        if (lineResult.isFailure) {
                            sendMessage(
                                BridgeWireMessage(
                                    version = BridgeWireProtocol.PROTOCOL_VERSION,
                                    type = BridgeWireProtocol.TYPE_ACK,
                                    runId = runId,
                                    ok = false,
                                    errorCode = EngineErrorCode.UNSUPPORTED,
                                    message = lineResult.exceptionOrNull()?.message ?: "控制消息超长",
                                ),
                            )
                            break
                        }
                        val line = lineResult.getOrThrow()
                        when (val decoded = BridgeWireProtocol.decode(line, expectedRunId = runId)) {
                            is BridgeDecodeResult.Rejected -> {
                                sendMessage(
                                    BridgeWireMessage(
                                        version = BridgeWireProtocol.PROTOCOL_VERSION,
                                        type = BridgeWireProtocol.TYPE_ACK,
                                        runId = runId,
                                        ok = false,
                                        errorCode = decoded.errorCode,
                                        message = decoded.reason,
                                    ),
                                )
                            }

                            is BridgeDecodeResult.Valid -> {
                                val msg = decoded.message
                                when (msg.type) {
                                    BridgeWireProtocol.TYPE_ROOT_REQUEST -> {
                                        val callerUid = msg.params["callerUid"]?.toIntOrNull() ?: -1
                                        val cmdPreview = msg.params["cmd"].orEmpty()
                                        val decision = if (rootAuthorizer != null && callerUid > 0) {
                                            rootAuthorizer.invoke(instanceId, runId, callerUid, cmdPreview)
                                        } else {
                                            BridgeRootDecision(false, "容器内 Root 授权服务未就绪")
                                        }
                                        sendMessage(
                                            BridgeWireMessage(
                                                version = BridgeWireProtocol.PROTOCOL_VERSION,
                                                type = BridgeWireProtocol.TYPE_ROOT_DECISION,
                                                runId = runId,
                                                ok = decision.allowed,
                                                errorCode = if (decision.allowed) null else EngineErrorCode.DENIED,
                                                message = decision.reason,
                                            ),
                                        )
                                    }

                                    BridgeWireProtocol.TYPE_OPEN -> {
                                        val ch = msg.channel
                                        if (ch == null) {
                                            sendMessage(
                                                BridgeWireMessage(
                                                    version = BridgeWireProtocol.PROTOCOL_VERSION,
                                                    type = BridgeWireProtocol.TYPE_ACK,
                                                    runId = runId,
                                                    ok = false,
                                                    errorCode = EngineErrorCode.UNSUPPORTED,
                                                    message = "缺少通道字段",
                                                ),
                                            )
                                        } else {
                                            val result = broker.open(
                                                OpenRequest(
                                                    instanceId = InstanceId(instanceId),
                                                    runId = RunId(runId),
                                                    channel = ch,
                                                    requestedRateHz = msg.requestedRateHz,
                                                    parameters = msg.params,
                                                ),
                                            )
                                            when (result) {
                                                is OpenResult.Granted -> {
                                                    ownedSessions[result.sessionId] = ch
                                                    if (!broker.isSessionActive(result.sessionId)) {
                                                        // Revoked concurrently before ownership was registered.
                                                        ownedSessions.remove(result.sessionId)
                                                        runCatching { socket.close() }
                                                        break
                                                    }
                                                    sendMessage(
                                                        BridgeWireMessage(
                                                            version = BridgeWireProtocol.PROTOCOL_VERSION,
                                                            type = BridgeWireProtocol.TYPE_ACK,
                                                            runId = runId,
                                                            sessionId = result.sessionId,
                                                            channel = ch,
                                                            ok = true,
                                                            params = result.negotiatedParams,
                                                            cameraCaps = if (ch == BridgeChannel.CAMERA) broker.camera.availableLenses() else emptyList(),
                                                            audioStatus = if (ch == BridgeChannel.AUDIO_INPUT) broker.audio.currentAudioInputSnapshot() else null,
                                                        ),
                                                    )
                                                }

                                                is OpenResult.Rejected -> {
                                                    sendMessage(
                                                        BridgeWireMessage(
                                                            version = BridgeWireProtocol.PROTOCOL_VERSION,
                                                            type = BridgeWireProtocol.TYPE_ACK,
                                                            runId = runId,
                                                            channel = ch,
                                                            ok = false,
                                                            errorCode = result.errorCode,
                                                            retryable = result.retryable,
                                                            message = result.message,
                                                        ),
                                                    )
                                                }
                                            }
                                        }
                                    }

                                    BridgeWireProtocol.TYPE_CAMERA_CAPS -> {
                                        sendMessage(
                                            BridgeWireMessage(
                                                version = BridgeWireProtocol.PROTOCOL_VERSION,
                                                type = BridgeWireProtocol.TYPE_CAMERA_CAPS,
                                                runId = runId,
                                                channel = BridgeChannel.CAMERA,
                                                ok = true,
                                                cameraCaps = broker.camera.availableLenses(),
                                            ),
                                        )
                                    }

                                    BridgeWireProtocol.TYPE_CAMERA_SWITCH -> {
                                        if (!ownedSessions.containsKey(msg.sessionId)) {
                                            sendMessage(
                                                BridgeWireMessage(
                                                    version = BridgeWireProtocol.PROTOCOL_VERSION,
                                                    type = BridgeWireProtocol.TYPE_ACK,
                                                    runId = runId,
                                                    sessionId = msg.sessionId,
                                                    channel = BridgeChannel.CAMERA,
                                                    ok = false,
                                                    errorCode = EngineErrorCode.STALE_SESSION,
                                                    message = "无效或非本连接持有的相机会话",
                                                ),
                                            )
                                        } else {
                                            val target = msg.params["facing"]
                                                ?.let { runCatching { CameraLensFacing.valueOf(it.uppercase()) }.getOrNull() }
                                                ?: CameraLensFacing.FRONT
                                            val switched = broker.camera.switchLens(msg.sessionId, target)
                                            sendMessage(
                                                BridgeWireMessage(
                                                    version = BridgeWireProtocol.PROTOCOL_VERSION,
                                                    type = BridgeWireProtocol.TYPE_ACK,
                                                    runId = runId,
                                                    sessionId = msg.sessionId,
                                                    channel = BridgeChannel.CAMERA,
                                                    ok = switched.isSuccess,
                                                    errorCode = if (switched.isSuccess) null else EngineErrorCode.BUSY,
                                                    message = switched.exceptionOrNull()?.message.orEmpty(),
                                                    params = switched.getOrNull()?.let {
                                                        mapOf(
                                                            "cameraId" to it.cameraId,
                                                            "facing" to it.facing.name,
                                                            "width" to it.previewWidth.toString(),
                                                            "height" to it.previewHeight.toString(),
                                                        )
                                                    }.orEmpty(),
                                                ),
                                            )
                                        }
                                    }

                                    BridgeWireProtocol.TYPE_CAMERA_CAPTURE -> {
                                        if (!ownedSessions.containsKey(msg.sessionId)) {
                                            sendMessage(
                                                BridgeWireMessage(
                                                    version = BridgeWireProtocol.PROTOCOL_VERSION,
                                                    type = BridgeWireProtocol.TYPE_ACK,
                                                    runId = runId,
                                                    sessionId = msg.sessionId,
                                                    channel = BridgeChannel.CAMERA,
                                                    ok = false,
                                                    errorCode = EngineErrorCode.STALE_SESSION,
                                                    message = "无效或非本连接持有的相机会话",
                                                ),
                                            )
                                        } else {
                                            val quality = msg.params["quality"]?.toIntOrNull() ?: 85
                                            val orientation = msg.params["orientation"]?.toIntOrNull() ?: 0
                                            val photo = broker.camera.capturePhoto(msg.sessionId, quality, orientation)
                                            sendMessage(
                                                BridgeWireMessage(
                                                    version = BridgeWireProtocol.PROTOCOL_VERSION,
                                                    type = BridgeWireProtocol.TYPE_ACK,
                                                    runId = runId,
                                                    sessionId = msg.sessionId,
                                                    channel = BridgeChannel.CAMERA,
                                                    ok = photo.isSuccess,
                                                    message = photo.fold(
                                                        onSuccess = { "captured_bytes=${it.size}" },
                                                        onFailure = { it.message ?: "拍照失败" },
                                                    ),
                                                    params = photo.getOrNull()?.let { mapOf("jpegBytes" to it.size.toString()) }.orEmpty(),
                                                ),
                                            )
                                        }
                                    }

                                    BridgeWireProtocol.TYPE_AUDIO_STATUS -> {
                                        sendMessage(
                                            BridgeWireMessage(
                                                version = BridgeWireProtocol.PROTOCOL_VERSION,
                                                type = BridgeWireProtocol.TYPE_AUDIO_STATUS,
                                                runId = runId,
                                                channel = BridgeChannel.AUDIO_INPUT,
                                                ok = true,
                                                audioStatus = broker.audio.currentAudioInputSnapshot(),
                                            ),
                                        )
                                    }

                                    BridgeWireProtocol.TYPE_BATTERY_GET -> {
                                        val snap = batteryProvider?.invoke(instanceId) ?: BatterySnapshot()
                                        sendMessage(
                                            BridgeWireMessage(
                                                version = BridgeWireProtocol.PROTOCOL_VERSION,
                                                type = BridgeWireProtocol.TYPE_BATTERY,
                                                runId = runId,
                                                ok = true,
                                                battery = snap,
                                            ),
                                        )
                                    }

                                    BridgeWireProtocol.TYPE_VIBRATOR -> {
                                        val action = msg.params["action"] ?: "on"
                                        val durationMs = msg.params["durationMs"]?.toIntOrNull() ?: 30
                                        val amplitude = msg.params["amplitude"]?.toIntOrNull() ?: 180
                                        val effectId = msg.params["effect"]?.toIntOrNull() ?: -1
                                        vibratorHandler?.invoke(instanceId, action, durationMs, amplitude, effectId)
                                        sendMessage(
                                            BridgeWireMessage(
                                                version = BridgeWireProtocol.PROTOCOL_VERSION,
                                                type = BridgeWireProtocol.TYPE_ACK,
                                                runId = runId,
                                                ok = true,
                                            ),
                                        )
                                    }

                                    BridgeWireProtocol.TYPE_CLOSE -> {
                                        ownedSessions.remove(msg.sessionId)
                                        val res = broker.close(msg.sessionId, msg.stopReason ?: StopReason.USER_DISABLED)
                                        sendMessage(
                                            BridgeWireMessage(
                                                version = BridgeWireProtocol.PROTOCOL_VERSION,
                                                type = BridgeWireProtocol.TYPE_CLOSE_ACK,
                                                runId = runId,
                                                sessionId = msg.sessionId,
                                                ok = res.released,
                                                errorCode = res.errorCode,
                                                releaseDurationMs = res.releaseDurationMs,
                                            ),
                                        )
                                    }
                                }
                            }
                        }
                    }
                } finally {
                    locJob.cancel()
                    motionJob.cancel()
                    camJob.cancel()
                    outbox.close()
                }
            }
        } catch (_: Exception) {
            // Client disconnected or server closed
        } finally {
            activeClients.remove(conn)
            for (sid in ownedSessions.keys.toList()) {
                ownedSessions.remove(sid)
                runCatching { broker.close(sid, StopReason.DISCONNECTED) }
            }
            runCatching { socket.close() }
        }
    }

    /**
     * Binary frame stream handler for guest AIDL `opendroid-camera` (R07).
     * Every open/frame/still strictly passes through [CameraHardwareBroker] so host toggle,
     * runtime permission, and background revocation are enforced uniformly.
     */
    private suspend fun handleCameraStreamClient(conn: ClientConnection, instanceId: String, runId: String) {
        val socket = conn.socket
        var sessionId: String? = null
        try {
            val input = BufferedInputStream(socket.getInputStream())
            val output = BufferedOutputStream(socket.getOutputStream())
            val openLine = readBoundedLine(input, 1024)?.getOrNull()?.trim() ?: return
            val parts = openLine.split(' ')
            if (parts.size < 3 || parts[0] != "OPEN" || parts[1] != runId) {
                writeAsciiLine(output, "ERR STALE_SESSION invalid_open")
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
                    writeAsciiLine(output, "ERR ${result.errorCode.name} ${result.message.replace('\n', ' ')}")
                    return
                }
                is OpenResult.Granted -> {
                    sessionId = result.sessionId
                    conn.ownedChannels[result.sessionId] = BridgeChannel.CAMERA
                    if (!broker.camera.hasActiveSession(result.sessionId)) {
                        writeAsciiLine(output, "ERR REVOKED revoked_during_open")
                        return
                    }
                    writeAsciiLine(output, "OK ${result.sessionId}")
                }
            }

            val sid = sessionId
            coroutineScope {
                val writes = Mutex()
                var stream: Job? = null
                suspend fun writeFrame(kind: Int, bytes: ByteArray?, w: Int = 0, h: Int = 0, cr: Int = 0) {
                    writes.withLock {
                        if (!broker.camera.hasActiveSession(sid)) {
                            socket.close()
                            return
                        }
                        val length = bytes?.size ?: 0
                        writeCameraFrameHeader(output, if (length > 0) kind else 0, w, h, cr, length)
                        if (bytes != null) output.write(bytes)
                        output.flush()
                    }
                }
                try {
                    while (!socket.isClosed) {
                        val line = readBoundedLine(input, 512)?.getOrNull()?.trim() ?: break
                        if (line == "CLOSE" || !broker.camera.hasActiveSession(sid)) break
                        when {
                            line == "STREAM" && stream == null -> {
                                stream = launch(Dispatchers.IO) {
                                    try {
                                        broker.camera.previewFrames(sid).collect { frame ->
                                            writeFrame(1, frame.nv21Bytes, frame.width, frame.height, if (frame.crFirst) 1 else 0)
                                        }
                                    } finally {
                                        runCatching { socket.close() }
                                    }
                                }
                            }
                            line == "FRAME" && stream == null -> {
                                // Older clients may still ask for a single image.
                                val frame = withTimeoutOrNull(225L) { broker.camera.previewFrames(sid).first() }
                                if (frame == null) writeFrame(0, null)
                                else writeFrame(1, frame.nv21Bytes, frame.width, frame.height, if (frame.crFirst) 1 else 0)
                            }
                            line.startsWith("STILL") -> {
                                val parts = line.split(' ')
                                val quality = parts.getOrNull(1)?.toIntOrNull() ?: 85
                                val orientation = parts.getOrNull(2)?.toIntOrNull() ?: 0
                                writeFrame(2, broker.camera.capturePhoto(sid, quality, orientation).getOrNull())
                            }
                            else -> writeFrame(0, null)
                        }
                    }
                } finally {
                    stream?.cancel()
                    runCatching { socket.close() }
                }
            }
        } catch (_: Exception) {
            // Client closed or server stopped
        } finally {
            activeClients.remove(conn)
            sessionId?.let { sid ->
                conn.ownedChannels.remove(sid)
                runCatching { broker.close(sid, StopReason.DISCONNECTED) }
            }
            runCatching { socket.close() }
        }
    }

    private fun writeAsciiLine(output: OutputStream, line: String) {
        output.write((line + "\n").toByteArray(Charsets.UTF_8))
        output.flush()
    }

    private fun writeCameraFrameHeader(
        output: OutputStream,
        kind: Int,
        w: Int,
        h: Int,
        crFirst: Int,
        bytes: Int,
    ) {
        val hdr = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(kind)
            .putInt(w)
            .putInt(h)
            .putInt(crFirst)
            .putInt(bytes)
            .array()
        output.write(hdr)
    }

    private fun readBoundedLine(input: InputStream, maxBytes: Int): Result<String>? {
        val out = ByteArrayOutputStream(256)
        while (true) {
            val b = input.read()
            if (b < 0) {
                return if (out.size() == 0) null else Result.success(out.toString(Charsets.UTF_8.name()))
            }
            if (b == '\n'.code) {
                return Result.success(out.toString(Charsets.UTF_8.name()).trimEnd('\r'))
            }
            if (out.size() >= maxBytes) {
                return Result.failure(IllegalStateException("控制消息超过 ${maxBytes} B 上限"))
            }
            out.write(b)
        }
    }

    companion object {
        const val DESCRIPTOR_RELATIVE_PATH = BridgeWireProtocol.DESCRIPTOR_RELATIVE_PATH
        const val DESCRIPTOR_FILENAME = BridgeWireProtocol.DESCRIPTOR_FILENAME
    }
}
