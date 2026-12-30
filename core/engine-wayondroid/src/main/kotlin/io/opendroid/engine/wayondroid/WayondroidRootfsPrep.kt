package io.opendroid.engine.wayondroid

import java.io.File

/**
 * Adapter-side JNI wrapper calling upstream vine::rootless::extract_rootfs() before
 * libvine_helper.so starts init, enabling OpenDroid to stage guest HAL & su overlays
 * cleanly even on a brand-new instance's very first boot without modifying third_party/wayondroid.
 */
internal object WayondroidRootfsPrep {
    val isLoaded: Boolean = try {
        System.loadLibrary("opendroid_rootfs")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    }

    fun ensureExtracted(instanceDir: File): Result<Unit> {
        if (!isLoaded) {
            return Result.failure(IllegalStateException("libopendroid_rootfs.so 未加载"))
        }
        val err = nativeExtractRootfs(instanceDir.absolutePath)
        return if (err == null) {
            Result.success(Unit)
        } else {
            Result.failure(IllegalStateException("预解包根文件系统失败：$err"))
        }
    }

    private external fun nativeExtractRootfs(instanceDir: String): String?
}
