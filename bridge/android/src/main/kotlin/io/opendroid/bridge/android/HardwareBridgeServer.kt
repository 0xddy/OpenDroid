package io.opendroid.bridge.android

import io.opendroid.engine.api.CompletionRuntime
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
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.StandardSocketOptions
import java.nio.channels.AsynchronousServerSocketChannel
import java.nio.channels.AsynchronousSocketChannel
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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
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
    private val completions: CompletionRuntime = CompletionRuntime(scope),
    private val rootAuthorizer: (suspend (instanceId: String, runId: String, callerUid: Int, commandPreview: String) -> BridgeRootDecision)? = null,
    private val batteryProvider: ((instanceId: String) -> Flow<BatterySnapshot>)? = null,
    private val vibratorHandler: ((instanceId: String, action: String, durationMs: Int, amplitude: Int, effectId: Int) -> Unit)? = null,
) {
    private val transport = BridgeTransport(completions)
    private data class Frame(val kind: Int, val bytes: ByteArray?, val w: Int = 0, val h: Int = 0, val cr: Int = 0)

    private class ClientConnection(
        val socket: AsynchronousSocketChannel,
        val runId: String,
        val ownedChannels: ConcurrentHashMap<String, BridgeChannel> = ConcurrentHashMap(),
    )

    private val lock = Any()
    private val activeClients = CopyOnWriteArraySet<ClientConnection>()
    private var serverSocket: AsynchronousServerSocketChannel? = null
    private var cameraServerSocket: AsynchronousServerSocketChannel? = null
    private var acceptJob: Job? = null
    private var cameraAcceptJob: Job? = null
    private var descriptorFile: File? = null
    private var publishedPolicy: Access? = null

    // Hints inhibit denied OPEN loops. The broker still authorizes every request.
    private data class Access(val motion: Boolean, val location: Boolean) {
        fun descriptor(instanceId: String, runId: String, port: Int, camPort: Int) =
            """{"version":${BridgeWireProtocol.PROTOCOL_VERSION},"host":"127.0.0.1","port":$port,"cameraPort":$camPort,"instanceId":"$instanceId","runId":"$runId","motionEnabled":$motion,"locationEnabled":$location}"""
    }
    private var activeInstanceId: String? = null
    private var activeRunId: String? = null

    private val revocationListener = CompositeHardwareBroker.RevocationListener { runId, channel, _ ->
        closeRevokedClients(runId, channel)
    }

    fun startForRun(
        instanceId: String,
        runId: String,
        motionEnabled: Boolean = false,
        locationEnabled: Boolean = false,
    ) {
        val access = Access(motionEnabled, locationEnabled)
        synchronized(lock) {
            val current = serverSocket
            if (activeInstanceId == instanceId && activeRunId == runId && current != null) {
                if (publishedPolicy == access) return
                val desc = descriptorFile ?: return
                val port = (current.localAddress as InetSocketAddress).port
                val camPort = (cameraServerSocket?.localAddress as? InetSocketAddress)?.port ?: return
                if (writeDescriptorAtomically(desc, access.descriptor(instanceId, runId, port, camPort))) {
                    publishedPolicy = access
                }
                return
            }
            // Guard against creating rootless/data before Wayondroid provisioning has created rootfs.stamp.
            val guestDataDir = File(instancesDir, "$instanceId/rootless/data")
            if (!guestDataDir.isDirectory) return
            stopLocked()

            val ipv4Loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
            val socket = runCatching { transport.listen(ipv4Loopback, 16) }.getOrNull() ?: return
            val camSocket = runCatching { transport.listen(ipv4Loopback, 8) }.getOrNull()
            if (camSocket == null) {
                runCatching { socket.close() }
                return
            }
            val port = (socket.localAddress as InetSocketAddress).port
            val camPort = (camSocket.localAddress as InetSocketAddress).port

            // Clean up any legacy descriptor name in /data/local/tmp so zero container fingerprints leak.
            runCatching { File(guestDataDir, "local/tmp/opendroid-hw-bridge.json").delete() }

            val vendorDataDir = File(guestDataDir, "vendor").apply { mkdirs() }
            runCatching { vendorDataDir.setReadable(true, false); vendorDataDir.setExecutable(true, false) }
            val desc = File(vendorDataDir, DESCRIPTOR_FILENAME)
            val payload = access.descriptor(instanceId, runId, port, camPort)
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
            publishedPolicy = access
            broker.addRevocationListener(revocationListener)

            acceptJob = scope.launch(Dispatchers.Default) {
                while (socket.isOpen) {
                    val client = runCatching { transport.accept(socket) }.getOrNull() ?: break
                    val conn = registerAcceptedClient(socket, client, runId, isCameraStream = false) ?: continue
                    val handlerJob = launch { handleClient(conn, instanceId, runId) }
                    handlerJob.invokeOnCompletion {
                        activeClients.remove(conn)
                        runCatching { conn.socket.close() }
                    }
                }
            }
            cameraAcceptJob = scope.launch(Dispatchers.Default) {
                while (camSocket.isOpen) {
                    val client = runCatching { transport.accept(camSocket) }.getOrNull() ?: break
                    val conn = registerAcceptedClient(camSocket, client, runId, isCameraStream = true) ?: continue
                    val handlerJob = launch { handleCameraStreamClient(conn, instanceId, runId) }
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
        expectedServer: AsynchronousServerSocketChannel,
        client: AsynchronousSocketChannel,
        runId: String,
        isCameraStream: Boolean,
    ): ClientConnection? = synchronized(lock) {
        val currentServer = if (isCameraStream) cameraServerSocket else serverSocket
        if (currentServer !== expectedServer || !expectedServer.isOpen || activeClients.size >= 48) {
            runCatching { client.close() }
            return null
        }
        runCatching { client.setOption(StandardSocketOptions.TCP_NODELAY, true) }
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
        publishedPolicy = null
    }

    private suspend fun handleClient(conn: ClientConnection, instanceId: String, runId: String) {
        val socket = conn.socket
        val ownedSessions = conn.ownedChannels
        try {
            coroutineScope {
                val peer = transport.Peer(socket)
                val outbox = BridgeOutbox<BridgeWireMessage>(this) { messages ->
                    val batch = StringBuilder()
                    for (msg in messages) {
                        val sample = when (msg.type) {
                            BridgeWireProtocol.TYPE_LOCATION, BridgeWireProtocol.TYPE_MOTION,
                            BridgeWireProtocol.TYPE_CAMERA_FRAME -> true
                            else -> false
                        }
                        if (!sample || (ownedSessions.containsKey(msg.sessionId) && broker.isSessionActive(msg.sessionId))) {
                            batch.appendLine(BridgeWireProtocol.encode(msg))
                        }
                    }
                    if (batch.isNotEmpty()) {
                        try {
                            peer.write(batch.toString().toByteArray())
                        } catch (error: Exception) {
                            // A write timeout cancels the child, not its parent.
                            // Terminate the pending read on this connection too.
                            runCatching { socket.close() }
                            throw error
                        }
                    }
                }
                fun sendMessage(msg: BridgeWireMessage) {
                    // Isolate a stalled peer. Never silently discard a control reply.
                    if (!outbox.offer(msg)) runCatching { socket.close() }
                }

                // Child coroutines scoped strictly to this client handler lifecycle
                val locJob = launch {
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
                val motionJob = launch {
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
                val camJob = launch {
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

                var batteryJob: Job? = null
                try {
                    while (socket.isOpen) {
                        val lineResult = peer.readLine(BridgeWireProtocol.MAX_LINE_BYTES) ?: break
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
                                        val snapshots = batteryProvider?.invoke(instanceId) ?: flowOf(BatterySnapshot())
                                        fun publish(snap: BatterySnapshot) {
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
                                        if (msg.params["subscribe"] == "1") {
                                            if (batteryJob == null) batteryJob = launch { snapshots.collect(::publish) }
                                        } else {
                                            publish(snapshots.first())
                                        }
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
                    batteryJob?.cancel()
                    locJob.cancel()
                    motionJob.cancel()
                    camJob.cancel()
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
                // Only this coroutine writes to the camera channel. Still
                // replies have priority at the next complete frame boundary.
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
                                // Older clients may still ask for a single image.
                                val frame = withTimeoutOrNull(225L) { broker.camera.previewFrames(sid).first() }
                                if (frame == null) replies.send(Frame(0, null))
                                else replies.send(Frame(1, frame.nv21Bytes, frame.width, frame.height, if (frame.crFirst) 1 else 0))
                            }
                            line.startsWith("STILL") -> {
                                val parts = line.split(' ')
                                val quality = parts.getOrNull(1)?.toIntOrNull() ?: 85
                                val orientation = parts.getOrNull(2)?.toIntOrNull() ?: 0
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
            activeClients.remove(conn)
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

    companion object {
        const val DESCRIPTOR_RELATIVE_PATH = BridgeWireProtocol.DESCRIPTOR_RELATIVE_PATH
        const val DESCRIPTOR_FILENAME = BridgeWireProtocol.DESCRIPTOR_FILENAME
    }
}
