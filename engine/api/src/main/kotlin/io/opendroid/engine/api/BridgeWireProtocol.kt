package io.opendroid.engine.api

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * First-version control & telemetry frame protocol between host HardwareBroker and guest adapters
 * (docs/OpenDroid-DEV.md §5 & §6).
 *
 * Enforces:
 * - Strict protocol version check (v1)
 * - Bounded message length (rejects oversized frames)
 * - Run ID & session ID scoping (stale messages are rejected with STALE_SESSION)
 */
@Serializable
data class BridgeWireMessage(
    val version: Int = -1,
    val type: String,
    val runId: String = "",
    val sessionId: String = "",
    val channel: BridgeChannel? = null,
    val sequence: Long = 0L,
    val ok: Boolean = true,
    val errorCode: EngineErrorCode? = null,
    val retryable: Boolean = false,
    val message: String = "",
    val requestedRateHz: Int? = null,
    val params: Map<String, String> = emptyMap(),
    val location: LocationSample? = null,
    val motion: MotionSample? = null,
    val cameraCaps: List<CameraLensInfo> = emptyList(),
    val cameraFrame: CameraFrameSummary? = null,
    val audioStatus: AudioInputSnapshot? = null,
    val battery: BatterySnapshot? = null,
    val stopReason: StopReason? = null,
    val releaseDurationMs: Long? = null,
)

sealed interface BridgeDecodeResult {
    data class Valid(val message: BridgeWireMessage) : BridgeDecodeResult

    data class Rejected(
        val errorCode: EngineErrorCode,
        val reason: String,
    ) : BridgeDecodeResult
}

data class BridgeRootDecision(
    val allowed: Boolean,
    val reason: String,
)

object BridgeWireProtocol {
    const val PROTOCOL_VERSION = 1
    const val MAX_LINE_BYTES = 64 * 1024
    const val DESCRIPTOR_RELATIVE_PATH = "rootless/data/vendor/.hw_bridge"
    const val DESCRIPTOR_FILENAME = ".hw_bridge"

    const val TYPE_OPEN = "OPEN"
    const val TYPE_ACK = "ACK"
    const val TYPE_LOCATION = "LOCATION"
    const val TYPE_MOTION = "MOTION"
    const val TYPE_CAMERA_CAPS = "CAMERA_CAPS"
    const val TYPE_CAMERA_FRAME = "CAMERA_FRAME"
    const val TYPE_CAMERA_SWITCH = "CAMERA_SWITCH"
    const val TYPE_CAMERA_CAPTURE = "CAMERA_CAPTURE"
    const val TYPE_AUDIO_STATUS = "AUDIO_STATUS"
    const val TYPE_CLOSE = "CLOSE"
    const val TYPE_CLOSE_ACK = "CLOSE_ACK"
    const val TYPE_ROOT_REQUEST = "ROOT_REQUEST"
    const val TYPE_ROOT_DECISION = "ROOT_DECISION"
    const val TYPE_BATTERY_GET = "BATTERY_GET"
    const val TYPE_BATTERY = "BATTERY"
    const val TYPE_VIBRATOR = "VIBRATOR"

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun encode(msg: BridgeWireMessage): String {
        val outgoing = if (msg.version <= 0) msg.copy(version = PROTOCOL_VERSION) else msg
        return json.encodeToString(outgoing)
    }

    fun decode(line: String, expectedRunId: String? = null): BridgeDecodeResult {
        val bytes = line.toByteArray(Charsets.UTF_8)
        if (bytes.isEmpty() || bytes.size > MAX_LINE_BYTES) {
            return BridgeDecodeResult.Rejected(
                EngineErrorCode.UNSUPPORTED,
                "控制消息长度非法（${bytes.size} B，上限 $MAX_LINE_BYTES B）",
            )
        }
        val msg = runCatching {
            json.decodeFromString(BridgeWireMessage.serializer(), line)
        }.getOrElse {
            return BridgeDecodeResult.Rejected(EngineErrorCode.UNSUPPORTED, "控制消息 JSON 格式无效")
        }
        if (msg.version != PROTOCOL_VERSION) {
            return BridgeDecodeResult.Rejected(
                EngineErrorCode.UNSUPPORTED,
                "不支持或缺少硬件通道协议版本：v${msg.version}（期望 v$PROTOCOL_VERSION）",
            )
        }
        if (expectedRunId != null && (msg.runId.isBlank() || msg.runId != expectedRunId)) {
            return BridgeDecodeResult.Rejected(
                EngineErrorCode.STALE_SESSION,
                "缺少或过期的运行编号（${msg.runId.ifBlank { "empty" }}）",
            )
        }
        return BridgeDecodeResult.Valid(msg)
    }
}
