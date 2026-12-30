package io.opendroid.engine.api

enum class StopReason {
    USER_DISABLED,
    BACKGROUNDED,
    PERMISSION_REVOKED,
    INSTANCE_STOPPING,
    DISCONNECTED,
    ERROR,
}

data class OpenRequest(
    val instanceId: InstanceId,
    val runId: RunId,
    val channel: BridgeChannel,
    val requestedRateHz: Int? = null,
    val parameters: Map<String, String> = emptyMap(),
)

sealed interface OpenResult {
    data class Granted(
        val sessionId: String,
        val negotiatedParams: Map<String, String> = emptyMap(),
    ) : OpenResult

    data class Rejected(
        val errorCode: EngineErrorCode,
        val retryable: Boolean,
        val message: String,
    ) : OpenResult
}

data class CloseResult(
    val sessionId: String,
    val released: Boolean,
    val releaseDurationMs: Long,
    val errorCode: EngineErrorCode? = null,
)

/**
 * Host-side hardware sharing broker contract (docs/OpenDroid-DEV.md §4 & §7).
 */
interface HardwareBroker {
    suspend fun open(request: OpenRequest): OpenResult

    suspend fun close(sessionId: String, reason: StopReason): CloseResult

    suspend fun revokeAll(runId: String, reason: StopReason)
}
