package io.opendroid.probe

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.Socket
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt
import org.json.JSONObject

/**
 * Shared native/guest probe APK verifying R03 persistence and R05–R08 hardware channels.
 */
class ProbeActivity : Activity() {
    private lateinit var infoView: TextView
    private lateinit var locationView: TextView
    private lateinit var sensorView: TextView
    private lateinit var cameraView: TextView
    private lateinit var audioView: TextView

    private var locationListener: LocationListener? = null
    private var locationSubscribeMs: Long = 0L
    private var locationCount: Int = 0

    private var sensorListener: SensorEventListener? = null
    private var standardSensorCount: Int = 0

    private val bridgeRunning = AtomicBoolean(false)
    private var bridgeSocket: Socket? = null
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
                appendLine("OpenDroid Probe (R03 + R05–R08 验收探针)")
                appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · ABI: ${Build.SUPPORTED_ABIS.joinToString()}")
                appendLine("UID: ${android.os.Process.myUid()}")
                appendLine("持久化记录: $saved")
            }
        }
        val writeButton = Button(this).apply {
            text = "写入测试记录"
            setOnClickListener {
                recordFile.writeText("saved_at=${System.currentTimeMillis()} uid=${android.os.Process.myUid()}")
                refreshRecord()
            }
        }

        // R05 Location
        locationView = TextView(this).apply { text = "\n[R05 定位] 未订阅" }
        val startLocButton = Button(this).apply {
            text = "R05 开始定位订阅（标准 LocationManager）"
            setOnClickListener { startLocationProbe() }
        }
        val stopLocButton = Button(this).apply {
            text = "R05 停止定位订阅"
            setOnClickListener { stopLocationProbe() }
        }

        // R06 Sensors
        sensorView = TextView(this).apply { text = "\n[R06 运动传感器] 未检测" }
        val startSensorButton = Button(this).apply {
            text = "R06 开始传感器采样（标准 + 硬件桥）"
            setOnClickListener { startSensorProbe() }
        }
        val stopSensorButton = Button(this).apply {
            text = "R06 停止传感器采样"
            setOnClickListener { stopSensorProbe() }
        }

        // R07 Camera
        cameraView = TextView(this).apply { text = "\n[R07 相机] 未枚举" }
        val checkCamButton = Button(this).apply {
            text = "R07 枚举相机并测试拍照（Camera2 / 硬件桥）"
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
        listOf(
            infoView,
            writeButton,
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

        val scroll = ScrollView(this).apply { addView(layout) }
        setContentView(scroll)
    }

    override fun onDestroy() {
        stopLocationProbe()
        stopSensorProbe()
        super.onDestroy()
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
            // PRD §3: only accept samples newer than subscription timestamp
            if (loc.time > 0L && loc.time < locationSubscribeMs - 1000L) return@LocationListener
            locationCount++
            val text = String.format(
                Locale.ROOT,
                "\n[R05 定位] #%d provider=%s lat=%.6f lon=%.6f acc=%.1fm ts=%d",
                locationCount,
                loc.provider,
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
            "\n[R05 定位] 正在定位（等待新位置，已注册 $registered 个提供器）…"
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
        val gyro = sm?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        val accel = sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        standardSensorCount = 0

        if (sm != null && (gyro != null || accel != null)) {
            val l = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) {
                    standardSensorCount++
                    val kind = if (event.sensor.type == Sensor.TYPE_GYROSCOPE) "GYRO(rad/s)" else "ACCEL(m/s^2)"
                    val line = String.format(
                        Locale.ROOT,
                        "\n[R06 标准 SensorManager] #%d %s (%.3f, %.3f, %.3f) ts=%d",
                        standardSensorCount,
                        kind,
                        event.values[0],
                        event.values[1],
                        event.values[2],
                        event.timestamp,
                    )
                    runOnUiThread { sensorView.text = line }
                }

                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
            }
            gyro?.let { sm.registerListener(l, it, 20_000) }
            accel?.let { sm.registerListener(l, it, 20_000) }
            sensorListener = l
            sensorView.text = "\n[R06 运动传感器] 标准 SensorManager 已订阅…"
            return
        }

        // Fallback verification over OpenDroid hardware bridge socket when stock vendor ISensors is a stub
        val descFile = File("/data/local/tmp/opendroid-hw-bridge.json")
        if (!descFile.isFile) {
            sensorView.text = "\n[R06 运动传感器] 容器无标准传感器且未发现 OpenDroid 硬件桥描述文件"
            return
        }
        bridgeRunning.set(true)
        sensorView.text = "\n[R06 硬件桥] 正在连接宿主运动传感器桥（50 Hz）…"
        Thread {
            var localSocket: Socket? = null
            try {
                val desc = JSONObject(descFile.readText())
                val host = desc.getString("host")
                val port = desc.getInt("port")
                val runId = desc.getString("runId")
                val sock = Socket(host, port)
                localSocket = sock
                bridgeSocket = sock
                sock.use { s ->
                    val writer = BufferedWriter(OutputStreamWriter(s.getOutputStream(), Charsets.UTF_8))
                    val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))

                    val openJson = JSONObject()
                        .put("version", 1)
                        .put("type", "OPEN")
                        .put("runId", runId)
                        .put("channel", "MOTION_SENSORS")
                        .put("requestedRateHz", 50)
                    writer.write(openJson.toString())
                    writer.newLine()
                    writer.flush()

                    var count = 0
                    while (bridgeRunning.get() && bridgeSocket === s) {
                        val line = reader.readLine() ?: break
                        val msg = JSONObject(line)
                        val type = msg.optString("type")
                        if (type == "ACK" && !msg.optBoolean("ok", false)) {
                            val reason = msg.optString("message", "被拒绝")
                            val code = msg.optString("errorCode", "DENIED")
                            runOnUiThread { sensorView.text = "\n[R06 硬件桥] 拒绝 [$code]：$reason" }
                            break
                        }
                        if (type == "MOTION") {
                            count++
                            val m = msg.optJSONObject("motion") ?: continue
                            val seq = msg.optLong("sequence")
                            val text = String.format(
                                Locale.ROOT,
                                "\n[R06 硬件桥] seq=%d #%d %s (%.3f, %.3f, %.3f) %s ts=%d",
                                seq,
                                count,
                                m.optString("sensor"),
                                m.optDouble("x"),
                                m.optDouble("y"),
                                m.optDouble("z"),
                                m.optString("unit"),
                                m.optLong("timestampNs"),
                            )
                            runOnUiThread { sensorView.text = text }
                        }
                    }
                }
            } catch (e: Exception) {
                if (bridgeRunning.get() && bridgeSocket === localSocket) {
                    runOnUiThread { sensorView.text = "\n[R06 硬件桥] 连接中断：${e.message}" }
                }
            } finally {
                if (localSocket != null && bridgeSocket === localSocket) {
                    bridgeSocket = null
                }
            }
        }.start()
    }

    private fun stopSensorProbe() {
        val sm = getSystemService(SensorManager::class.java)
        sensorListener?.let { runCatching { sm?.unregisterListener(it) } }
        sensorListener = null
        bridgeRunning.set(false)
        runCatching { bridgeSocket?.close() }
        bridgeSocket = null
    }

    private fun probeCamera() {
        val cm = getSystemService(CameraManager::class.java)
        val stdIds = runCatching { cm?.cameraIdList.orEmpty().toList() }.getOrDefault(emptyList())
        val descFile = File("/data/local/tmp/opendroid-hw-bridge.json")
        if (!descFile.isFile) {
            cameraView.text = "\n[R07 相机] 标准 Camera2 数量=${stdIds.size}（$stdIds）；未发现硬件桥"
            return
        }
        cameraView.text = "\n[R07 相机] 标准 Camera2 数量=${stdIds.size}，正在查询宿主相机桥能力…"
        Thread {
            try {
                val desc = JSONObject(descFile.readText())
                Socket(desc.getString("host"), desc.getInt("port")).use { sock ->
                    sock.soTimeout = 5000
                    val writer = BufferedWriter(OutputStreamWriter(sock.getOutputStream(), Charsets.UTF_8))
                    val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
                    val runId = desc.getString("runId")
                    writer.write(
                        JSONObject().put("version", 1).put("type", "CAMERA_CAPS").put("runId", runId).toString(),
                    )
                    writer.newLine()
                    writer.flush()
                    val capsMsg = JSONObject(reader.readLine() ?: "{}")
                    val caps = capsMsg.optJSONArray("cameraCaps")
                    val summary = buildString {
                        append("\n[R07 相机] 标准 Camera2=${stdIds.size}；宿主桥枚举镜头=${caps?.length() ?: 0}")
                        if (caps != null) {
                            for (i in 0 until caps.length()) {
                                val c = caps.getJSONObject(i)
                                append("\n  - id=${c.optString("cameraId")} ${c.optString("facing")} ${c.optInt("previewWidth")}x${c.optInt("previewHeight")}")
                            }
                        }
                    }
                    runOnUiThread { cameraView.text = summary }
                }
            } catch (e: Exception) {
                runOnUiThread { cameraView.text = "\n[R07 相机] 标准 Camera2=${stdIds.size}；桥查询失败：${e.message}" }
            }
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
    }
}
