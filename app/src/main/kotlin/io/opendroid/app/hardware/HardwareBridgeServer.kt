package io.opendroid.app.hardware

import io.opendroid.app.CompositeHardwareBroker
import io.opendroid.engine.api.BridgeChannel
import io.opendroid.engine.api.BridgeDecodeResult
import io.opendroid.engine.api.BridgeWireMessage
import io.opendroid.engine.api.BridgeWireProtocol
import io.opendroid.engine.api.CameraLensFacing
import io.opendroid.engine.api.EngineErrorCode
import io.opendroid.engine.api.InstanceId
import io.opendroid.engine.api.OpenRequest
import io.opendroid.engine.api.OpenResult
import io.opendroid.engine.api.RunId
import io.opendroid.engine.api.StopReason
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArraySet
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Per-run loopback hardware bridge server implementing BridgeWireProtocol v1 (docs/OpenDroid-DEV.md §5–§6).
 *
 * Publishes an ephemeral loopback port + runId descriptor inside the guest's /data/local/tmp
 * (no PII/coordinates) so guest HAL services and Probe can open verified, run-scoped hardware sessions.
 */
class HardwareBridgeServer(
    private val broker: CompositeHardwareBroker,
    private val instancesDir: File,
    private val scope: CoroutineScope,
) {
    private val lock = Any()
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null
    private var descriptorFile: File? = null
    private var activeInstanceId: String? = null
    private var activeRunId: String? = null

    fun startForRun(instanceId: String, runId: String) {
        synchronized(lock) {
            if (activeInstanceId == instanceId && activeRunId == runId && serverSocket != null) return
            stopLocked()

            val ipv4Loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
            val socket = runCatching { ServerSocket(0, 16, ipv4Loopback) }.getOrNull() ?: return
            val port = socket.localPort
            serverSocket = socket
            activeInstanceId = instanceId
            activeRunId = runId

            val tmpDir = File(instancesDir, "$instanceId/rootless/data/local/tmp").apply { mkdirs() }
            val desc = File(tmpDir, DESCRIPTOR_FILENAME)
            runCatching {
                desc.writeText(
                    """{"version":${BridgeWireProtocol.PROTOCOL_VERSION},"host":"127.0.0.1","port":$port,"instanceId":"$instanceId","runId":"$runId"}""",
                )
                desc.setReadable(true, false)
            }
            descriptorFile = desc

            acceptJob = scope.launch(Dispatchers.IO) {
                while (!socket.isClosed) {
                    val client = runCatching { socket.accept() }.getOrNull() ?: break
                    launch(Dispatchers.IO) { handleClient(client, instanceId, runId) }
                }
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            stopLocked()
        }
    }

    private fun stopLocked() {
        activeInstanceId = null
        activeRunId = null
        acceptJob?.cancel()
        acceptJob = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        descriptorFile?.let { runCatching { it.delete() } }
        descriptorFile = null
    }

    private suspend fun handleClient(socket: Socket, instanceId: String, runId: String) {
        val ownedSessions = CopyOnWriteArraySet<String>()
        val writeLock = Any()
        var writer: BufferedWriter? = null
        val streamJobs = mutableListOf<Job>()

        fun sendMessage(msg: BridgeWireMessage) {
            synchronized(writeLock) {
                runCatching {
                    writer?.write(BridgeWireProtocol.encode(msg))
                    writer?.newLine()
                    writer?.flush()
                }
            }
        }

        try {
            socket.soTimeout = 0
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))

            // Forward real-time samples belonging to sessions opened by this client
            streamJobs += scope.launch(Dispatchers.IO) {
                broker.location.routedSamples.collect { routed ->
                    if (routed.runId == runId && routed.sessionId in ownedSessions) {
                        sendMessage(
                            BridgeWireMessage(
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
            streamJobs += scope.launch(Dispatchers.IO) {
                broker.sensors.routedSamples.collect { routed ->
                    if (routed.runId == runId && routed.sessionId in ownedSessions) {
                        sendMessage(
                            BridgeWireMessage(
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
            streamJobs += scope.launch(Dispatchers.IO) {
                broker.camera.routedFrames.collect { routed ->
                    if (routed.runId == runId && routed.sessionId in ownedSessions) {
                        sendMessage(
                            BridgeWireMessage(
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

            while (!socket.isClosed) {
                val line = reader.readLine() ?: break
                when (val decoded = BridgeWireProtocol.decode(line, expectedRunId = runId)) {
                    is BridgeDecodeResult.Rejected -> {
                        sendMessage(
                            BridgeWireMessage(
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
                            BridgeWireProtocol.TYPE_OPEN -> {
                                val ch = msg.channel
                                if (ch == null) {
                                    sendMessage(
                                        BridgeWireMessage(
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
                                            ownedSessions.add(result.sessionId)
                                            sendMessage(
                                                BridgeWireMessage(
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
                                        type = BridgeWireProtocol.TYPE_CAMERA_CAPS,
                                        runId = runId,
                                        channel = BridgeChannel.CAMERA,
                                        ok = true,
                                        cameraCaps = broker.camera.availableLenses(),
                                    ),
                                )
                            }

                            BridgeWireProtocol.TYPE_CAMERA_SWITCH -> {
                                val target = msg.params["facing"]
                                    ?.let { runCatching { CameraLensFacing.valueOf(it.uppercase()) }.getOrNull() }
                                    ?: CameraLensFacing.FRONT
                                val switched = broker.camera.switchLens(msg.sessionId, target)
                                sendMessage(
                                    BridgeWireMessage(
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

                            BridgeWireProtocol.TYPE_CAMERA_CAPTURE -> {
                                val photo = broker.camera.capturePhoto(msg.sessionId)
                                sendMessage(
                                    BridgeWireMessage(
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

                            BridgeWireProtocol.TYPE_AUDIO_STATUS -> {
                                sendMessage(
                                    BridgeWireMessage(
                                        type = BridgeWireProtocol.TYPE_AUDIO_STATUS,
                                        runId = runId,
                                        channel = BridgeChannel.AUDIO_INPUT,
                                        ok = true,
                                        audioStatus = broker.audio.currentAudioInputSnapshot(),
                                    ),
                                )
                            }

                            BridgeWireProtocol.TYPE_CLOSE -> {
                                ownedSessions.remove(msg.sessionId)
                                val res = broker.close(msg.sessionId, msg.stopReason ?: StopReason.USER_DISABLED)
                                sendMessage(
                                    BridgeWireMessage(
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
        } catch (_: Exception) {
            // Client disconnected; clean up owned sessions below
        } finally {
            streamJobs.forEach { it.cancel() }
            for (sid in ownedSessions) {
                runCatching { broker.close(sid, StopReason.DISCONNECTED) }
            }
            runCatching { socket.close() }
        }
    }

    companion object {
        const val DESCRIPTOR_FILENAME = "opendroid-hw-bridge.json"
    }
}
