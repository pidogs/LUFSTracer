package com.pidog.lufstracer

import android.util.Log

internal data class NativeAudioStreamInfo(
    val sampleRate: Int,
    val channelCount: Int,
    val channelMask: Int,
    val durationUs: Long,
    val codecLabel: String
)

/**
 * JNI bridge to our stripped, audio-only FFmpeg native decoder (`liblufs_ffmpeg.so`).
 *
 * Reads directly from an Android [android.os.ParcelFileDescriptor] file descriptor via a custom
 * `AVIOContext` (`pread64`/`lseek64`) and outputs normalized interleaved 32-bit floats in large
 * chunks so JNI crossing overhead is negligible (~1,600 calls for an 82-minute file).
 */
internal object NativeAudioDecoder {
    private const val TAG = "NativeAudioDecoder"

    val isAvailable: Boolean = try {
        System.loadLibrary("lufs_ffmpeg")
        true
    } catch (e: UnsatisfiedLinkError) {
        Log.w(TAG, "liblufs_ffmpeg.so unavailable, will fall back to MediaCodec: ${e.message}")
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

        fun readFloats(dst: FloatArray, maxSamples: Int = dst.size): Int {
            val h = handle
            if (h == 0L) return 0
            return nativeReadFloats(h, dst, maxSamples)
        }

        fun getProgress(): Float {
            val h = handle
            if (h == 0L) return -1f
            return nativeGetProgress(h)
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
    private external fun nativeReadFloats(handle: Long, dst: FloatArray, maxSamples: Int): Int
    private external fun nativeGetProgress(handle: Long): Float
    private external fun nativeClose(handle: Long)
}
