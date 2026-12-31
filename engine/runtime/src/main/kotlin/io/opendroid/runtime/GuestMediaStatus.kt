package io.opendroid.runtime

import android.hardware.HardwareBuffer
import android.system.Os
import android.system.OsConstants
import android.util.Log
import io.opendroid.instance.InstanceController
import io.opendroid.instance.InstanceState
import kotlinx.coroutines.CancellationException

/** Observations from one boot. A working Vulkan driver alone does not imply interop. */
data class GuestMediaStatus(
    val instanceId: String,
    val runId: String,
    val renderer: String?,
    val systemHeap: Boolean?,
    val gpuDataBuffer: Boolean?,
) {
    val softwareRendering: Boolean?
        get() = renderer?.let { gl ->
            listOf("SwiftShader", "llvmpipe", "lavapipe").any { gl.contains(it, ignoreCase = true) }
        }
}

// Gfxstream needs CPU-mappable external buffers. Test the allocation in the
// host app's domain, without relying on a model, GPU name or advertised API.
internal fun supportsGpuDataBuffer(): Boolean? = try {
    val bytes = Os.sysconf(OsConstants._SC_PAGESIZE).toInt()
    val usage = HardwareBuffer.USAGE_CPU_READ_OFTEN or HardwareBuffer.USAGE_CPU_WRITE_OFTEN or
        HardwareBuffer.USAGE_GPU_DATA_BUFFER
    if (!HardwareBuffer.isSupported(bytes, 1, HardwareBuffer.BLOB, 1, usage)) {
        false
    } else {
        HardwareBuffer.create(bytes, 1, HardwareBuffer.BLOB, 1, usage).use { true }
    }
} catch (_: IllegalArgumentException) {
    false
} catch (_: Exception) {
    null
}

internal fun parseMediaStatus(id: String, run: String, output: String, gpuBuffer: Boolean?): GuestMediaStatus {
    val lines = output.lineSequence().map { it.trim() }
    val renderer = lines.firstOrNull { it.startsWith("GLES:") }
        ?.removePrefix("GLES:")?.trim()?.takeIf { it.isNotEmpty() }?.take(240)
    val heap = when (lines.firstOrNull { it.startsWith("system_heap=") }) {
        "system_heap=1" -> true
        "system_heap=0" -> false
        else -> null
    }
    return GuestMediaStatus(id, run, renderer, heap, gpuBuffer)
}

internal suspend fun InstanceController.readMediaStatus(state: InstanceState, runId: String): GuestMediaStatus {
    val check = """
        if [ -c /dev/dma_heap/system ] && [ -r /dev/dma_heap/system ]; then
            echo system_heap=1
        else
            echo system_heap=0
        fi
        dumpsys SurfaceFlinger | grep -m1 '^[[:space:]]*GLES:'
    """.trimIndent()
    val output = try {
        execInGuest(state.instanceId, listOf("/system/bin/sh", "-c", check), timeoutMs = 8_000L).output
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w("GuestMedia", "Could not query guest graphics", e)
        ""
    }
    return parseMediaStatus(state.instanceId, runId, output, supportsGpuDataBuffer()).also {
        Log.i("GuestMedia", "systemHeap=${it.systemHeap} gpuDataBuffer=${it.gpuDataBuffer} software=${it.softwareRendering} renderer=${it.renderer}")
    }
}
