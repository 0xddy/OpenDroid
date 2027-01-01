package io.opendroid.bridge.android

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import io.opendroid.bridge.audio.HostMicrophoneSource
import io.opendroid.engine.api.EngineErrorCode
import java.util.concurrent.atomic.AtomicBoolean

/**
 * R08 Host Microphone AudioRecord driver: verifies real capture startup, isolates each capture
 * generation with its own stop token, and releases the recorder cleanly on read failure.
 */
class AndroidMicrophoneSource(private val context: Context) : HostMicrophoneSource {
    private val audioManager: AudioManager?
        get() = context.getSystemService(AudioManager::class.java)

    private val lock = Any()
    private var currentStopToken: AtomicBoolean? = null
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

            val stopToken = AtomicBoolean(false)
            recorder = rec
            currentStopToken = stopToken
            val buf = ShortArray((minBuf / 2).coerceAtLeast(256))
            readerThread = Thread({
                var fatalReadCode: Int? = null
                try {
                    while (!stopToken.get()) {
                        val n = rec.read(buf, 0, buf.size)
                        if (n > 0) {
                            var peak = 0
                            for (i in 0 until n) {
                                val v = kotlin.math.abs(buf[i].toInt())
                                if (v > peak) peak = v
                            }
                            if (!stopToken.get()) {
                                onSamplesRead(n, peak)
                            }
                        } else if (n < 0 && !stopToken.get()) {
                            fatalReadCode = n
                            break
                        }
                    }
                } finally {
                    val failedCode = fatalReadCode
                    if (failedCode != null) {
                        var shouldRelease = false
                        synchronized(lock) {
                            if (currentStopToken === stopToken) {
                                stopToken.set(true)
                                currentStopToken = null
                                recorder = null
                                readerThread = null
                                shouldRelease = true
                            }
                        }
                        if (shouldRelease) {
                            runCatching { rec.stop() }
                            runCatching { rec.release() }
                            onError(EngineErrorCode.BUSY, "麦克风采集中断（code=$failedCode）")
                            return@Thread
                        }
                    }
                    // stop() unblocks read. Release only once the reader has
                    // left the driver, without joining under the broker lock.
                    runCatching { rec.release() }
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
        currentStopToken?.set(true)
        currentStopToken = null
        val rec = recorder
        recorder = null
        val thread = readerThread
        readerThread = null
        runCatching { rec?.stop() }
        if (thread != null && thread !== Thread.currentThread()) {
            thread.interrupt()
        }
    }
}
