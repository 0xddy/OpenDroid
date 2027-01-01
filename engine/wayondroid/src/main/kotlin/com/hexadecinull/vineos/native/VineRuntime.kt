package com.hexadecinull.vineos.native

import android.view.Surface

/**
 * Internal JNI bridge preserving upstream libvine_runtime.so symbol names
 * (Java_com_hexadecinull_vineos_native_VineRuntime_*).
 *
 * Intentionally internal to :core:engine-wayondroid so upper OpenDroid modules
 * never import upstream package names.
 */
internal object VineRuntime {
    val isLoaded: Boolean = try {
        System.loadLibrary("vine_runtime")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    }

    external fun getRuntimeVersion(): String

    external fun hostSupportsAArch32(): Boolean

    external fun probeHost(): String

    external fun verifyQemu(path: String): Boolean

    external fun openDisplay(vinefbPath: String): Long

    external fun onDisplayFrames(handle: Long, available: Runnable, submitted: Runnable)

    external fun onNextFrame(handle: Long, task: Runnable): Boolean

    external fun closeDisplay(handle: Long)

    external fun attachSurface(handle: Long, surface: Surface?)

    external fun detachSurface(handle: Long)

    external fun setDisplayFrameRate(handle: Long, refreshHz: Int)

    external fun startRendering(handle: Long): Boolean

    external fun stopRendering(handle: Long)

    external fun displayInfo(handle: Long): LongArray
}
