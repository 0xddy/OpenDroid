package io.opendroid.probe

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.ImageReader
import android.media.MediaRecorder
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.system.Os
import android.system.OsConstants
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.sqrt

/**
 * Shared native/guest probe APK verifying anti-fingerprint cleanliness, R03 persistence,
 * R04 container su, and full hardware HAL bridges (GNSS, All-Sensors, Camera2, Audio, Battery, Vibrator)
 * exclusively via standard Android framework APIs.
 */
class ProbeActivity : Activity() {
    private lateinit var infoView: TextView
    private lateinit var envView: TextView
    private lateinit var hwSysView: TextView
    private lateinit var rootView: TextView
    private lateinit var locationView: TextView
    private lateinit var sensorView: TextView
    private lateinit var cameraView: TextView
    private lateinit var audioView: TextView

    private var locationListener: LocationListener? = null
    private var locationSubscribeMs: Long = 0L
    private var locationCount: Int = 0

    private var sensorListener: SensorEventListener? = null
    private var standardSensorCount: Int = 0

    private var lastRecordedPcm: ShortArray? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val recordFile = File(filesDir, "probe_record.txt")

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 72, 40, 64)
        }

        infoView = TextView(this)
        fun refreshRecord() {
            val saved = if (recordFile.isFile) recordFile.readText() else "(暂无持久化记录)"
            infoView.text = buildString {
                appendLine("Android 硬件与环境验收探针（全标准 API）")
                appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · ABI: ${Build.SUPPORTED_ABIS.joinToString()}")
                appendLine("UID: ${android.os.Process.myUid()} · 页大小: ${Os.sysconf(OsConstants._SC_PAGESIZE)} B")
                appendLine("持久化记录: $saved")
            }
        }
        val writeButton = Button(this).apply {
            text = "R03 写入测试记录"
            setOnClickListener {
                recordFile.writeText("saved_at=${System.currentTimeMillis()} uid=${android.os.Process.myUid()}")
                refreshRecord()
            }
        }

        fun testButton(label: String, tag: String, check: (Long) -> String) = Button(this).apply {
            text = "R14 测试 $label"
            setOnClickListener {
                val clicked = System.nanoTime()
                isEnabled = false
                text = "$label 测试中…"
                kotlin.concurrent.thread(name = tag) {
                    val result = try {
                        check(clicked)
                    } catch (e: Exception) {
                        "失败 · ${e.message ?: e.javaClass.simpleName}"
                    }
                    android.util.Log.i(tag, result)
                    runOnUiThread {
                        if (!isDestroyed) {
                            text = "$label · $result"
                            isEnabled = true
                        }
                    }
                }
            }
        }

        // Environment and hardware summary
        envView = TextView(this)
        hwSysView = TextView(this)
        val refreshEnvButton = Button(this).apply {
            text = "刷新运行环境、电池、马达和传感器信息"
            setOnClickListener {
                refreshEnvAudit()
                refreshSystemHardware()
            }
        }
        val vibrateButton = Button(this).apply {
            text = "测试震动马达（标准 Vibrator API）"
            setOnClickListener { triggerVibrationProbe() }
        }

        // R04 Container Root (su)
        rootView = TextView(this).apply { text = "\n[R04 容器 Root] 未测试" }
        val testRootButton = Button(this).apply {
            text = "R04 申请容器内 Root（su -c id）"
            setOnClickListener { probeContainerRoot() }
        }

        // R05 Location (Standard IGnss HAL -> non-mock GPS)
        locationView = TextView(this).apply { text = "\n[R05 定位] 未订阅" }
        val startLocButton = Button(this).apply {
            text = "R05 开始定位订阅（标准 LocationManager / 非模拟）"
            setOnClickListener { startLocationProbe() }
        }
        val stopLocButton = Button(this).apply {
            text = "R05 停止定位订阅"
            setOnClickListener { stopLocationProbe() }
        }

        // R06 All Sensors (Standard ISensors HAL)
        sensorView = TextView(this).apply { text = "\n[R06 全传感器] 未检测" }
        val startSensorButton = Button(this).apply {
            text = "R06 开始传感器采样（标准 SensorManager）"
            setOnClickListener { startSensorProbe() }
        }
        val stopSensorButton = Button(this).apply {
            text = "R06 停止传感器采样"
            setOnClickListener { stopSensorProbe() }
        }

        // R07 Camera (Standard ICameraProvider HAL)
        cameraView = TextView(this).apply { text = "\n[R07 相机] 未枚举" }
        val checkCamButton = Button(this).apply {
            text = "R07 标准 Camera2 预览 + 拍照测试"
            setOnClickListener { probeCamera() }
        }

        // R08 Microphone & Playback
        audioView = TextView(this).apply { text = "\n[R08 麦克风] 未测试" }
        val recordAudioButton = Button(this).apply {
            text = "R08 录音 3 秒（标准 AudioRecord）"
            setOnClickListener { recordAudioSample() }
        }
        val playAudioButton = Button(this).apply {
            text = "R08 回放录音（AudioTrack）"
            setOnClickListener { playRecordedAudio() }
        }

        refreshRecord()
        refreshEnvAudit()
        refreshSystemHardware()

        listOf(
            infoView,
            writeButton,
            testButton("H.264 视频解码", "VideoDecodeProbe") { resources.decodeAvcSample() },
            testButton("GLES 绘制与像素读回", "GraphicsProbe", ::checkGraphics),
            envView,
            hwSysView,
            refreshEnvButton,
            vibrateButton,
            rootView,
            testRootButton,
            locationView,
            startLocButton,
            stopLocButton,
            sensorView,
            startSensorButton,
            stopSensorButton,
            cameraView,
            checkCamButton,
            audioView,
            recordAudioButton,
            playAudioButton,
        ).forEach { layout.addView(it) }

        val scroll = ScrollView(this).apply {
            // Keep the page-size readout below the overlaid action bar on Android 16.
            fitsSystemWindows = true
            addView(layout)
        }
        setContentView(scroll)
    }

    override fun onDestroy() {
        stopLocationProbe()
        stopSensorProbe()
        super.onDestroy()
    }

    private fun refreshEnvAudit() {
        val fields = listOf(
            "BRAND" to Build.BRAND,
            "MANUFACTURER" to Build.MANUFACTURER,
            "MODEL" to Build.MODEL,
            "DEVICE" to Build.DEVICE,
            "PRODUCT" to Build.PRODUCT,
            "BOARD" to Build.BOARD,
            "HARDWARE" to Build.HARDWARE,
            "TYPE" to Build.TYPE,
            "TAGS" to Build.TAGS,
            "FINGERPRINT" to Build.FINGERPRINT,
        )
        val badTokens = listOf("waydroid", "opendroid", "lineage", "test-keys", "userdebug", "vos-")
        val leaks = mutableListOf<String>()
        for ((k, v) in fields) {
            for (tok in badTokens) {
                if (v.contains(tok, ignoreCase = true)) leaks.add("$k=$v")
            }
        }
        val sm = getSystemService(SensorManager::class.java)
        val allSensors = sm?.getSensorList(Sensor.TYPE_ALL).orEmpty()
        for (s in allSensors) {
            for (tok in listOf("waydroid", "opendroid", "lineage")) {
                if (s.name.contains(tok, ignoreCase = true) || s.vendor.contains(tok, ignoreCase = true)) {
                    leaks.add("SENSOR=${s.name}/${s.vendor}")
                }
            }
        }

        envView.text = buildString {
            appendLine()
            appendLine("[运行环境抽查]")
            appendLine("设备: ${Build.BRAND} ${Build.MODEL} (${Build.DEVICE} / ${Build.BOARD} / ${Build.HARDWARE})")
            appendLine("构建: ${Build.TYPE}/${Build.TAGS} · ${Build.FINGERPRINT}")
            appendLine("时区/语言: ${TimeZone.getDefault().id} / ${Locale.getDefault().toLanguageTag()}")
            appendLine("传感器列表(${allSensors.size}): ${allSensors.take(6).joinToString { "${it.name}(${it.vendor})" }}")
            appendLine(
                if (leaks.isEmpty()) "本次抽查未匹配指定标识（不覆盖完整 ROM）"
                else "抽查匹配到的标识  ${leaks.joinToString()}",
            )
        }
    }

    private fun refreshSystemHardware() {
        val battIntent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pct = if (level >= 0 && scale > 0) (level * 100 / scale) else -1
        val status = battIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val plugged = battIntent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val voltage = battIntent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1) ?: -1
        val tempTenths = battIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1
        val tech = battIntent?.getStringExtra(BatteryManager.EXTRA_TECHNOLOGY) ?: "-"

        val vib = resolveVibrator()
        val hasVib = vib?.hasVibrator() == true
        val hasAmp = vib?.hasAmplitudeControl() == true

        hwSysView.text = buildString {
            appendLine("[电池 & 马达 HAL 体检]")
            appendLine(
                String.format(
                    Locale.ROOT,
                    "Battery(IHealth): %d%% status=%d plugged=%d volt=%dmV temp=%.1f°C tech=%s",
                    pct,
                    status,
                    plugged,
                    voltage,
                    tempTenths / 10.0,
                    tech,
                ),
            )
            appendLine("Vibrator(IVibrator): hasVibrator=$hasVib hasAmplitude=$hasAmp")
        }
    }

    private fun resolveVibrator(): Vibrator? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Vibrator::class.java)
        }
    }

    private fun triggerVibrationProbe() {
        val vib = resolveVibrator()
        if (vib == null || !vib.hasVibrator()) {
            hwSysView.text = "[电池 & 马达 HAL 体检]\nVibrator 不可用"
            return
        }
        runCatching {
            vib.vibrate(VibrationEffect.createOneShot(80L, 180))
            refreshSystemHardware()
            hwSysView.append("已触发 80ms 震动（amp=180）\n")
        }.onFailure { e ->
            hwSysView.append("震动调用异常：${e.message}\n")
        }
    }

    private fun probeContainerRoot() {
        rootView.text = "\n[R04 容器 Root] 正在执行 su -c id（如已开启 Root 开关，请在宿主确认弹窗）…"
        Thread {
            val suPath = listOf("/system/xbin/su", "/system/bin/su").firstOrNull { File(it).exists() }
            if (suPath == null) {
                runOnUiThread {
                    rootView.text = "\n[R04 容器 Root] 未检测到 su（宿主容器 Root 开关关闭，默认隔离）"
                }
                return@Thread
            }
            try {
                val proc = ProcessBuilder(suPath, "-c", "id")
                    .redirectErrorStream(true)
                    .start()
                val out = proc.inputStream.bufferedReader().readText().trim()
                val code = proc.waitFor()
                runOnUiThread {
                    val status = if (code == 0 && out.contains("uid=0")) "已提权（仅容器内）" else "被拒绝（普通功能不受影响）"
                    rootView.text = "\n[R04 容器 Root] $status · exit=$code · $out"
                }
            } catch (e: Exception) {
                runOnUiThread {
                    rootView.text = "\n[R04 容器 Root] 执行失败：${e.message}"
                }
            }
        }.start()
    }

    @SuppressLint("MissingPermission")
    private fun startLocationProbe() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                REQ_LOC,
            )
            locationView.text = "\n[R05 定位] 正在请求容器内定位权限…"
            return
        }
        stopLocationProbe()
        val lm = getSystemService(LocationManager::class.java)
        if (lm == null) {
            locationView.text = "\n[R05 定位] 无 LocationManager"
            return
        }
        locationSubscribeMs = System.currentTimeMillis()
        locationCount = 0
        val listener = LocationListener { loc: Location ->
            if (loc.time > 0L && loc.time < locationSubscribeMs - 1000L) return@LocationListener
            locationCount++
            val isMock = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                loc.isMock
            } else {
                @Suppress("DEPRECATION")
                loc.isFromMockProvider
            }
            val text = String.format(
                Locale.ROOT,
                "\n[R05 定位] #%d provider=%s mock=%s lat=%.6f lon=%.6f acc=%.1fm ts=%d",
                locationCount,
                loc.provider,
                isMock,
                loc.latitude,
                loc.longitude,
                loc.accuracy,
                loc.time,
            )
            runOnUiThread { locationView.text = text }
        }
        var registered = 0
        for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            runCatching {
                if (lm.isProviderEnabled(p)) {
                    lm.requestLocationUpdates(p, 500L, 0f, listener, Looper.getMainLooper())
                    registered++
                }
            }
        }
        locationListener = listener
        locationView.text = if (registered > 0) {
            "\n[R05 定位] 正在定位（等待原生 IGnss 定位，已注册 $registered 个提供器）…"
        } else {
            "\n[R05 定位] 当前无已启用的定位提供器（请确认宿主已开启 R05 定位共享）"
        }
    }

    private fun stopLocationProbe() {
        val lm = getSystemService(LocationManager::class.java)
        locationListener?.let { runCatching { lm?.removeUpdates(it) } }
        locationListener = null
    }

    private fun startSensorProbe() {
        stopSensorProbe()
        val sm = getSystemService(SensorManager::class.java)
        val targets = listOfNotNull(
            sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER),
            sm?.getDefaultSensor(Sensor.TYPE_GYROSCOPE),
            sm?.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD),
            sm?.getDefaultSensor(Sensor.TYPE_LIGHT),
            sm?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR),
        )
        standardSensorCount = 0

        if (sm == null || targets.isEmpty()) {
            sensorView.text = "\n[R06 全传感器] 未枚举到标准传感器（请检查 ISensors HAL）"
            return
        }

        val l = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                standardSensorCount++
                val vals = event.values.take(3).joinToString(", ") { String.format(Locale.ROOT, "%.3f", it) }
                val line = String.format(
                    Locale.ROOT,
                    "\n[R06 标准 SensorManager] #%d %s (%s) ts=%d",
                    standardSensorCount,
                    event.sensor.name,
                    vals,
                    event.timestamp,
                )
                runOnUiThread { sensorView.text = line }
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        for (s in targets) {
            sm.registerListener(l, s, 20_000)
        }
        sensorListener = l
        sensorView.text = "\n[R06 全传感器] 标准 SensorManager 已订阅 ${targets.size} 类传感器（${targets.joinToString { it.name }}）…"
    }

    private fun stopSensorProbe() {
        val sm = getSystemService(SensorManager::class.java)
        sensorListener?.let { runCatching { sm?.unregisterListener(it) } }
        sensorListener = null
    }

    @SuppressLint("MissingPermission")
    private fun probeCamera() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
            cameraView.text = "\n[R07 相机] 正在请求容器内相机权限…"
            return
        }
        val cm = getSystemService(CameraManager::class.java)
        val stdIds = runCatching { cm?.cameraIdList.orEmpty().toList() }.getOrDefault(emptyList())
        if (cm == null || stdIds.isEmpty()) {
            cameraView.text = "\n[R07 相机] 标准 Camera2 数量=0（等待 ICameraProvider HAL 注册）"
            return
        }

        cameraView.text = "\n[R07 标准 Camera2] 枚举到 ${stdIds.size} 个摄像头（$stdIds），正在测试预览 + JPEG 拍照…"
        Thread {
            val report = StringBuilder("\n[R07 标准 Camera2] 镜头数=${stdIds.size} ($stdIds)")
            val ht = HandlerThread("probe-camera2").apply { start() }
            val handler = Handler(ht.looper)
            try {
                for (camId in stdIds.take(2)) {
                    val chars = cm.getCameraCharacteristics(camId)
                    val facing = when (chars.get(CameraCharacteristics.LENS_FACING)) {
                        CameraCharacteristics.LENS_FACING_BACK -> "BACK"
                        CameraCharacteristics.LENS_FACING_FRONT -> "FRONT"
                        else -> "OTHER"
                    }
                    val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f
                    val devRef = AtomicReference<CameraDevice?>(null)
                    val openLatch = CountDownLatch(1)
                    val openErr = AtomicReference<String?>(null)
                    cm.openCamera(
                        camId,
                        object : CameraDevice.StateCallback() {
                            override fun onOpened(camera: CameraDevice) {
                                devRef.set(camera)
                                openLatch.countDown()
                            }

                            override fun onDisconnected(camera: CameraDevice) {
                                camera.close()
                                openErr.set("disconnected")
                                openLatch.countDown()
                            }

                            override fun onError(camera: CameraDevice, error: Int) {
                                camera.close()
                                openErr.set("error=$error")
                                openLatch.countDown()
                            }
                        },
                        handler,
                    )
                    if (!openLatch.await(4, TimeUnit.SECONDS) || devRef.get() == null) {
                        report.append("\n  - cam$camId($facing): 打开失败 ${openErr.get() ?: "timeout"}")
                        continue
                    }
                    val dev = devRef.get()!!
                    val yuvReader = ImageReader.newInstance(640, 480, ImageFormat.YUV_420_888, 3)
                    val jpegReader = ImageReader.newInstance(640, 480, ImageFormat.JPEG, 2)
                    val previewFrames = AtomicInteger(0)
                    val previewLatch = CountDownLatch(2)
                    val jpegBytes = AtomicInteger(0)
                    val jpegLatch = CountDownLatch(1)

                    yuvReader.setOnImageAvailableListener({ r ->
                        val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                        try {
                            previewFrames.incrementAndGet()
                            previewLatch.countDown()
                        } finally {
                            img.close()
                        }
                    }, handler)
                    jpegReader.setOnImageAvailableListener({ r ->
                        val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                        try {
                            jpegBytes.set(img.planes[0].buffer.remaining())
                            jpegLatch.countDown()
                        } finally {
                            img.close()
                        }
                    }, handler)

                    val sessRef = AtomicReference<CameraCaptureSession?>(null)
                    val sessLatch = CountDownLatch(1)
                    val exec = Executor { handler.post(it) }
                    dev.createCaptureSession(
                        SessionConfiguration(
                            SessionConfiguration.SESSION_REGULAR,
                            listOf(OutputConfiguration(yuvReader.surface), OutputConfiguration(jpegReader.surface)),
                            exec,
                            object : CameraCaptureSession.StateCallback() {
                                override fun onConfigured(session: CameraCaptureSession) {
                                    sessRef.set(session)
                                    sessLatch.countDown()
                                }

                                override fun onConfigureFailed(session: CameraCaptureSession) {
                                    sessLatch.countDown()
                                }
                            },
                        ),
                    )
                    if (sessLatch.await(4, TimeUnit.SECONDS) && sessRef.get() != null) {
                        val sess = sessRef.get()!!
                        val prevReq = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            addTarget(yuvReader.surface)
                        }.build()
                        sess.setRepeatingRequest(prevReq, null, handler)
                        previewLatch.await(3, TimeUnit.SECONDS)

                        val stillReq = dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                            addTarget(jpegReader.surface)
                        }.build()
                        sess.capture(stillReq, null, handler)
                        jpegLatch.await(3, TimeUnit.SECONDS)

                        runCatching { sess.stopRepeating() }
                        runCatching { sess.close() }
                    }
                    runCatching { dev.close() }
                    runCatching { yuvReader.close() }
                    runCatching { jpegReader.close() }
                    report.append(
                        String.format(
                            Locale.ROOT,
                            "\n  - cam%s(%s f=%.2fmm): previewFrames=%d jpeg=%dB",
                            camId,
                            facing,
                            focal,
                            previewFrames.get(),
                            jpegBytes.get(),
                        ),
                    )
                }
            } catch (e: Exception) {
                report.append("\n  - 异常：${e.message}")
            } finally {
                ht.quitSafely()
            }
            runOnUiThread { cameraView.text = report.toString() }
        }.start()
    }

    @SuppressLint("MissingPermission")
    private fun recordAudioSample() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_AUDIO)
            audioView.text = "\n[R08 麦克风] 正在请求容器内录音权限…"
            return
        }
        audioView.text = "\n[R08 麦克风] 正在录制 3 秒单声道 16kHz PCM…"
        Thread {
            val sampleRate = 16_000
            val totalSamples = sampleRate * 3
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBuf <= 0) {
                runOnUiThread { audioView.text = "\n[R08 麦克风] 失败：设备不支持 16kHz PCM" }
                return@Thread
            }
            val rec = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2,
            )
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                runOnUiThread { audioView.text = "\n[R08 麦克风] 失败：AudioRecord 初始化失败（权限拒绝或设备忙）" }
                return@Thread
            }
            val pcm = ShortArray(totalSamples)
            var offset = 0
            try {
                rec.startRecording()
                while (offset < totalSamples) {
                    val read = rec.read(pcm, offset, (totalSamples - offset).coerceAtMost(minBuf / 2))
                    if (read <= 0) {
                        runOnUiThread { audioView.text = "\n[R08 麦克风] 录音读取失败（code=$read）" }
                        return@Thread
                    }
                    offset += read
                }
                lastRecordedPcm = pcm
                var sumSq = 0.0
                var peak = 0
                for (s in pcm) {
                    val v = s.toInt()
                    sumSq += v.toDouble() * v.toDouble()
                    val a = kotlin.math.abs(v)
                    if (a > peak) peak = a
                }
                val rms = sqrt(sumSq / pcm.size)
                runOnUiThread {
                    audioView.text = String.format(
                        Locale.ROOT,
                        "\n[R08 麦克风] 录音完成：samples=%d peak=%d rms=%.1f（点击回放复核）",
                        offset,
                        peak,
                        rms,
                    )
                }
            } catch (e: Exception) {
                runOnUiThread { audioView.text = "\n[R08 麦克风] 录音异常：${e.message}" }
            } finally {
                runCatching { rec.stop() }
                runCatching { rec.release() }
            }
        }.start()
    }

    private fun playRecordedAudio() {
        val pcm = lastRecordedPcm
        if (pcm == null) {
            audioView.text = "\n[R08 麦克风] 尚未录制音频，请先点击录音"
            return
        }
        Thread {
            val sampleRate = 16_000
            val bufBytes = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            ).coerceAtLeast(pcm.size * 2)
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(bufBytes)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
            try {
                track.write(pcm, 0, pcm.size)
                track.play()
                Thread.sleep(3200L)
            } finally {
                runCatching { track.stop() }
                runCatching { track.release() }
            }
        }.start()
    }

    companion object {
        private const val REQ_LOC = 101
        private const val REQ_AUDIO = 102
        private const val REQ_CAMERA = 103
    }
}
