package io.opendroid.bridge.android

import io.opendroid.bridge.audio.AudioHardwareBroker
import io.opendroid.bridge.audio.HostMicrophoneSource
import io.opendroid.bridge.audio.NoOpHostMicrophoneSource
import io.opendroid.bridge.camera.CameraHardwareBroker
import io.opendroid.bridge.camera.HostCameraSource
import io.opendroid.bridge.camera.NoOpHostCameraSource
import io.opendroid.bridge.location.HostLocationSource
import io.opendroid.bridge.location.LocationGuestSink
import io.opendroid.bridge.location.LocationHardwareBroker
import io.opendroid.bridge.location.NoOpHostLocationSource
import io.opendroid.bridge.location.NoOpLocationGuestSink
import io.opendroid.bridge.sensors.HostMotionSensorSource
import io.opendroid.bridge.sensors.NoOpHostMotionSensorSource
import io.opendroid.bridge.sensors.SensorsHardwareBroker
import io.opendroid.engine.api.BridgeChannel
import io.opendroid.engine.api.CloseResult
import io.opendroid.engine.api.HardwareBroker
import io.opendroid.engine.api.HardwareChannelMetrics
import io.opendroid.engine.api.OpenRequest
import io.opendroid.engine.api.OpenResult
import io.opendroid.engine.api.StopReason
import io.opendroid.permission.PermissionPolicyManager
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch

class CompositeHardwareBroker(
    permissions: PermissionPolicyManager,
    locationSource: HostLocationSource = NoOpHostLocationSource,
    locationGuestSink: LocationGuestSink = NoOpLocationGuestSink,
    sensorSource: HostMotionSensorSource = NoOpHostMotionSensorSource,
    cameraSource: HostCameraSource = NoOpHostCameraSource,
    micSource: HostMicrophoneSource = NoOpHostMicrophoneSource,
    scope: CoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
) : HardwareBroker {

    fun interface RevocationListener {
        /** Called whenever [channel] (or all channels when null) is revoked or fatally terminated for [runId]. */
        fun onRevoked(runId: String, channel: BridgeChannel?, reason: StopReason)
    }

    val location = LocationHardwareBroker(permissions, locationSource, locationGuestSink, scope)
    val sensors = SensorsHardwareBroker(permissions, sensorSource, scope)
    val camera = CameraHardwareBroker(permissions, cameraSource, scope)
    val audio = AudioHardwareBroker(permissions, micSource)

    private val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val metricEvents = changes.asSharedFlow()

    private fun metricsChanged() {
        changes.tryEmit(Unit)
    }

    private val revocationListeners = CopyOnWriteArrayList<RevocationListener>()

    init {
        location.onMetricsChanged = ::metricsChanged
        sensors.onMetricsChanged = ::metricsChanged
        camera.onMetricsChanged = ::metricsChanged
        audio.onMetricsChanged = ::metricsChanged
        camera.onSessionTerminated = { runId, _, reason ->
            notifyRevoked(runId, BridgeChannel.CAMERA, reason)
        }
        audio.onSessionsRevoked = { runId, _, reason ->
            notifyRevoked(runId, BridgeChannel.AUDIO_INPUT, reason)
        }
    }

    fun addRevocationListener(listener: RevocationListener) {
        revocationListeners.addIfAbsent(listener)
    }

    fun removeRevocationListener(listener: RevocationListener) {
        revocationListeners.remove(listener)
    }

    fun isSessionActive(sessionId: String): Boolean = when {
        sessionId.startsWith("loc-") -> location.hasActiveSession(sessionId)
        sessionId.startsWith("motion-") -> sensors.hasActiveSession(sessionId)
        sessionId.startsWith("cam-") -> camera.hasActiveSession(sessionId)
        sessionId.startsWith("mic-") -> audio.hasActiveSession(sessionId)
        else -> true
    }

    override suspend fun open(request: OpenRequest): OpenResult = when (request.channel) {
        BridgeChannel.LOCATION -> location.open(request)
        BridgeChannel.MOTION_SENSORS -> sensors.open(request)
        BridgeChannel.CAMERA -> camera.open(request)
        BridgeChannel.AUDIO_INPUT, BridgeChannel.AUDIO_OUTPUT -> audio.open(request)
    }.also { metricsChanged() }

    override suspend fun close(sessionId: String, reason: StopReason): CloseResult = when {
        sessionId.startsWith("loc-") -> location.close(sessionId, reason)
        sessionId.startsWith("motion-") -> sensors.close(sessionId, reason)
        sessionId.startsWith("cam-") -> camera.close(sessionId, reason)
        else -> audio.close(sessionId, reason)
    }.also { metricsChanged() }

    override suspend fun revokeChannel(runId: String, channel: BridgeChannel, reason: StopReason) {
        when (channel) {
            BridgeChannel.LOCATION -> location.revokeAll(runId, reason)
            BridgeChannel.MOTION_SENSORS -> sensors.revokeAll(runId, reason)
            BridgeChannel.CAMERA -> camera.revokeAll(runId, reason)
            BridgeChannel.AUDIO_INPUT, BridgeChannel.AUDIO_OUTPUT -> audio.revokeAll(runId, reason)
        }
        notifyRevoked(runId, channel, reason)
    }

    /**
     * Releases all hardware channels concurrently so slow teardown on one channel
     * (e.g. guest GPS cleanup) never delays camera or microphone release.
     */
    override suspend fun revokeAll(runId: String, reason: StopReason) {
        coroutineScope {
            launch { location.revokeAll(runId, reason) }
            launch { sensors.revokeAll(runId, reason) }
            launch { camera.revokeAll(runId, reason) }
            launch { audio.revokeAll(runId, reason) }
        }
        notifyRevoked(runId, null, reason)
    }

    override fun metricsSnapshot(): Map<BridgeChannel, HardwareChannelMetrics> = buildMap {
        putAll(location.metricsSnapshot())
        putAll(sensors.metricsSnapshot())
        putAll(camera.metricsSnapshot())
        putAll(audio.metricsSnapshot())
    }

    private fun notifyRevoked(runId: String, channel: BridgeChannel?, reason: StopReason) {
        metricsChanged()
        for (listener in revocationListeners) {
            runCatching { listener.onRevoked(runId, channel, reason) }
        }
    }
}
