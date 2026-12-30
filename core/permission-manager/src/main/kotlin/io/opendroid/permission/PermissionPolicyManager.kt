package io.opendroid.permission

import io.opendroid.engine.api.BridgeChannel
import io.opendroid.engine.api.InstanceId
import io.opendroid.engine.api.RunId
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.Serializable

@Serializable
enum class RootGrantScope {
    DENIED,
    ONCE,
    THIS_RUN,
}

@Serializable
data class RootGrantRecord(
    val instanceId: String,
    val runId: String,
    val packageName: String,
    val signatureSha256: String,
    val containerUid: Int,
    val scope: RootGrantScope,
    val grantedAtMs: Long,
)

@Serializable
data class HardwareSharePolicy(
    val location: Boolean = false,
    val motionSensors: Boolean = false,
    val camera: Boolean = false,
    val microphone: Boolean = false,
) {
    fun isEnabled(channel: BridgeChannel): Boolean = when (channel) {
        BridgeChannel.LOCATION -> location
        BridgeChannel.MOTION_SENSORS -> motionSensors
        BridgeChannel.CAMERA -> camera
        BridgeChannel.AUDIO_INPUT -> microphone
        BridgeChannel.AUDIO_OUTPUT -> true
    }

    fun activeChannels(): Set<BridgeChannel> = buildSet {
        if (location) add(BridgeChannel.LOCATION)
        if (motionSensors) add(BridgeChannel.MOTION_SENSORS)
        if (camera) add(BridgeChannel.CAMERA)
        if (microphone) add(BridgeChannel.AUDIO_INPUT)
    }
}

/**
 * Enforces OpenDroid's permission model (docs/OpenDroid-DEV.md §4):
 * - Container Root is disabled by default and scoped to (instanceId, runId, package, normalized signature, uid).
 * - Host hardware sharing is controlled explicitly by host toggles; container Root never bypasses it.
 * - Restart or upgrade invalidates all prior run grants.
 */
class PermissionPolicyManager {
    private val rootEnabledByInstance = ConcurrentHashMap<String, Boolean>()
    private val sharePolicies = ConcurrentHashMap<String, HardwareSharePolicy>()
    private val backgroundPaused = ConcurrentHashMap<String, Boolean>()
    private val grants = ConcurrentHashMap<String, MutableList<RootGrantRecord>>()

    fun isContainerRootEnabled(instanceId: InstanceId): Boolean =
        rootEnabledByInstance[instanceId.value] ?: false

    fun setContainerRootEnabled(instanceId: InstanceId, enabled: Boolean) {
        rootEnabledByInstance[instanceId.value] = enabled
        if (!enabled) {
            grants.remove(instanceId.value)
        }
    }

    fun hardwareSharePolicy(instanceId: InstanceId): HardwareSharePolicy =
        sharePolicies[instanceId.value] ?: HardwareSharePolicy()

    fun updateHardwareSharePolicy(instanceId: InstanceId, policy: HardwareSharePolicy) {
        sharePolicies[instanceId.value] = policy
    }

    fun disableAllHardwareShares(instanceId: InstanceId) {
        sharePolicies[instanceId.value] = HardwareSharePolicy()
        backgroundPaused[instanceId.value] = false
    }

    fun isHardwarePausedForBackground(instanceId: InstanceId): Boolean =
        backgroundPaused[instanceId.value] == true

    fun setHardwarePausedForBackground(instanceId: InstanceId, paused: Boolean) {
        backgroundPaused[instanceId.value] = paused
    }

    fun grantRoot(record: RootGrantRecord) {
        if (!isContainerRootEnabled(InstanceId(record.instanceId))) return
        val normalized = record.copy(signatureSha256 = normalizeDigest(record.signatureSha256))
        val list = grants.computeIfAbsent(normalized.instanceId) { mutableListOf() }
        synchronized(list) {
            list.removeAll {
                it.packageName == normalized.packageName &&
                    it.signatureSha256 == normalized.signatureSha256 &&
                    it.containerUid == normalized.containerUid
            }
            if (normalized.scope != RootGrantScope.DENIED) {
                list.add(normalized)
            }
        }
    }

    fun revokeRootGrant(
        instanceId: InstanceId,
        packageName: String,
        signatureSha256: String,
        containerUid: Int,
    ) {
        val norm = normalizeDigest(signatureSha256)
        val list = grants[instanceId.value] ?: return
        synchronized(list) {
            list.removeAll {
                it.packageName == packageName &&
                    it.signatureSha256 == norm &&
                    it.containerUid == containerUid
            }
        }
    }

    fun activeRootGrants(instanceId: InstanceId, activeRunId: RunId?): List<RootGrantRecord> {
        if (activeRunId == null) return emptyList()
        val list = grants[instanceId.value] ?: return emptyList()
        return synchronized(list) {
            list.filter { it.runId == activeRunId.value }
        }
    }

    fun verifyRootAccess(
        instanceId: InstanceId,
        activeRunId: RunId,
        packageName: String,
        signatureSha256: String,
        containerUid: Int,
    ): Boolean {
        if (!isContainerRootEnabled(instanceId)) return false
        val norm = normalizeDigest(signatureSha256)
        val list = grants[instanceId.value] ?: return false
        synchronized(list) {
            val match = list.firstOrNull {
                it.runId == activeRunId.value &&
                    it.packageName == packageName &&
                    it.signatureSha256 == norm &&
                    it.containerUid == containerUid
            } ?: return false
            if (match.scope == RootGrantScope.ONCE) {
                list.remove(match)
            }
            return true
        }
    }

    fun invalidateRunGrants(instanceId: InstanceId) {
        grants.remove(instanceId.value)
    }

    private fun normalizeDigest(digest: String): String =
        digest.trim().lowercase(Locale.ROOT)
}
