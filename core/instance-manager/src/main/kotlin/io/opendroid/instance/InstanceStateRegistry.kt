package io.opendroid.instance

import io.opendroid.engine.api.EngineCapabilities
import java.io.File
import java.util.Collections
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex

/**
 * Thread-safe state, per-instance lock, path validation, and idempotent receipt registry shared
 * across [DefaultInstanceController] and its domain coordinators.
 */
internal class InstanceStateRegistry(
    private val instancesRootDir: File,
) {
    private val allStatesLock = Any()
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val states = ConcurrentHashMap<String, MutableStateFlow<InstanceState>>()
    private val allStatesFlow = MutableStateFlow<List<InstanceState>>(emptyList())

    private val recentReceipts: MutableMap<String, OperationReceipt> = Collections.synchronizedMap(
        object : LinkedHashMap<String, OperationReceipt>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, OperationReceipt>): Boolean =
                size > MAX_RECENT_RECEIPTS
        },
    )

    fun observe(instanceId: String): StateFlow<InstanceState> = stateFlowFor(instanceId).asStateFlow()

    fun observeAll(): StateFlow<List<InstanceState>> = allStatesFlow.asStateFlow()

    fun lockFor(instanceId: String): Mutex = locks.computeIfAbsent(instanceId) { Mutex() }

    fun stateFlowFor(instanceId: String): MutableStateFlow<InstanceState> =
        states.computeIfAbsent(instanceId) { MutableStateFlow(InstanceState(instanceId = instanceId)) }

    fun currentOrNull(instanceId: String): InstanceState? = states[instanceId]?.value

    fun firstOtherActiveInstanceId(excludeInstanceId: String): String? =
        states.entries.firstOrNull { (id, flow) ->
            val s = flow.value
            id != excludeInstanceId && (s.isActive || s.status == InstanceStatus.STOPPING || s.activeRunId != null)
        }?.key

    fun updateState(instanceId: String, transform: (InstanceState) -> InstanceState) {
        synchronized(allStatesLock) {
            val flow = stateFlowFor(instanceId)
            flow.value = transform(flow.value)
            publishAllStatesLocked()
        }
    }

    fun removeState(instanceId: String) {
        synchronized(allStatesLock) {
            states.remove(instanceId)
            publishAllStatesLocked()
        }
    }

    fun <T> withAllStatesLock(block: () -> T): T = synchronized(allStatesLock) {
        val result = block()
        publishAllStatesLocked()
        result
    }

    fun getReceipt(operationId: String): OperationReceipt? = recentReceipts[operationId]

    fun recordReceipt(operationId: String, receipt: OperationReceipt) {
        recentReceipts[operationId] = receipt
    }

    fun isValidInstanceId(instanceId: String): Boolean =
        INSTANCE_ID_REGEX.matches(instanceId) && instanceId != "." && instanceId != ".."

    fun resolveInstanceDir(instanceId: String): File {
        require(isValidInstanceId(instanceId)) { "Invalid instanceId: $instanceId" }
        val resolved = File(instancesRootDir, instanceId)
        val rootCanon = instancesRootDir.toPath().toAbsolutePath().normalize()
        val resolvedCanon = resolved.toPath().toAbsolutePath().normalize()
        require(resolvedCanon.parent == rootCanon) { "Resolved path escaped instances root" }
        return resolved
    }

    fun checkCompatibility(meta: InstanceMetadata, caps: EngineCapabilities): String? {
        if (meta.instanceFormatVersion !in caps.supportedInstanceFormats) {
            return "当前引擎仅支持实例格式 ${caps.supportedInstanceFormats.first}..${caps.supportedInstanceFormats.last}，" +
                "该实例格式版本为 ${meta.instanceFormatVersion}，原数据已保留且未修改。"
        }
        val missingCaps = meta.requiredCapabilities - caps.requiredCapabilities
        if (missingCaps.isNotEmpty()) {
            return "当前引擎缺少所需能力：${missingCaps.joinToString()}，原数据已保留。"
        }
        if (meta.renderer !in caps.supportedRenderers) {
            return "缺少必需的 Vulkan GPU 渲染组件，请安装完整版本后重试。"
        }
        return null
    }

    private fun publishAllStatesLocked() {
        allStatesFlow.value = states.values
            .map { it.value }
            .sortedByDescending { it.metadata?.createdAtMs ?: 0L }
    }

    companion object {
        private const val MAX_RECENT_RECEIPTS = 128
        private val INSTANCE_ID_REGEX = Regex("^[A-Za-z0-9._-]{1,64}$")
    }
}
