package io.opendroid.probe

import android.content.res.Resources
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock

// r14_avc.mp4 is one second of FFmpeg testsrc2, 128x96 at 12 fps, AVC baseline.
internal fun Resources.decodeAvcSample(): String {
    val extractor = MediaExtractor()
    try {
        openRawResourceFd(R.raw.r14_avc).use {
            extractor.setDataSource(it.fileDescriptor, it.startOffset, it.length)
        }
        extractor.selectTrack(0)
        val format = extractor.getTrackFormat(0)
        val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            codec.configure(format, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            val deadline = SystemClock.elapsedRealtime() + 15_000
            var inputDone = false
            val timestamps = mutableSetOf<Long>()
            while (SystemClock.elapsedRealtime() < deadline) {
                if (!inputDone) {
                    val index = codec.dequeueInputBuffer(10_000)
                    if (index >= 0) {
                        val count = extractor.readSampleData(checkNotNull(codec.getInputBuffer(index)), 0)
                        if (count < 0) {
                            codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(index, 0, count, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val index = codec.dequeueOutputBuffer(info, 10_000)
                if (index < 0) continue
                try {
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        val output = checkNotNull(codec.getOutputBuffer(index))
                        check(output.remaining() >= 128 * 96) { "解码输出不完整" }
                        timestamps.add(info.presentationTimeUs)
                    }
                } finally {
                    codec.releaseOutputBuffer(index, false)
                }
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                    check(timestamps.size == 12) { "仅解码 ${timestamps.size}/12 帧" }
                    return "${codec.name} · 12/12 帧"
                }
            }
            error("解码超时，已完成 ${timestamps.size}/12 帧")
        } finally {
            codec.release()
        }
    } finally {
        extractor.release()
    }
}
