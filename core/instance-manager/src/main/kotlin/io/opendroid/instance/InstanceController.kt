package io.opendroid.instance

import io.opendroid.engine.api.EngineCapabilities
import io.opendroid.engine.api.EngineExecResult
import io.opendroid.engine.api.TouchAction
import io.opendroid.engine.api.TouchContact
import kotlinx.coroutines.flow.StateFlow

/**
 * Instance lifecycle controller contract (docs/OpenDroid-DEV.md §3 & §7).
 */
interface InstanceController {
    fun engineCapabilities(): EngineCapabilities

    fun observe(instanceId: String): StateFlow<InstanceState>

    fun observeAll(): StateFlow<List<InstanceState>>

    suspend fun loadExistingInstances()

    suspend fun submit(command: InstanceCommand): OperationReceipt

    suspend fun sendTouch(
        instanceId: String,
        action: TouchAction,
        actionIndex: Int,
        contacts: List<TouchContact>,
    )

    suspend fun pressKey(instanceId: String, keyCode: Int)

    suspend fun sendKey(instanceId: String, keyCode: Int, down: Boolean)

    suspend fun sendText(instanceId: String, text: String)

    suspend fun execInGuest(
        instanceId: String,
        argv: List<String>,
        timeoutMs: Long = 10_000L,
    ): EngineExecResult

    suspend fun diagnostics(instanceId: String): String

    fun displayBufferPath(instanceId: String): String?
}
