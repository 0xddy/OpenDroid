package io.opendroid.instance

import io.opendroid.engine.api.BridgeChannel
import io.opendroid.engine.api.EngineCapabilities
import io.opendroid.engine.api.EngineExecResult
import io.opendroid.engine.api.HardwareChannelMetrics
import io.opendroid.engine.api.TouchAction
import io.opendroid.engine.api.TouchContact
import io.opendroid.image.ImageCheckResult
import java.io.File
import kotlinx.coroutines.flow.StateFlow

/**
 * Instance lifecycle controller contract (docs/OpenDroid-DEV.md §3 & §7).
 */
interface InstanceController {
    fun engineCapabilities(): EngineCapabilities

    fun observe(instanceId: String): StateFlow<InstanceState>

    fun observeAll(): StateFlow<List<InstanceState>>

    suspend fun loadExistingInstances()

    suspend fun inspectImage(vromFile: File): ImageCheckResult

    suspend fun submit(command: InstanceCommand): OperationReceipt

    fun sendTouch(
        instanceId: String,
        action: TouchAction,
        actionIndex: Int,
        contacts: List<TouchContact>,
    )

    suspend fun pressKey(instanceId: String, keyCode: Int)

    fun sendKey(instanceId: String, keyCode: Int, down: Boolean)

    fun sendText(instanceId: String, text: String)

    suspend fun execInGuest(
        instanceId: String,
        argv: List<String>,
        timeoutMs: Long = 10_000L,
    ): EngineExecResult

    suspend fun estimateInstanceSizeBytes(instanceId: String): Long

    fun buildSanitizedReport(
        hostInfo: SanitizedDiagnosticHostInfo,
        instanceId: String? = null,
    ): SanitizedDiagnosticReport

    suspend fun rawDebugDiagnostics(instanceId: String): String

    fun hardwareMetricsSnapshot(): Map<BridgeChannel, HardwareChannelMetrics>

    fun displayBufferPath(instanceId: String): String?

    /** Synchronously records whether the host UI is currently foregrounded. */
    fun setHostForeground(inForeground: Boolean) = Unit
}
