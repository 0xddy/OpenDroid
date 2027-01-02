package io.opendroid.bench3d

import android.view.Surface

interface BenchProgressListener {
    fun onProgress(liveFps: Double, frameCount: Int, progress: Float)
}

object BenchNative {
    init {
        System.loadLibrary("opendroid_bench3d")
    }

    external fun nativeRunScene(
        surface: Surface,
        apiId: Int,
        sceneId: Int,
        warmupMs: Int,
        durationMs: Int,
        listener: BenchProgressListener?,
    ): String

    external fun nativeRunCpuTest(
        testId: Int,
        cacheDir: String,
        durationMs: Int,
    ): String

    external fun nativeCancel()
}
