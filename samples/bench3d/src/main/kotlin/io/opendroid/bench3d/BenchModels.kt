package io.opendroid.bench3d

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

enum class BenchApi(val nativeId: Int, val wireName: String, val displayName: String) {
    CPU(2, "cpu", "CPU / 系统"),
    GLES3(0, "gles3", "OpenGL ES 3.0"),
    VULKAN(1, "vulkan", "Vulkan 1.1"),
}

enum class BenchScene(
    val nativeId: Int,
    val wireName: String,
    val displayName: String,
    val description: String,
    val offscreen: Boolean,
    val isCpu: Boolean = false,
) {
    // Native CPU + Memory + Container Tax suite
    CPU_SINGLE(0, "cpu_single", "CPU Single-Core", "单核光追 + FP32矩阵 + SHA-256", true, isCpu = true),
    CPU_MULTI(1, "cpu_multi", "CPU Multi-Core", "全核并行混合算力", true, isCpu = true),
    MEM_BANDWIDTH(2, "mem_bandwidth", "Memory BW & Latency", "32MB STREAM 带宽 + 16MB 随机延迟", true, isCpu = true),
    CONTAINER_TAX(3, "container_tax", "Syscall / VFS / Futex", "容器路径虚拟化 + 系统调用 + 线程唤醒损耗", true, isCpu = true),

    // Heavy 3DMark Extreme-tier GPU scenes (identical on GLES 3.0 & Vulkan 1.1)
    PBR_ONSCREEN(0, "pbr_onscreen", "PBR Citadel Onscreen", "实机分辨率 · 18万面 + 体积光 + 护盾", false),
    PBR_OFFSCREEN(1, "pbr_offscreen", "PBR 1440p Extreme", "2560×1440 无锁帧 · 22万面 + 10x PBR + 4层护盾", true),
    DRAW_STORM(2, "draw_storm", "Draw Storm 2000", "720p 无锁帧 · 2000 Draw Calls/帧 + 8纹理切换", true),
    SHADOW_PASS(3, "shadow_pass", "Shadow 2048² + Overdraw", "1080p + 2048² 16点软阴影 + 4层半透明混合", true),
}

data class BenchTask(val api: BenchApi, val scene: BenchScene) {
    val key: String get() = "${api.wireName}:${scene.wireName}"
    val label: String get() = "${api.displayName} · ${scene.displayName}"
}

@Serializable
data class SceneResult(
    val ok: Boolean = false,
    val error: String = "",
    val api: String = "",
    val scene: String = "",
    val width: Int = 0,
    val height: Int = 0,
    val offscreen: Boolean = false,
    val vendor: String = "",
    val renderer: String = "",
    val version: String = "",
    @SerialName("hardware_gpu") val hardwareGpu: Boolean = false,
    val frames: Int = 0,
    @SerialName("elapsed_s") val elapsedS: Double = 0.0,
    val fps: Double = 0.0,
    @SerialName("avg_ms") val avgMs: Double = 0.0,
    @SerialName("p50_ms") val p50Ms: Double = 0.0,
    @SerialName("p95_ms") val p95Ms: Double = 0.0,
    @SerialName("p99_ms") val p99Ms: Double = 0.0,
    @SerialName("max_ms") val maxMs: Double = 0.0,
    @SerialName("one_pct_low_fps") val onePctLowFps: Double = 0.0,
    @SerialName("draw_calls") val drawCalls: Int = 0,
    val triangles: Int = 0,
    val score: Int = 0,
    @SerialName("pixel_ok") val pixelOk: Boolean = false,
    @SerialName("non_black_ratio") val nonBlackRatio: Double = 0.0,
    @SerialName("color_stddev") val colorStddev: Double = 0.0,
    @SerialName("pixel_hash") val pixelHash: String = "",
    @SerialName("primary_value") val primaryValue: Double = 0.0,
    @SerialName("primary_unit") val primaryUnit: String = "",
    @SerialName("secondary_value") val secondaryValue: Double = 0.0,
    @SerialName("secondary_unit") val secondaryUnit: String = "",
    @SerialName("tertiary_value") val tertiaryValue: Double = 0.0,
    @SerialName("tertiary_unit") val tertiaryUnit: String = "",
) {
    val verified: Boolean get() = ok && hardwareGpu && pixelOk
}

@Serializable
data class SuiteSummaryHeader(
    @SerialName("run_id") val runId: String,
    @SerialName("device_model") val deviceModel: String,
    @SerialName("android_api") val androidApi: Int,
    @SerialName("cpu_score") val cpuScore: Int,
    @SerialName("gles_score") val glesScore: Int,
    @SerialName("vulkan_score") val vulkanScore: Int,
    @SerialName("overall_score") val overallScore: Int,
    @SerialName("all_verified") val allVerified: Boolean,
    @SerialName("result_count") val resultCount: Int,
)

@Serializable
data class SuiteSummary(
    @SerialName("run_id") val runId: String,
    @SerialName("device_model") val deviceModel: String,
    @SerialName("android_api") val androidApi: Int,
    @SerialName("cpu_score") val cpuScore: Int,
    @SerialName("gles_score") val glesScore: Int,
    @SerialName("vulkan_score") val vulkanScore: Int,
    @SerialName("overall_score") val overallScore: Int,
    @SerialName("all_verified") val allVerified: Boolean,
    val results: List<SceneResult>,
)

object BenchCatalog {
    val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun cpuSuite(): List<BenchTask> = listOf(
        BenchTask(BenchApi.CPU, BenchScene.CPU_SINGLE),
        BenchTask(BenchApi.CPU, BenchScene.CPU_MULTI),
        BenchTask(BenchApi.CPU, BenchScene.MEM_BANDWIDTH),
        BenchTask(BenchApi.CPU, BenchScene.CONTAINER_TAX),
    )

    fun gpuSuite(): List<BenchTask> = listOf(
        BenchTask(BenchApi.GLES3, BenchScene.PBR_OFFSCREEN),
        BenchTask(BenchApi.GLES3, BenchScene.DRAW_STORM),
        BenchTask(BenchApi.GLES3, BenchScene.SHADOW_PASS),
        BenchTask(BenchApi.GLES3, BenchScene.PBR_ONSCREEN),
        BenchTask(BenchApi.VULKAN, BenchScene.PBR_OFFSCREEN),
        BenchTask(BenchApi.VULKAN, BenchScene.DRAW_STORM),
        BenchTask(BenchApi.VULKAN, BenchScene.SHADOW_PASS),
        BenchTask(BenchApi.VULKAN, BenchScene.PBR_ONSCREEN),
    )

    fun fullSuite(): List<BenchTask> = cpuSuite() + gpuSuite()

    fun parseSuiteSpec(spec: String?): List<BenchTask> {
        val raw = spec?.trim()?.lowercase().orEmpty()
        if (raw.isEmpty() || raw == "all") return fullSuite()
        if (raw == "cpu") return cpuSuite()
        if (raw == "gpu" || raw == "3d") return gpuSuite()
        if (raw == "gles" || raw == "gles3") return gpuSuite().filter { it.api == BenchApi.GLES3 }
        if (raw == "vulkan" || raw == "vk") return gpuSuite().filter { it.api == BenchApi.VULKAN }
        if (raw == "offscreen") return gpuSuite().filter { it.scene.offscreen }

        val parsed = mutableListOf<BenchTask>()
        for (token in raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }) {
            val parts = token.split(":")
            if (parts.size != 2) continue
            val api = when (parts[0]) {
                "cpu" -> BenchApi.CPU
                "gles", "gles3", "gl" -> BenchApi.GLES3
                "vulkan", "vk" -> BenchApi.VULKAN
                else -> null
            } ?: continue
            val scene = BenchScene.entries.firstOrNull {
                it.wireName == parts[1] && (it.isCpu == (api == BenchApi.CPU))
            } ?: continue
            parsed += BenchTask(api, scene)
        }
        return parsed.ifEmpty { fullSuite() }
    }

    /**
     * 3DMark/Geekbench-style geometric mean composite score over verified tests for one category.
     * For GPU APIs, prefer uncapped offscreen scenes when present so 60 Hz VSync never flattens scores.
     */
    fun computeApiComposite(results: List<SceneResult>, api: BenchApi): Int {
        val matching = results.filter { it.api == api.wireName && it.verified && it.score > 0 }
        if (matching.isEmpty()) return 0
        val pool = if (api == BenchApi.CPU) matching else matching.filter { it.offscreen }.ifEmpty { matching }
        val logMean = pool.sumOf { ln(it.score.toDouble()) } / pool.size.toDouble()
        return exp(logMean).roundToInt()
    }

    fun computeOverallComposite(cpuScore: Int, glesScore: Int, vulkanScore: Int): Int {
        val parts = listOf(cpuScore, glesScore, vulkanScore).filter { it > 0 }
        if (parts.isEmpty()) return 0
        val logMean = parts.sumOf { ln(it.toDouble()) } / parts.size.toDouble()
        return exp(logMean).roundToInt()
    }
}
