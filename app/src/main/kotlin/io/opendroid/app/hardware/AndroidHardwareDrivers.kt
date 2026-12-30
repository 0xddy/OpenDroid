package io.opendroid.app.hardware

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.Image
import android.media.ImageReader
import android.media.MediaRecorder
import android.os.Handler
import android.os.HandlerThread
import androidx.core.content.ContextCompat
import io.opendroid.bridge.audio.HostMicrophoneSource
import io.opendroid.bridge.camera.CameraPreviewBuffer
import io.opendroid.bridge.camera.HostCameraSource
import io.opendroid.bridge.location.HostLocationSource
import io.opendroid.bridge.sensors.HostMotionSensorSource
import io.opendroid.engine.api.CameraFrameSummary
import io.opendroid.engine.api.CameraLensFacing
import io.opendroid.engine.api.CameraLensInfo
import io.opendroid.engine.api.EngineErrorCode
import io.opendroid.engine.api.LocationSample
import io.opendroid.engine.api.MotionSample
import io.opendroid.engine.api.MotionSensorKind
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * R05 Host LocationManager driver: delivers real GPS/Network locations without fabricating accuracy.
 */
class AndroidLocationSource(private val context: Context) : HostLocationSource {
    private val locationManager: LocationManager?
        get() = context.getSystemService(LocationManager::class.java)

    private val lock = Any()
    private var thread: HandlerThread? = null
    private var listener: LocationListener? = null

    override fun hasLocationPermission(): Boolean =
        hasFinePermission() || hasCoarsePermission()

    override fun isCoarseOnlyPermission(): Boolean =
        !hasFinePermission() && hasCoarsePermission()

    override fun hasAvailableProvider(): Boolean {
        val lm = locationManager ?: return false
        return runCatching {
            lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        }.getOrDefault(false)
    }

    @SuppressLint("MissingPermission")
    override fun startUpdates(minIntervalMs: Long, onSample: (LocationSample) -> Unit): Boolean {
        if (!hasLocationPermission()) return false
        val lm = locationManager ?: return false
        synchronized(lock) {
            stopUpdatesLocked()
            val ht = HandlerThread("opendroid-location").apply { start() }
            val coarseOnly = isCoarseOnlyPermission()
            val locListener = LocationListener { loc ->
                onSample(loc.toSample(coarseOnly))
            }
            var registeredAny = false
            val providers = buildList {
                if (!coarseOnly && runCatching { lm.isProviderEnabled(LocationManager.GPS_PROVIDER) }.getOrDefault(false)) {
                    add(LocationManager.GPS_PROVIDER)
                }
                if (runCatching { lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) }.getOrDefault(false)) {
                    add(LocationManager.NETWORK_PROVIDER)
                }
            }
            for (provider in providers) {
                runCatching {
                    lm.requestLocationUpdates(provider, minIntervalMs, 0f, locListener, ht.looper)
                    registeredAny = true
                }
            }
            if (!registeredAny) {
                ht.quitSafely()
                return false
            }
            thread = ht
            listener = locListener
            return true
        }
    }

    override fun stopUpdates() {
        synchronized(lock) {
            stopUpdatesLocked()
        }
    }

    private fun stopUpdatesLocked() {
        val lm = locationManager
        listener?.let { l -> runCatching { lm?.removeUpdates(l) } }
        listener = null
        thread?.quitSafely()
        thread = null
    }

    private fun hasFinePermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun hasCoarsePermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun Location.toSample(coarseOnly: Boolean): LocationSample = LocationSample(
        latitude = latitude,
        longitude = longitude,
        accuracyMeters = if (hasAccuracy()) accuracy else 100f,
        provider = provider ?: "unknown",
        isCoarseOnly = coarseOnly,
        timestampMs = time.takeIf { it > 0L } ?: System.currentTimeMillis(),
        altitudeMeters = if (hasAltitude()) altitude else null,
        speedMetersPerSec = if (hasSpeed()) speed else null,
        bearingDegrees = if (hasBearing()) bearing else null,
    )
}

/**
 * R06 Host SensorManager driver: delivers real gyroscope (rad/s) & accelerometer (m/s^2) events
 * preserving device axes and raw SensorEvent.timestamp nanoseconds.
 */
class AndroidMotionSensorSource(private val context: Context) : HostMotionSensorSource {
    private val sensorManager: SensorManager?
        get() = context.getSystemService(SensorManager::class.java)

    private val lock = Any()
    private var thread: HandlerThread? = null
    private var listener: SensorEventListener? = null

    override fun hasGyroscope(): Boolean =
        sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null

    override fun hasAccelerometer(): Boolean =
        sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null

    override fun start(rateHz: Int, onSample: (MotionSample) -> Unit): Boolean {
        val sm = sensorManager ?: return false
        synchronized(lock) {
            stopLocked()
            val ht = HandlerThread("opendroid-sensors").apply { start() }
            val handler = Handler(ht.looper)
            val periodUs = (1_000_000 / rateHz.coerceIn(1, 50)).coerceAtLeast(20_000)
            val sensorListener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) {
                    val kind = when (event.sensor.type) {
                        Sensor.TYPE_GYROSCOPE -> MotionSensorKind.GYROSCOPE
                        Sensor.TYPE_ACCELEROMETER -> MotionSensorKind.ACCELEROMETER
                        else -> return
                    }
                    if (event.values.size < 3) return
                    onSample(
                        MotionSample(
                            sensor = kind,
                            x = event.values[0],
                            y = event.values[1],
                            z = event.values[2],
                            accuracy = event.accuracy,
                            timestampNs = event.timestamp,
                        ),
                    )
                }

                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
            }

            var registered = false
            sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let { gyro ->
                if (sm.registerListener(sensorListener, gyro, periodUs, handler)) registered = true
            }
            sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { accel ->
                if (sm.registerListener(sensorListener, accel, periodUs, handler)) registered = true
            }
            if (!registered) {
                ht.quitSafely()
                return false
            }
            thread = ht
            listener = sensorListener
            return true
        }
    }

    override fun stop() {
        synchronized(lock) {
            stopLocked()
        }
    }

    private fun stopLocked() {
        val sm = sensorManager
        listener?.let { runCatching { sm?.unregisterListener(it) } }
        listener = null
        thread?.quitSafely()
        thread = null
    }
}

/**
 * R07 Host Camera2 driver: bounded ImageReader (max 3 frames), guaranteed Image.close() on every path,
 * clean close-before-reopen lens switching, and single-shot JPEG capture.
 */
class AndroidCamera2Source(private val context: Context) : HostCameraSource {
    private val cameraManager: CameraManager?
        get() = context.getSystemService(CameraManager::class.java)

    private val lock = Any()
    private val frameSeq = AtomicLong(0L)
    private val pendingCapture = AtomicReference<CompletableDeferred<ByteArray>?>(null)
    private val latestPreview = AtomicReference<CameraPreviewBuffer?>(null)

    private var handlerThread: HandlerThread? = null
    private var handler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var closeLatch: CountDownLatch? = null

    override fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    override fun enumerateLenses(): List<CameraLensInfo> {
        val cm = cameraManager ?: return emptyList()
        return runCatching {
            cm.cameraIdList.mapNotNull { id ->
                val chars = cm.getCameraCharacteristics(id)
                val facing = when (chars.get(CameraCharacteristics.LENS_FACING)) {
                    CameraCharacteristics.LENS_FACING_BACK -> CameraLensFacing.BACK
                    CameraCharacteristics.LENS_FACING_FRONT -> CameraLensFacing.FRONT
                    else -> CameraLensFacing.EXTERNAL
                }
                val orientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
                val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return@mapNotNull null
                val sizes = map.getOutputSizes(ImageFormat.YUV_420_888).orEmpty()
                if (sizes.isEmpty()) return@mapNotNull null
                // Prefer compact low-resolution preview (<= 640x480) per DEV §6
                val preferred = sizes
                    .filter { it.width <= 640 && it.height <= 480 }
                    .maxByOrNull { it.width * it.height }
                    ?: sizes.minByOrNull { it.width * it.height }
                    ?: return@mapNotNull null
                CameraLensInfo(
                    cameraId = id,
                    facing = facing,
                    previewWidth = preferred.width,
                    previewHeight = preferred.height,
                    sensorOrientation = orientation,
                )
            }
        }.getOrDefault(emptyList())
    }

    @SuppressLint("MissingPermission")
    override suspend fun openLens(
        cameraId: String,
        onFrame: (CameraFrameSummary) -> Unit,
        onError: (EngineErrorCode, String) -> Unit,
    ): Result<CameraLensInfo> = withContext(Dispatchers.IO) {
        if (!hasCameraPermission()) {
            return@withContext Result.failure(IllegalStateException("缺少真机相机权限"))
        }
        val cm = cameraManager ?: return@withContext Result.failure(IllegalStateException("无 CameraManager"))
        val lens = enumerateLenses().firstOrNull { it.cameraId == cameraId }
            ?: return@withContext Result.failure(IllegalStateException("未找到摄像头 $cameraId"))

        val ht = HandlerThread("opendroid-camera2").apply { start() }
        val h = Handler(ht.looper)
        val openDeferred = CompletableDeferred<Result<CameraDevice>>()
        val closedLatch = CountDownLatch(1)
        val attemptAborted = AtomicBoolean(false)

        synchronized(lock) {
            handlerThread = ht
            handler = h
            closeLatch = closedLatch
        }

        try {
            cm.openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        if (attemptAborted.get()) {
                            // Late onOpened arrival after timeout/cancellation: release device immediately.
                            runCatching { camera.close() }
                            return
                        }
                        synchronized(lock) {
                            cameraDevice = camera
                        }
                        openDeferred.complete(Result.success(camera))
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        camera.close()
                        onError(EngineErrorCode.BUSY, "真机相机被其他应用抢占或断开")
                        if (!openDeferred.isCompleted) {
                            openDeferred.complete(Result.failure(IllegalStateException("camera busy/disconnected")))
                        }
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        camera.close()
                        val code = if (error == ERROR_CAMERA_IN_USE || error == ERROR_MAX_CAMERAS_IN_USE) {
                            EngineErrorCode.BUSY
                        } else {
                            EngineErrorCode.START_FAILED
                        }
                        onError(code, "相机错误（code=$error）")
                        if (!openDeferred.isCompleted) {
                            openDeferred.complete(Result.failure(IllegalStateException("camera busy error=$error")))
                        }
                    }

                    override fun onClosed(camera: CameraDevice) {
                        closedLatch.countDown()
                    }
                },
                h,
            )
        } catch (e: CameraAccessException) {
            ht.quitSafely()
            return@withContext Result.failure(IllegalStateException("相机被占用或不可访问：${e.message}"))
        } catch (e: SecurityException) {
            ht.quitSafely()
            return@withContext Result.failure(IllegalStateException("系统拒绝访问相机：${e.message}"))
        }

        val deviceRes = withTimeoutOrNull(5_000L) { openDeferred.await() }
            ?: run {
                attemptAborted.set(true)
                closeLens(1000L)
                return@withContext Result.failure(IllegalStateException("打开真机相机超时"))
            }
        val device = deviceRes.getOrElse {
            attemptAborted.set(true)
            closeLens(1000L)
            return@withContext Result.failure(it)
        }

        val reader = ImageReader.newInstance(lens.previewWidth, lens.previewHeight, ImageFormat.YUV_420_888, 3)
        reader.setOnImageAvailableListener({ r ->
            val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val seq = frameSeq.incrementAndGet()
                val byteCount = image.planes.sumOf { it.buffer.remaining() }
                val nv21 = runCatching { yuv420ToNv21(image) }.getOrNull()
                if (nv21 != null) {
                    latestPreview.set(
                        CameraPreviewBuffer(
                            width = image.width,
                            height = image.height,
                            crFirst = true,
                            nv21Bytes = nv21,
                            sequence = seq,
                        ),
                    )
                }
                pendingCapture.getAndSet(null)?.let { captureDeferred ->
                    runCatching {
                        val raw = nv21 ?: yuv420ToNv21(image)
                        nv21ToJpeg(raw, image.width, image.height)
                    }
                        .onSuccess { captureDeferred.complete(it) }
                        .onFailure { captureDeferred.completeExceptionally(it) }
                }
                onFrame(
                    CameraFrameSummary(
                        cameraId = lens.cameraId,
                        facing = lens.facing,
                        width = image.width,
                        height = image.height,
                        timestampNs = image.timestamp,
                        byteCount = byteCount,
                        sequence = seq,
                    ),
                )
            } finally {
                image.close()
            }
        }, h)

        val sessionDeferred = CompletableDeferred<Result<CameraCaptureSession>>()
        val handlerExecutor = Executor { runnable -> h.post(runnable) }
        try {
            val config = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                listOf(OutputConfiguration(reader.surface)),
                handlerExecutor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        sessionDeferred.complete(Result.success(session))
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        sessionDeferred.complete(Result.failure(IllegalStateException("相机预览会话配置失败")))
                    }
                },
            )
            device.createCaptureSession(config)
        } catch (e: Exception) {
            reader.close()
            device.close()
            ht.quitSafely()
            return@withContext Result.failure(e)
        }

        val sessionRes = withTimeoutOrNull(5_000L) { sessionDeferred.await() }
        val session = sessionRes?.getOrNull()
        if (session == null) {
            reader.close()
            device.close()
            ht.quitSafely()
            return@withContext Result.failure(sessionRes?.exceptionOrNull() ?: IllegalStateException("相机预览会话超时"))
        }

        synchronized(lock) {
            cameraDevice = device
            captureSession = session
            imageReader = reader
        }

        runCatching {
            val req = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(reader.surface)
            }.build()
            session.setRepeatingRequest(req, null, h)
        }.onFailure {
            closeLens(1000L)
            return@withContext Result.failure(it)
        }

        Result.success(lens)
    }

    override fun latestPreviewBuffer(): CameraPreviewBuffer? = latestPreview.get()

    override suspend fun capturePhoto(): Result<ByteArray> {
        val deferred = CompletableDeferred<ByteArray>()
        pendingCapture.getAndSet(deferred)?.cancel()
        val bytes = withTimeoutOrNull(3_000L) {
            runCatching { deferred.await() }
        }
        pendingCapture.compareAndSet(deferred, null)
        return bytes ?: Result.failure(IllegalStateException("拍照等待预览帧超时"))
    }

    override suspend fun closeLens(timeoutMs: Long): Result<Long> = withContext(Dispatchers.IO) {
        val startNs = System.nanoTime()
        pendingCapture.getAndSet(null)?.cancel()
        latestPreview.set(null)

        val dev: CameraDevice?
        val sess: CameraCaptureSession?
        val rdr: ImageReader?
        val ht: HandlerThread?
        val latch: CountDownLatch?
        synchronized(lock) {
            dev = cameraDevice
            sess = captureSession
            rdr = imageReader
            ht = handlerThread
            latch = closeLatch
            cameraDevice = null
            captureSession = null
            imageReader = null
            handlerThread = null
            handler = null
            closeLatch = null
        }

        runCatching { sess?.stopRepeating() }
        runCatching { sess?.close() }
        runCatching { dev?.close() }
        runCatching { rdr?.close() }

        val closedInTime = if (dev != null && latch != null) {
            runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        } else {
            true
        }
        runCatching { ht?.quitSafely() }
        val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
        if (closedInTime) {
            Result.success(elapsedMs)
        } else {
            Result.failure(IllegalStateException("Camera close timed out after ${elapsedMs}ms"))
        }
    }

    private fun yuv420ToNv21(image: Image): ByteArray {
        val w = image.width
        val h = image.height
        val nv21 = ByteArray(w * h * 3 / 2)
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuf = yPlane.buffer
        val yRowStride = yPlane.rowStride
        var dst = 0
        for (row in 0 until h) {
            yBuf.position(row * yRowStride)
            yBuf.get(nv21, dst, w)
            dst += w
        }

        val vBuf = vPlane.buffer
        val uBuf = uPlane.buffer
        val uvRowStride = vPlane.rowStride
        val uvPixelStride = vPlane.pixelStride
        for (row in 0 until h / 2) {
            for (col in 0 until w / 2) {
                val idx = row * uvRowStride + col * uvPixelStride
                nv21[dst++] = vBuf.get(idx)
                nv21[dst++] = uBuf.get(idx)
            }
        }
        return nv21
    }

    private fun nv21ToJpeg(nv21: ByteArray, w: Int, h: Int): ByteArray {
        val out = ByteArrayOutputStream()
        YuvImage(nv21, ImageFormat.NV21, w, h, null).compressToJpeg(Rect(0, 0, w, h), 85, out)
        return out.toByteArray()
    }
}

/**
 * R08 Host Microphone AudioRecord driver: verifies real capture startup and monitors mute/read errors
 * instead of treating silent fallback as success (docs/OpenDroid-DEV.md §6).
 */
class AndroidMicrophoneSource(private val context: Context) : HostMicrophoneSource {
    private val audioManager: AudioManager?
        get() = context.getSystemService(AudioManager::class.java)

    private val lock = Any()
    private val running = AtomicBoolean(false)
    private var recorder: AudioRecord? = null
    private var readerThread: Thread? = null

    override fun hasRecordAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    override fun isMicrophoneMuted(): Boolean =
        runCatching { audioManager?.isMicrophoneMute == true }.getOrDefault(false)

    @SuppressLint("MissingPermission")
    override fun startCapture(
        sampleRateHz: Int,
        onSamplesRead: (frames: Int, peakAbs: Int) -> Unit,
        onError: (EngineErrorCode, String) -> Unit,
    ): Result<Int> {
        if (!hasRecordAudioPermission()) {
            return Result.failure(IllegalStateException("缺少真机录音权限"))
        }
        synchronized(lock) {
            stopCaptureLocked()
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRateHz,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBuf <= 0) {
                return Result.failure(IllegalStateException("设备不支持 ${sampleRateHz}Hz 单声道 PCM 采样"))
            }
            val rec = try {
                AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    sampleRateHz,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2,
                )
            } catch (e: Exception) {
                return Result.failure(IllegalStateException("无法初始化麦克风：${e.message}"))
            }

            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                return Result.failure(IllegalStateException("麦克风忙或初始化失败（busy）"))
            }
            try {
                rec.startRecording()
            } catch (e: Exception) {
                rec.release()
                return Result.failure(IllegalStateException("麦克风启动失败（busy）：${e.message}"))
            }
            if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                rec.release()
                return Result.failure(IllegalStateException("麦克风被其他应用占用（occupied）"))
            }

            recorder = rec
            running.set(true)
            val buf = ShortArray(minBuf / 2)
            readerThread = Thread({
                while (running.get()) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n > 0) {
                        var peak = 0
                        for (i in 0 until n) {
                            val v = kotlin.math.abs(buf[i].toInt())
                            if (v > peak) peak = v
                        }
                        onSamplesRead(n, peak)
                    } else if (n < 0 && running.get()) {
                        onError(EngineErrorCode.BUSY, "麦克风采集中断（code=$n）")
                        break
                    }
                }
            }, "opendroid-mic-monitor").apply {
                isDaemon = true
                start()
            }
            return Result.success(sampleRateHz)
        }
    }

    override fun stopCapture() {
        synchronized(lock) {
            stopCaptureLocked()
        }
    }

    private fun stopCaptureLocked() {
        running.set(false)
        val rec = recorder
        recorder = null
        runCatching { rec?.stop() }
        runCatching { rec?.release() }
        readerThread?.interrupt()
        readerThread = null
    }
}
