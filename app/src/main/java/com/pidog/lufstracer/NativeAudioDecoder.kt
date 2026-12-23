package com.pidog.lufstracer

import android.util.Log

internal data class NativeAudioStreamInfo(
    val sampleRate: Int,
    val channelCount: Int,
    val channelMask: Int,
    val durationUs: Long,
    val codecLabel: String
)

internal class NativeDspResults(
    val channelPowers: Array<DoubleArray>,
    val truePeakLin: DoubleArray,
    val samplePeakLin: DoubleArray,
    val totalFrames: Long,
    val decodeMs: Long,
    val dspMs: Long
)

/**
 * JNI bridge to our stripped audio-only FFmpeg decoder + native C++17/NEON ITU-R BS.1770 DSP core
 * (`liblufs_ffmpeg.so`).
 *
 * Decoding and K-weighting/TruePeak run together inside C++ with zero per-chunk JNI audio copies;
 * only the final 400 ms per-channel block powers and linear peaks cross JNI at completion.
 */
internal object NativeAudioDecoder {
    private const val TAG = "NativeAudioDecoder"

    val isAvailable: Boolean = try {
        System.loadLibrary("lufs_ffmpeg")
        true
    } catch (e: UnsatisfiedLinkError) {
        Log.w(TAG, "liblufs_ffmpeg.so unavailable, will fall back to Kotlin/MediaCodec: ${e.message}")
        false
    } catch (e: SecurityException) {
        Log.w(TAG, "Unable to load liblufs_ffmpeg.so: ${e.message}")
        false
    }

    fun open(fd: Int, fileSize: Long): Session? {
        if (!isAvailable) return null
        val handle = nativeOpen(fd, fileSize)
        if (handle == 0L) return null
        val rawInfo = nativeGetStreamInfo(handle)
        if (rawInfo == null || rawInfo.size < 4) {
            nativeClose(handle)
            return null
        }
        val label = nativeGetCodecLabel(handle)
        val info = NativeAudioStreamInfo(
            sampleRate = rawInfo[0].toInt(),
            channelCount = rawInfo[1].toInt(),
            channelMask = rawInfo[2].toInt(),
            durationUs = rawInfo[3],
            codecLabel = label
        )
        return Session(handle, info)
    }

    class Session(
        private var handle: Long,
        val info: NativeAudioStreamInfo
    ) : AutoCloseable {

        /**
         * Decodes and runs native DSP on at least [targetFrames] frames.
         * Returns `1` if more audio remains, `0` on EOF, or `< 0` on error.
         */
        fun analyzeStep(targetFrames: Int): Int {
            val h = handle
            if (h == 0L) return 0
            return nativeAnalyzeStep(h, targetFrames)
        }

        fun getProgress(): Float {
            val h = handle
            if (h == 0L) return -1f
            return nativeGetProgress(h)
        }

        fun collectResults(): NativeDspResults {
            val h = handle
            if (h == 0L) {
                return NativeDspResults(
                    channelPowers = Array(info.channelCount) { DoubleArray(0) },
                    truePeakLin = DoubleArray(info.channelCount),
                    samplePeakLin = DoubleArray(info.channelCount),
                    totalFrames = 0L,
                    decodeMs = 0L,
                    dspMs = 0L
                )
            }
            val chPowers = Array(info.channelCount) { ch ->
                nativeGetChannelPowers(h, ch) ?: DoubleArray(0)
            }
            val tp = nativeGetTruePeakLin(h) ?: DoubleArray(info.channelCount)
            val sp = nativeGetSamplePeakLin(h) ?: DoubleArray(info.channelCount)
            val totalFrames = nativeGetTotalFrames(h)
            val timings = nativeGetTimingMs(h)
            return NativeDspResults(
                channelPowers = chPowers,
                truePeakLin = tp,
                samplePeakLin = sp,
                totalFrames = totalFrames,
                decodeMs = timings?.getOrNull(0) ?: 0L,
                dspMs = timings?.getOrNull(1) ?: 0L
            )
        }

        override fun close() {
            val h = handle
            if (h != 0L) {
                handle = 0L
                nativeClose(h)
            }
        }
    }

    private external fun nativeOpen(fd: Int, fileSize: Long): Long
    private external fun nativeGetStreamInfo(handle: Long): LongArray?
    private external fun nativeGetCodecLabel(handle: Long): String
    private external fun nativeAnalyzeStep(handle: Long, targetFrames: Int): Int
    private external fun nativeGetProgress(handle: Long): Float
    private external fun nativeGetTotalFrames(handle: Long): Long
    private external fun nativeGetTimingMs(handle: Long): LongArray?
    private external fun nativeGetChannelPowers(handle: Long, ch: Int): DoubleArray?
    private external fun nativeGetTruePeakLin(handle: Long): DoubleArray?
    private external fun nativeGetSamplePeakLin(handle: Long): DoubleArray?
    private external fun nativeClose(handle: Long)
}
