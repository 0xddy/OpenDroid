package io.opendroid.bench3d

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.encodeToString

class BenchActivity : Activity(), SurfaceHolder.Callback {
    companion object {
        private const val TAG = "OdBench3D"
        const val EXTRA_SUITE = "suite"
        const val EXTRA_WARMUP_MS = "warmup_ms"
        const val EXTRA_DURATION_MS = "duration_ms"
        const val EXTRA_CPU_DURATION_MS = "cpu_duration_ms"
        const val EXTRA_AUTO_RUN = "auto_run"
        const val EXTRA_RUN_ID = "run_id"
    }

    private val worker = Executors.newSingleThreadExecutor()
    private val running = AtomicBoolean(false)

    private lateinit var surfaceView: SurfaceView
    private lateinit var hudPanel: LinearLayout
    private lateinit var hudTitle: TextView
    private lateinit var hudFps: TextView
    private lateinit var hudProgress: ProgressBar
    private lateinit var dashboardScroll: ScrollView
    private lateinit var headerScore: TextView
    private lateinit var statusLine: TextView
    private lateinit var resultsBox: LinearLayout
    private lateinit var btnCancel: Button

    @Volatile
    private var activeSurface: Surface? = null
    private var pendingAutoIntent: Intent? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(buildRootView())
        if (intent?.getBooleanExtra(EXTRA_AUTO_RUN, false) == true) {
            pendingAutoIntent = intent
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_AUTO_RUN, false)) {
            if (activeSurface != null && !running.get()) {
                launchFromIntent(intent)
            } else {
                pendingAutoIntent = intent
            }
        }
    }

    override fun onDestroy() {
        BenchNative.nativeCancel()
        worker.shutdownNow()
        super.onDestroy()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        activeSurface = holder.surface
        val pending = pendingAutoIntent
        if (pending != null && !running.get()) {
            pendingAutoIntent = null
            launchFromIntent(pending)
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        activeSurface = holder.surface
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        activeSurface = null
        BenchNative.nativeCancel()
    }

    private fun launchFromIntent(intent: Intent) {
        val suite = BenchCatalog.parseSuiteSpec(intent.getStringExtra(EXTRA_SUITE))
        val warmupMs = intent.getIntExtra(EXTRA_WARMUP_MS, 2000).coerceIn(300, 15000)
        val durationMs = intent.getIntExtra(EXTRA_DURATION_MS, 6000).coerceIn(1000, 60000)
        val cpuDurationMs = intent.getIntExtra(EXTRA_CPU_DURATION_MS, 2500).coerceIn(1000, 30000)
        val runId = intent.getStringExtra(EXTRA_RUN_ID)?.takeIf { it.isNotBlank() }
            ?: "run-${System.currentTimeMillis()}"
        startSuite(suite, warmupMs, durationMs, cpuDurationMs, runId)
    }

    private fun startSuite(
        tasks: List<BenchTask>,
        warmupMs: Int,
        durationMs: Int,
        cpuDurationMs: Int,
        runId: String,
    ) {
        val needsSurface = tasks.any { it.api != BenchApi.CPU }
        if (needsSurface && (activeSurface == null || !activeSurface!!.isValid)) {
            statusLine.text = "等待渲染表面就绪…"
            return
        }
        if (!running.compareAndSet(false, true)) return

        runOnUiThread {
            dashboardScroll.visibility = View.GONE
            hudPanel.visibility = View.VISIBLE
            btnCancel.visibility = View.VISIBLE
            hudProgress.progress = 0
            resultsBox.removeAllViews()
        }

        worker.execute {
            val results = mutableListOf<SceneResult>()
            Log.i(TAG, "START run_id=$runId tasks=${tasks.joinToString(",") { it.key }} warmup_ms=$warmupMs duration_ms=$durationMs cpu_ms=$cpuDurationMs")

            for ((idx, task) in tasks.withIndex()) {
                runOnUiThread {
                    hudTitle.text = "[${idx + 1}/${tasks.size}] ${task.label}"
                    hudFps.text = if (task.api == BenchApi.CPU) "CPU / 内存计算中…" else "预热中…"
                    hudProgress.progress = if (task.api == BenchApi.CPU) 50 else 0
                }

                val rawJson = if (task.api == BenchApi.CPU) {
                    BenchNative.nativeRunCpuTest(task.scene.nativeId, cacheDir.absolutePath, cpuDurationMs)
                } else {
                    val curSurface = activeSurface
                    if (curSurface == null || !curSurface.isValid) break
                    val listener = object : BenchProgressListener {
                        override fun onProgress(liveFps: Double, frameCount: Int, progress: Float) {
                            runOnUiThread {
                                hudFps.text = String.format(Locale.US, "%.1f FPS · %d 帧", liveFps, frameCount)
                                hudProgress.progress = (progress * 100f).toInt().coerceIn(0, 100)
                            }
                        }
                    }
                    BenchNative.nativeRunScene(
                        curSurface,
                        task.api.nativeId,
                        task.scene.nativeId,
                        warmupMs,
                        durationMs,
                        listener,
                    )
                }

                // Prefix each compact result with runId so logcat parsers never exceed 4KB per line.
                Log.i(TAG, "RESULT $runId $rawJson")
                val parsed = runCatching {
                    BenchCatalog.json.decodeFromString<SceneResult>(rawJson)
                }.getOrElse {
                    SceneResult(ok = false, error = "JSON parse error: ${it.message}", api = task.api.wireName, scene = task.scene.wireName)
                }
                results += parsed
                if (parsed.error == "cancelled") break
            }

            val cpuScore = BenchCatalog.computeApiComposite(results, BenchApi.CPU)
            val glesScore = BenchCatalog.computeApiComposite(results, BenchApi.GLES3)
            val vkScore = BenchCatalog.computeApiComposite(results, BenchApi.VULKAN)
            val overall = BenchCatalog.computeOverallComposite(cpuScore, glesScore, vkScore)
            val allVerified = results.isNotEmpty() && results.all { it.verified }
            val model = "${Build.MANUFACTURER} ${Build.MODEL}".trim()

            val fullSummary = SuiteSummary(
                runId = runId,
                deviceModel = model,
                androidApi = Build.VERSION.SDK_INT,
                cpuScore = cpuScore,
                glesScore = glesScore,
                vulkanScore = vkScore,
                overallScore = overall,
                allVerified = allVerified,
                results = results,
            )
            runCatching { File(filesDir, "bench3d_last.json").writeText(BenchCatalog.json.encodeToString(fullSummary)) }

            val compactHeader = SuiteSummaryHeader(
                runId = runId,
                deviceModel = model,
                androidApi = Build.VERSION.SDK_INT,
                cpuScore = cpuScore,
                glesScore = glesScore,
                vulkanScore = vkScore,
                overallScore = overall,
                allVerified = allVerified,
                resultCount = results.size,
            )
            Log.i(TAG, "SUMMARY ${BenchCatalog.json.encodeToString(compactHeader)}")

            running.set(false)
            runOnUiThread {
                hudPanel.visibility = View.GONE
                btnCancel.visibility = View.GONE
                dashboardScroll.visibility = View.VISIBLE
                renderSummary(fullSummary)
            }
        }
    }

    private fun renderSummary(summary: SuiteSummary) {
        val hwBadge = if (summary.allVerified) "GPU + 像素 + CPU 校验全通过" else "存在异常或软件渲染"
        headerScore.text = "综合 ${summary.overallScore} · CPU ${summary.cpuScore} · GLES ${summary.glesScore} · Vulkan ${summary.vulkanScore}"
        statusLine.text = "${summary.deviceModel} · API ${summary.androidApi} · $hwBadge"

        resultsBox.removeAllViews()
        for (r in summary.results) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(10), dp(14), dp(10))
                background = roundedBox(if (r.verified) 0xFF172033.toInt() else 0xFF33181C.toInt(), dp(12))
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
                lp.bottomMargin = dp(8)
                layoutParams = lp
            }
            val title = TextView(this).apply {
                text = if (r.api == "cpu") {
                    String.format(
                        Locale.US,
                        "CPU · %s   %.2f %s  (Score %d)",
                        r.scene,
                        r.primaryValue,
                        r.primaryUnit,
                        r.score,
                    )
                } else {
                    String.format(
                        Locale.US,
                        "%s · %s [%dx%d%s]  %.2f FPS (Score %d)",
                        r.api.uppercase(Locale.US),
                        r.scene,
                        r.width,
                        r.height,
                        if (r.offscreen) " Off" else " On",
                        r.fps,
                        r.score,
                    )
                }
                setTextColor(if (r.verified) 0xFFE2E8F0.toInt() else 0xFFFCA5A5.toInt())
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
            }
            val detail = TextView(this).apply {
                text = if (!r.ok) {
                    "失败: ${r.error}"
                } else if (r.api == "cpu") {
                    val extra = buildString {
                        append(r.renderer)
                        if (r.secondaryUnit.isNotEmpty()) append(String.format(Locale.US, " · %.2f %s", r.secondaryValue, r.secondaryUnit))
                        if (r.tertiaryUnit.isNotEmpty()) append(String.format(Locale.US, " · %.2f %s", r.tertiaryValue, r.tertiaryUnit))
                    }
                    extra
                } else {
                    String.format(
                        Locale.US,
                        "1%%Low %.1f FPS · avg %.2fms · p99 %.2fms · %d draws · %dk tris\n%s · pixel=%s (%.0f%% hash=%s)",
                        r.onePctLowFps,
                        r.avgMs,
                        r.p99Ms,
                        r.drawCalls,
                        r.triangles / 1000,
                        r.renderer,
                        if (r.pixelOk) "OK" else "FAIL",
                        r.nonBlackRatio * 100.0,
                        r.pixelHash,
                    )
                }
                setTextColor(0xFF94A3B8.toInt())
                textSize = 12f
                typeface = Typeface.MONOSPACE
            }
            card.addView(title)
            card.addView(detail)
            resultsBox.addView(card)
        }
    }

    private fun buildRootView(): View {
        val root = FrameLayout(this).apply { setBackgroundColor(0xFF0A0F1A.toInt()) }

        surfaceView = SurfaceView(this).apply {
            holder.addCallback(this@BenchActivity)
        }
        root.addView(
            surfaceView,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT),
        )

        hudPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = roundedBox(0xCC0D1424.toInt(), dp(14))
            visibility = View.GONE
        }
        hudTitle = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
        }
        hudFps = TextView(this).apply {
            setTextColor(0xFF38BDF8.toInt())
            textSize = 20f
            typeface = Typeface.MONOSPACE
        }
        hudProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
        }
        hudPanel.addView(hudTitle)
        hudPanel.addView(hudFps)
        hudPanel.addView(hudProgress)
        root.addView(
            hudPanel,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP).apply {
                setMargins(dp(16), dp(36), dp(16), 0)
            },
        )

        btnCancel = Button(this).apply {
            text = "中止测试"
            setTextColor(Color.WHITE)
            background = roundedBox(0xCC7F1D1D.toInt(), dp(20))
            visibility = View.GONE
            setOnClickListener { BenchNative.nativeCancel() }
        }
        root.addView(
            btnCancel,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply {
                setMargins(0, 0, dp(16), dp(24))
            },
        )

        dashboardScroll = ScrollView(this).apply {
            setBackgroundColor(0xE80A0F1A.toInt())
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(42), dp(18), dp(24))
        }
        val appTitle = TextView(this).apply {
            text = "OpenDroid Bench3D"
            setTextColor(Color.WHITE)
            textSize = 24f
            typeface = Typeface.DEFAULT_BOLD
        }
        headerScore = TextView(this).apply {
            text = "CPU + GLES 3.0 + Vulkan 1.1 重负载基准套件"
            setTextColor(0xFF38BDF8.toInt())
            textSize = 14f
            setPadding(0, dp(4), 0, dp(2))
        }
        statusLine = TextView(this).apply {
            text = "${Build.MANUFACTURER} ${Build.MODEL} · API ${Build.VERSION.SDK_INT} · 1440p Extreme / 2000 Draws / CPU+容器开销"
            setTextColor(0xFF94A3B8.toInt())
            textSize = 12f
            setPadding(0, 0, 0, dp(14))
        }

        val btnRow1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.bottomMargin = dp(8)
            layoutParams = lp
        }
        btnRow1.addView(
            makeButton("全量套件 (CPU+3D)", 0xFF2563EB.toInt()) {
                startSuite(BenchCatalog.fullSuite(), 1500, 6000, 2500, "ui-all-${System.currentTimeMillis()}")
            },
            weightedBtnParams(1.2f, dp(6)),
        )
        btnRow1.addView(
            makeButton("仅 CPU/系统", 0xFFD97706.toInt()) {
                startSuite(BenchCatalog.cpuSuite(), 1500, 6000, 2500, "ui-cpu-${System.currentTimeMillis()}")
            },
            weightedBtnParams(0.8f, 0),
        )

        val btnRow2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.bottomMargin = dp(12)
            layoutParams = lp
        }
        btnRow2.addView(
            makeButton("仅 GLES 3.0", 0xFF0F766E.toInt()) {
                startSuite(BenchCatalog.parseSuiteSpec("gles"), 1500, 6000, 2500, "ui-gles-${System.currentTimeMillis()}")
            },
            weightedBtnParams(1f, dp(6)),
        )
        btnRow2.addView(
            makeButton("仅 Vulkan 1.1", 0xFF7C3AED.toInt()) {
                startSuite(BenchCatalog.parseSuiteSpec("vulkan"), 1500, 6000, 2500, "ui-vk-${System.currentTimeMillis()}")
            },
            weightedBtnParams(1f, 0),
        )

        resultsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        content.addView(appTitle)
        content.addView(headerScore)
        content.addView(statusLine)
        content.addView(btnRow1)
        content.addView(btnRow2)
        content.addView(resultsBox)
        dashboardScroll.addView(content)
        root.addView(
            dashboardScroll,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT),
        )
        return root
    }

    private fun makeButton(label: String, bgColor: Int, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        isAllCaps = false
        setTextColor(Color.WHITE)
        textSize = 13f
        background = roundedBox(bgColor, dp(12))
        setOnClickListener { onClick() }
    }

    private fun weightedBtnParams(weight: Float, endMargin: Int) =
        LinearLayout.LayoutParams(0, dp(44), weight).apply { rightMargin = endMargin }

    private fun roundedBox(color: Int, radiusPx: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radiusPx.toFloat()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()
}
