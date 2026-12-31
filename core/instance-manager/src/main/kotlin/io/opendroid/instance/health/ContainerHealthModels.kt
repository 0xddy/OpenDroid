package io.opendroid.instance.health

import kotlinx.serialization.Serializable

@Serializable
enum class HealthLevel {
    IDLE,
    HEALTHY,
    WARNING,
    DEGRADED,
    UNRESPONSIVE,
}

@Serializable
enum class IncidentKind {
    ANR,
    OOM,
    NATIVE_CRASH,
    JAVA_CRASH,
    SYSTEM_WARNING,
    UI_FREEZE,
    SYSTEM_HANG,
    BOOT_HANG,
    HAL_CRASH,
    HOST_LOW_MEMORY,
    PROCESS_EXIT,
}

@Serializable
enum class IncidentSeverity {
    INFO,
    WARNING,
    CRITICAL,
}

@Serializable
data class ContainerIncident(
    val id: String,
    val instanceId: String,
    val runId: String? = null,
    val kind: IncidentKind,
    val severity: IncidentSeverity,
    val timestampMs: Long,
    val processName: String,
    val title: String,
    val summary: String,
    val details: String,
    val source: String,
    val fingerprint: String,
    val guestMemAvailableMb: Long? = null,
    val hostMemAvailableMb: Long? = null,
)

data class ContainerHealthSnapshot(
    val instanceId: String,
    val level: HealthLevel = HealthLevel.IDLE,
    val monitoringActive: Boolean = false,
    val lastProbeAtMs: Long = 0L,
    val lastHeartbeatLatencyMs: Long? = null,
    val consecutiveHeartbeatTimeouts: Int = 0,
    val guestMemAvailableMb: Long? = null,
    val guestMemTotalMb: Long? = null,
    val hostMemAvailableMb: Long? = null,
    val hostLowMemory: Boolean = false,
    val lastFrameCount: Long = 0L,
    val uiFreezeSuspected: Boolean = false,
    val criticalServicePids: Map<String, Int> = emptyMap(),
    val totalIncidentCount: Int = 0,
    val countsByKind: Map<IncidentKind, Int> = emptyMap(),
    val latestCriticalIncident: ContainerIncident? = null,
    val statusSummary: String = "容器未运行",
)
