package io.opendroid.bench3d

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BenchModelsTest {

    @Test
    fun `parseSuiteSpec resolves cpu, gpu, and explicit task lists`() {
        assertEquals(12, BenchCatalog.parseSuiteSpec("all").size)
        assertEquals(4, BenchCatalog.parseSuiteSpec("cpu").size)
        assertTrue(BenchCatalog.parseSuiteSpec("cpu").all { it.api == BenchApi.CPU })
        assertEquals(8, BenchCatalog.parseSuiteSpec("gpu").size)
        assertEquals(4, BenchCatalog.parseSuiteSpec("gles").size)
        assertEquals(4, BenchCatalog.parseSuiteSpec("vulkan").size)
        assertEquals(6, BenchCatalog.parseSuiteSpec("offscreen").size)

        val custom = BenchCatalog.parseSuiteSpec("cpu:cpu_single,gles:draw_storm,vk:pbr_offscreen")
        assertEquals(
            listOf(
                BenchTask(BenchApi.CPU, BenchScene.CPU_SINGLE),
                BenchTask(BenchApi.GLES3, BenchScene.DRAW_STORM),
                BenchTask(BenchApi.VULKAN, BenchScene.PBR_OFFSCREEN),
            ),
            custom,
        )
    }

    @Test
    fun `composite score uses geometric mean for CPU and verified offscreen GPU scenes`() {
        val results = listOf(
            SceneResult(ok = true, api = "cpu", scene = "cpu_single", offscreen = true, hardwareGpu = true, pixelOk = true, score = 2000),
            SceneResult(ok = true, api = "cpu", scene = "cpu_multi", offscreen = true, hardwareGpu = true, pixelOk = true, score = 8000),
            SceneResult(ok = true, api = "gles3", scene = "pbr_offscreen", offscreen = true, hardwareGpu = true, pixelOk = true, score = 4000),
            SceneResult(ok = true, api = "gles3", scene = "draw_storm", offscreen = true, hardwareGpu = true, pixelOk = true, score = 9000),
            SceneResult(ok = true, api = "gles3", scene = "pbr_onscreen", offscreen = false, hardwareGpu = true, pixelOk = true, score = 2400),
            SceneResult(ok = true, api = "vulkan", scene = "pbr_offscreen", offscreen = true, hardwareGpu = false, pixelOk = true, score = 5000),
        )
        assertEquals(4000, BenchCatalog.computeApiComposite(results, BenchApi.CPU))
        assertEquals(6000, BenchCatalog.computeApiComposite(results, BenchApi.GLES3))
        assertEquals(0, BenchCatalog.computeApiComposite(results, BenchApi.VULKAN))
        assertFalse(results.last().verified)
        assertEquals(4899, BenchCatalog.computeOverallComposite(4000, 6000, 0))
    }
}
