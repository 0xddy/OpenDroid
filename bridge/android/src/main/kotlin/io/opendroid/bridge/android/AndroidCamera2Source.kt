package io.opendroid.bridge.android

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import androidx.core.content.ContextCompat
import io.opendroid.bridge.camera.CameraPreviewBuffer
import io.opendroid.bridge.camera.HostCameraSource
import io.opendroid.engine.api.CameraFrameSummary
import io.opendroid.engine.api.CameraLensFacing
import io.opendroid.engine.api.CameraLensInfo
import io.opendroid.engine.api.EngineErrorCode
import java.io.ByteArrayOutputStream
import io.opendroid.engine.api.CompletionRuntime
import java.util.concurrent.Executor
import kotlinx.coroutines.NonCancellable
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * R07 Host Camera2 driver: bounded ImageReader (max 3 frames), cancellation-safe local resource
 * ownership during open/configure, handler-serialized ImageReader teardown, guaranteed Image.close(),
 * and JPEG capture honoring requested quality and rotation orientation.
 */
class AndroidCamera2Source(private val context: Context, private val completions: CompletionRuntime) : HostCameraSource {
    private data class PendingPhotoRequest(
        val deferred: CompletableDeferred<ByteArray>,
        val quality: Int,
        val orientationDeg: Int,
    )

    private val cameraManager: CameraManager?
        get() = context.getSystemService(CameraManager::class.java)

    private val lock = Any()
    private val generation = AtomicLong(0L)
    private val frameSeq = AtomicLong(0L)
    private val pendingCapture = AtomicReference<PendingPhotoRequest?>(null)
    private val latestPreview = AtomicReference<CameraPreviewBuffer?>(null)

    private var handlerThread: HandlerThread? = null
    private var handler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var closeSignal: CompletableDeferred<Unit>? = null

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
                val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                    ?.firstOrNull()?.takeIf { it > 0.5f } ?: if (facing == CameraLensFacing.FRONT) 2.8f else 4.2f
                val phys = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                val activeRect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                val extras = sizes
                    .filter { it.width in 160..1280 && it.height in 120..960 && (it.width != preferred.width || it.height != preferred.height) }
                    .sortedByDescending { it.width * it.height }
                    .take(3)
                    .map { "${it.width}x${it.height}" }
                CameraLensInfo(
                    cameraId = id,
                    facing = facing,
                    previewWidth = preferred.width,
                    previewHeight = preferred.height,
                    sensorOrientation = orientation,
                    focalLengthMm = focal,
                    sensorSizeW = phys?.width?.takeIf { it > 0.5f } ?: 4.8f,
                    sensorSizeH = phys?.height?.takeIf { it > 0.5f } ?: 3.6f,
                    pixelArrayW = activeRect?.width()?.takeIf { it > 0 } ?: preferred.width,
                    pixelArrayH = activeRect?.height()?.takeIf { it > 0 } ?: preferred.height,
                    flashAvailable = hasFlash,
                    extraPreviewSizes = extras,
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

        // Own every resource locally until repeating preview succeeds so cancellation/failure never leaks.
        val gen = generation.incrementAndGet()
        val ht = HandlerThread("opendroid-camera2").apply { start() }
        val h = Handler(ht.looper)
        val openDeferred = CompletableDeferred<Result<CameraDevice>>()
        val closedSignal = CompletableDeferred<Unit>()
        val attemptAborted = AtomicBoolean(false)

        var localDevice: CameraDevice? = null
        var localSession: CameraCaptureSession? = null
        var localReader: ImageReader? = null
        var committed = false

        try {
            try {
                cm.openCamera(
                    cameraId,
                    object : CameraDevice.StateCallback() {
                        override fun onOpened(camera: CameraDevice) {
                            if (attemptAborted.get() || generation.get() != gen) {
                                runCatching { camera.close() }
                                return
                            }
                            localDevice = camera
                            openDeferred.complete(Result.success(camera))
                        }

                        override fun onDisconnected(camera: CameraDevice) {
                            runCatching { camera.close() }
                            if (!openDeferred.isCompleted) {
                                openDeferred.complete(Result.failure(IllegalStateException("camera busy/disconnected")))
                            }
                            if (!attemptAborted.get() && generation.get() == gen) {
                                onError(EngineErrorCode.BUSY, "真机相机被其他应用抢占或断开")
                            }
                        }

                        override fun onError(camera: CameraDevice, error: Int) {
                            runCatching { camera.close() }
                            val code = if (error == ERROR_CAMERA_IN_USE || error == ERROR_MAX_CAMERAS_IN_USE) {
                                EngineErrorCode.BUSY
                            } else {
                                EngineErrorCode.START_FAILED
                            }
                            if (!openDeferred.isCompleted) {
                                openDeferred.complete(Result.failure(IllegalStateException("camera busy error=$error")))
                            }
                            if (!attemptAborted.get() && generation.get() == gen) {
                                onError(code, "相机错误（code=$error）")
                            }
                        }

                        override fun onClosed(camera: CameraDevice) {
                            closedSignal.complete(Unit)
                        }
                    },
                    h,
                )
            } catch (e: CameraAccessException) {
                return@withContext Result.failure(IllegalStateException("相机被占用或不可访问：${e.message}"))
            } catch (e: SecurityException) {
                return@withContext Result.failure(IllegalStateException("系统拒绝访问相机：${e.message}"))
            }

            val deviceRes = withTimeoutOrNull(5_000L) { openDeferred.await() }
                ?: return@withContext Result.failure(IllegalStateException("打开真机相机超时"))
            val device = deviceRes.getOrElse { return@withContext Result.failure(it) }
            localDevice = device

            val reader = ImageReader.newInstance(lens.previewWidth, lens.previewHeight, ImageFormat.YUV_420_888, 3)
            localReader = reader
            reader.setOnImageAvailableListener({ r ->
                if (attemptAborted.get() || generation.get() != gen) return@setOnImageAvailableListener
                val image = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
                try {
                    if (attemptAborted.get() || generation.get() != gen) return@setOnImageAvailableListener
                    val seq = frameSeq.incrementAndGet()
                    val width = image.width
                    val height = image.height
                    val tsNs = image.timestamp
                    val byteCount = image.planes.sumOf { it.buffer.remaining() }
                    val nv21 = yuv420ToNv21(image)
                    if (attemptAborted.get() || generation.get() != gen) return@setOnImageAvailableListener

                    latestPreview.set(
                        CameraPreviewBuffer(
                            width = width,
                            height = height,
                            crFirst = true,
                            nv21Bytes = nv21,
                            sequence = seq,
                        ),
                    )
                    pendingCapture.getAndSet(null)?.let { req ->
                        runCatching {
                            nv21ToJpeg(nv21, width, height, req.quality, req.orientationDeg)
                        }
                            .onSuccess { req.deferred.complete(it) }
                            .onFailure { req.deferred.completeExceptionally(it) }
                    }
                    onFrame(
                        CameraFrameSummary(
                            cameraId = lens.cameraId,
                            facing = lens.facing,
                            width = width,
                            height = height,
                            timestampNs = tsNs,
                            byteCount = byteCount,
                            sequence = seq,
                        ),
                    )
                } catch (_: Exception) {
                    // Ignore transient closed-image errors during teardown.
                } finally {
                    runCatching { image.close() }
                }
            }, h)

            val sessionDeferred = CompletableDeferred<Result<CameraCaptureSession>>()
            val handlerExecutor = Executor { runnable -> h.post(runnable) }
            val config = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                listOf(OutputConfiguration(reader.surface)),
                handlerExecutor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (attemptAborted.get() || generation.get() != gen) {
                            runCatching { session.close() }
                            return
                        }
                        localSession = session
                        sessionDeferred.complete(Result.success(session))
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        sessionDeferred.complete(Result.failure(IllegalStateException("相机预览会话配置失败")))
                    }
                },
            )
            device.createCaptureSession(config)

            val sessionRes = withTimeoutOrNull(5_000L) { sessionDeferred.await() }
            val session = sessionRes?.getOrNull()
                ?: return@withContext Result.failure(
                    sessionRes?.exceptionOrNull() ?: IllegalStateException("相机预览会话超时"),
                )
            localSession = session

            val req = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(reader.surface)
            }.build()
            session.setRepeatingRequest(req, null, h)

            synchronized(lock) {
                if (attemptAborted.get() || generation.get() != gen) {
                    return@withContext Result.failure(IllegalStateException("相机打开已被取消"))
                }
                cameraDevice = device
                captureSession = session
                imageReader = reader
                handlerThread = ht
                handler = h
                closeSignal = closedSignal
                committed = true
            }
            Result.success(lens)
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            if (!committed) withContext(NonCancellable) {
                attemptAborted.set(true)
                generation.incrementAndGet()
                pendingCapture.getAndSet(null)?.deferred?.cancel()
                runCatching { localSession?.stopRepeating() }
                runCatching { localSession?.close() }
                runCatching { localDevice?.close() }
                try {
                    closeImageReaderSafely(localReader, h, ht, timeoutMs = 500L)
                    latestPreview.set(null)
                    if (localDevice != null && Thread.currentThread() !== ht) {
                        withTimeoutOrNull(1000L) { completions.awaitSignal(closedSignal) }
                    }
                } finally {
                    runCatching { ht.quitSafely() }
                }
            }
        }
    }

    override fun latestPreviewBuffer(): CameraPreviewBuffer? = latestPreview.get()

    override suspend fun capturePhoto(quality: Int, orientationDeg: Int): Result<ByteArray> {
        val deferred = CompletableDeferred<ByteArray>()
        val req = PendingPhotoRequest(
            deferred = deferred,
            quality = quality.coerceIn(50, 100),
            orientationDeg = ((orientationDeg % 360) + 360) % 360,
        )
        pendingCapture.getAndSet(req)?.deferred?.cancel()
        val bytes = withTimeoutOrNull(3_000L) {
            runCatching { deferred.await() }
        }
        pendingCapture.compareAndSet(req, null)
        return bytes ?: Result.failure(IllegalStateException("拍照等待预览帧超时"))
    }

    override suspend fun closeLens(timeoutMs: Long): Result<Long> = withContext(Dispatchers.IO + NonCancellable) {
        val startNs = System.nanoTime()
        // Invalidate active capture generation first so queued/in-flight callbacks immediately stop publishing.
        generation.incrementAndGet()
        pendingCapture.getAndSet(null)?.deferred?.cancel()

        val dev: CameraDevice?
        val sess: CameraCaptureSession?
        val rdr: ImageReader?
        val h: Handler?
        val ht: HandlerThread?
        val signal: CompletableDeferred<Unit>?
        synchronized(lock) {
            dev = cameraDevice
            sess = captureSession
            rdr = imageReader
            h = handler
            ht = handlerThread
            signal = closeSignal
            cameraDevice = null
            captureSession = null
            imageReader = null
            handlerThread = null
            handler = null
            closeSignal = null
        }

        runCatching { sess?.stopRepeating() }
        runCatching { sess?.close() }
        runCatching { dev?.close() }
        // Serialize ImageReader listener detachment & close on the camera handler thread so an
        // in-progress onImageAvailable callback finishes accessing Image planes before close().
        val closedInTime = try {
            closeImageReaderSafely(rdr, h, ht, timeoutMs = minOf(timeoutMs, 500L))
            latestPreview.set(null)

            if (dev != null && signal != null && Thread.currentThread() !== ht) {
                withTimeoutOrNull(timeoutMs) { completions.awaitSignal(signal); true } ?: false
            } else {
                true
            }
        } finally {
            runCatching { ht?.quitSafely() }
        }
        val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
        if (closedInTime) {
            Result.success(elapsedMs)
        } else {
            Result.failure(IllegalStateException("Camera close timed out after ${elapsedMs}ms"))
        }
    }

    private suspend fun closeImageReaderSafely(
        reader: ImageReader?,
        h: Handler?,
        ht: HandlerThread?,
        timeoutMs: Long,
    ) {
        if (reader == null) return
        if (h != null && ht != null && ht.isAlive && Thread.currentThread() !== ht) {
            val done = CompletableDeferred<Unit>()
            val posted = h.post {
                try {
                    runCatching { reader.setOnImageAvailableListener(null, null) }
                    runCatching { reader.close() }
                } finally {
                    done.complete(Unit)
                }
            }
            if (posted) {
                // A posted close belongs to the camera handler even after
                // timeout. Never race it by closing a second time here.
                withTimeoutOrNull(timeoutMs) { completions.awaitSignal(done) }
                return
            }
        }
        runCatching { reader.setOnImageAvailableListener(null, null) }
        runCatching { reader.close() }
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

    private fun nv21ToJpeg(nv21: ByteArray, w: Int, h: Int, quality: Int, orientationDeg: Int): ByteArray {
        val baseOut = ByteArrayOutputStream()
        val initialQuality = if (orientationDeg % 360 == 0) quality else 95
        YuvImage(nv21, ImageFormat.NV21, w, h, null).compressToJpeg(Rect(0, 0, w, h), initialQuality, baseOut)
        val rawJpeg = baseOut.toByteArray()
        val normRot = ((orientationDeg % 360) + 360) % 360
        if (normRot == 0) return rawJpeg

        val src = BitmapFactory.decodeByteArray(rawJpeg, 0, rawJpeg.size) ?: return rawJpeg
        var rotated: Bitmap? = null
        return try {
            val matrix = Matrix().apply { postRotate(normRot.toFloat()) }
            rotated = Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
            val rotOut = ByteArrayOutputStream()
            rotated.compress(Bitmap.CompressFormat.JPEG, quality, rotOut)
            rotOut.toByteArray()
        } finally {
            if (rotated != null && rotated !== src) rotated.recycle()
            src.recycle()
        }
    }
}
