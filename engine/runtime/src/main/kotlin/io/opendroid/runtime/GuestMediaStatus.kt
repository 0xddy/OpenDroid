package io.opendroid.runtime

import android.hardware.HardwareBuffer
import android.system.Os
import android.system.OsConstants
import android.util.Log
import io.opendroid.instance.InstanceController
import kotlinx.coroutines.CancellationException

/** Observations from one boot. A working Vulkan driver alone does not imply interop. */
data class GuestMediaStatus(
    val instanceId: String,
    val runId: String,
    val renderer: String?,
    val systemHeap: Boolean?,
    val gpuDataBuffer: Boolean?,
) {
    val graphicsError: String?
        get() = when {
            renderer.isNullOrBlank() -> "无法确认系统渲染器，已中止启动。请检查镜像的图形组件。"
            !renderer.contains("Gfxstream", ignoreCase = true) ||
                listOf("SwiftShader", "llvmpipe", "lavapipe").any { renderer.contains(it, ignoreCase = true) } ->
                "系统未使用 Vulkan GPU 加速。请检查宿主驱动和镜像的图形组件。"
            else -> null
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

internal suspend fun InstanceController.readMediaStatus(instanceId: String, runId: String): GuestMediaStatus {
    val check = """
        /vendor/bin/system_heap_probe
        dumpsys SurfaceFlinger | grep -m1 '^[[:space:]]*GLES:'
    """.trimIndent()
    suspend fun query(command: String): String = try {
        execInGuest(instanceId, listOf("/system/bin/sh", "-c", command), timeoutMs = 4_000L).output
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w("GuestMedia", "Could not query guest graphics", e)
        ""
    }
    val buffer = supportsGpuDataBuffer()
    var status = parseMediaStatus(instanceId, runId, query(check), buffer)
    if (status.renderer == null) {
        // Ask the service manager for registration, bounded by the same
        // guest command deadline. A missing renderer still fails closed.
        val registered = "/system/bin/cmd -w SurfaceFlinger help >/dev/null 2>&1"
        status = parseMediaStatus(instanceId, runId, query("$registered\n$check"), buffer)
    }
    Log.i("GuestMedia", "systemHeap=${status.systemHeap} gpuDataBuffer=$buffer renderer=${status.renderer}")
    return status
}
