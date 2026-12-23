package com.pidog.lufstracer

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

data class ChannelMetadata(
    val name: String,
    val isUsedInLufs: Boolean,
    val lufsWeight: Float
)

data class DecodedAudioInfo(
    val sampleRate: Int,
    val channelCount: Int,
    val channelLayout: String,
    val channelList: List<ChannelMetadata>,
    val durationUs: Long,
    val totalPcmBytes: Long,
    val durationSeconds: Double,
    val lufsMetrics: LufsMetrics? = null,
    val processingTimeMs: Long = 0L,
    val analysisDataVersion: Int = CURRENT_ANALYSIS_DATA_VERSION,
    val appVersionCode: Int = 0,
    val appVersionName: String? = null
) {
    val isOutdated: Boolean
        get() = isAnalysisDataOutdated(analysisDataVersion) || (lufsMetrics?.isOutdated == true)
}

object AudioChannelMapper {
    private val CHANNEL_MAP = linkedMapOf(
        AudioFormat.CHANNEL_OUT_FRONT_LEFT to Pair("Front Left", 1.0f),
        AudioFormat.CHANNEL_OUT_FRONT_RIGHT to Pair("Front Right", 1.0f),
        AudioFormat.CHANNEL_OUT_FRONT_CENTER to Pair("Front Center", 1.0f),
        AudioFormat.CHANNEL_OUT_LOW_FREQUENCY to Pair("LFE (Subwoofer)", 0.0f),
        AudioFormat.CHANNEL_OUT_BACK_LEFT to Pair("Back Left", 1.41f),
        AudioFormat.CHANNEL_OUT_BACK_RIGHT to Pair("Back Right", 1.41f),
        AudioFormat.CHANNEL_OUT_FRONT_LEFT_OF_CENTER to Pair("Front Left Center", 1.0f),
        AudioFormat.CHANNEL_OUT_FRONT_RIGHT_OF_CENTER to Pair("Front Right Center", 1.0f),
        AudioFormat.CHANNEL_OUT_BACK_CENTER to Pair("Back Center", 1.41f),
        AudioFormat.CHANNEL_OUT_SIDE_LEFT to Pair("Side Left", 1.41f),
        AudioFormat.CHANNEL_OUT_SIDE_RIGHT to Pair("Side Right", 1.41f),
        AudioFormat.CHANNEL_OUT_TOP_CENTER to Pair("Top Center", 1.0f)
    )

    fun getChannelsFromMask(mask: Int, count: Int): List<ChannelMetadata> {
        val list = mutableListOf<ChannelMetadata>()
        if (mask <= 0) {
            return when (count) {
                1 -> listOf(ChannelMetadata("Mono", true, 1.0f))
                2 -> listOf(ChannelMetadata("Front Left", true, 1.0f), ChannelMetadata("Front Right", true, 1.0f))
                else -> List(count) { ChannelMetadata("Channel ${it + 1}", true, 1.0f) }
            }
        }
        for ((bit, info) in CHANNEL_MAP) {
            if ((mask and bit) != 0) {
                list.add(ChannelMetadata(info.first, info.second > 0f, info.second))
            }
        }
        while (list.size < count) {
            list.add(ChannelMetadata("Channel ${list.size + 1}", true, 1.0f))
        }
        return list.take(count)
    }
}

internal data class WavPcm16Info(
    val sampleRate: Int,
    val channelCount: Int,
    val channelMask: Int,
    val dataBytes: Long
)

/**
 * Lightweight parser for standard uncompressed 16-bit little-endian PCM WAV files.
 * Positions the stream right at the start of the `data` chunk payload if valid,
 * or returns null so callers can fall back to MediaExtractor + MediaCodec.
 */
internal object WavHeaderParser {
    private val PCM_SUBFORMAT_GUID = byteArrayOf(
        0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x10, 0x00,
        0x80.toByte(), 0x00, 0x00, 0xAA.toByte(), 0x00, 0x38, 0x9B.toByte(), 0x71
    )

    fun parsePcm16Header(input: InputStream): WavPcm16Info? {
        val riffHeader = ByteArray(12)
        if (!readFully(input, riffHeader, 12)) return null
        if (riffHeader[0] != 'R'.code.toByte() || riffHeader[1] != 'I'.code.toByte() ||
            riffHeader[2] != 'F'.code.toByte() || riffHeader[3] != 'F'.code.toByte() ||
            riffHeader[8] != 'W'.code.toByte() || riffHeader[9] != 'A'.code.toByte() ||
            riffHeader[10] != 'V'.code.toByte() || riffHeader[11] != 'E'.code.toByte()
        ) {
            return null
        }

        var fmtFound = false
        var sampleRate = 0
        var channelCount = 0
        var channelMask = 0

        val chunkHeader = ByteArray(8)
        var chunksScanned = 0
        while (chunksScanned++ < 64) {
            if (!readFully(input, chunkHeader, 8)) return null
            val id0 = chunkHeader[0].toInt() and 0xFF
            val id1 = chunkHeader[1].toInt() and 0xFF
            val id2 = chunkHeader[2].toInt() and 0xFF
            val id3 = chunkHeader[3].toInt() and 0xFF
            val chunkSize = readUInt32LE(chunkHeader, 4)

            // "fmt "
            if (id0 == 'f'.code && id1 == 'm'.code && id2 == 't'.code && id3 == ' '.code) {
                if (chunkSize < 16 || chunkSize > 4096) return null
                val fmtBytes = ByteArray(chunkSize.toInt())
                if (!readFully(input, fmtBytes, fmtBytes.size)) return null
                if ((chunkSize and 1L) != 0L) {
                    if (!skipFully(input, 1L)) return null
                }

                val audioFormat = readUInt16LE(fmtBytes, 0)
                channelCount = readUInt16LE(fmtBytes, 2)
                sampleRate = readUInt32LE(fmtBytes, 4).toInt()
                val bitsPerSample = readUInt16LE(fmtBytes, 14)

                if (channelCount <= 0 || sampleRate <= 0 || bitsPerSample != 16) return null

                when (audioFormat) {
                    1 -> {
                        // Standard uncompressed 16-bit PCM
                        channelMask = 0
                    }
                    0xFFFE -> {
                        // WAVE_FORMAT_EXTENSIBLE: check validBits == 16 and PCM GUID
                        if (fmtBytes.size < 40) return null
                        val validBits = readUInt16LE(fmtBytes, 18)
                        if (validBits != 16) return null
                        for (i in 0 until 16) {
                            if (fmtBytes[24 + i] != PCM_SUBFORMAT_GUID[i]) return null
                        }
                        // WAV dwChannelMask uses Windows speaker bitmask (bit 0 = FL, etc.);
                        // map directly to Android AudioFormat.CHANNEL_OUT_* (which shifts left by 2).
                        val wavMask = readUInt32LE(fmtBytes, 20).toInt()
                        channelMask = wavMask shl 2
                    }
                    else -> return null
                }
                fmtFound = true
            } else if (id0 == 'd'.code && id1 == 'a'.code && id2 == 't'.code && id3 == 'a'.code) {
                if (!fmtFound) return null
                return WavPcm16Info(
                    sampleRate = sampleRate,
                    channelCount = channelCount,
                    channelMask = channelMask,
                    dataBytes = chunkSize
                )
            } else {
                val padded = chunkSize + (chunkSize and 1L)
                if (!skipFully(input, padded)) return null
            }
        }
        return null
    }

    private fun readFully(input: InputStream, buf: ByteArray, len: Int): Boolean {
        var offset = 0
        while (offset < len) {
            val read = input.read(buf, offset, len - offset)
            if (read < 0) return false
            offset += read
        }
        return true
    }

    private fun skipFully(input: InputStream, bytes: Long): Boolean {
        var remaining = bytes
        val skipBuf = ByteArray(4096)
        while (remaining > 0L) {
            val skipped = input.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
            } else {
                val toRead = minOf(remaining, skipBuf.size.toLong()).toInt()
                val read = input.read(skipBuf, 0, toRead)
                if (read < 0) return false
                remaining -= read
            }
        }
        return true
    }

    private fun readUInt16LE(buf: ByteArray, offset: Int): Int {
        return (buf[offset].toInt() and 0xFF) or
            ((buf[offset + 1].toInt() and 0xFF) shl 8)
    }

    private fun readUInt32LE(buf: ByteArray, offset: Int): Long {
        return (buf[offset].toLong() and 0xFFL) or
            ((buf[offset + 1].toLong() and 0xFFL) shl 8) or
            ((buf[offset + 2].toLong() and 0xFFL) shl 16) or
            ((buf[offset + 3].toLong() and 0xFFL) shl 24)
    }
}

class AudioDecoder(private val context: Context) {
    companion object {
        private const val TAG = "AudioDecoder"
        private const val IDLE_TIMEOUT_US = 2000L
        // 262,144 shorts = 512 KB per buffer (~2.7s stereo @ 48 kHz, ~0.9s 5.1 @ 48 kHz)
        private const val PCM_CHUNK_SAMPLES = 262_144
        // 4 pooled buffers = 2 MB fixed RAM, zero per-chunk allocations
        private const val POOL_SIZE = 4
        private const val PROGRESS_INTERVAL_NS = 50_000_000L // 50 ms wall-clock
    }

    private class TrackingFileDataSource(
        private val pfd: ParcelFileDescriptor,
        private val fis: FileInputStream,
        private val channel: FileChannel,
        val fileSize: Long
    ) : MediaDataSource() {
        @Volatile var trackingEnabled: Boolean = false
        @Volatile var startBytePos: Long = -1L
        @Volatile var currentBytePos: Long = 0L

        override fun getSize(): Long = fileSize

        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (position >= fileSize) return -1
            val toRead = minOf(size.toLong(), fileSize - position).toInt()
            if (toRead <= 0) return 0
            val byteBuf = ByteBuffer.wrap(buffer, offset, toRead)
            var totalRead = 0
            var pos = position
            while (totalRead < toRead) {
                val read = channel.read(byteBuf, pos)
                if (read <= 0) break
                totalRead += read
                pos += read
            }
            if (totalRead == 0) return -1
            if (trackingEnabled) {
                if (startBytePos < 0L) startBytePos = position
                val endPos = position + totalRead
                if (endPos > currentBytePos) currentBytePos = endPos
            }
            return totalRead
        }

        fun getProgressFraction(): Float {
            if (!trackingEnabled || startBytePos < 0L || currentBytePos <= startBytePos) return -1f
            val span = fileSize - startBytePos
            if (span <= 0L) return -1f
            return ((currentBytePos - startBytePos).toDouble() / span.toDouble()).toFloat().coerceIn(0f, 0.999f)
        }

        override fun close() {
            try { fis.close() } catch (_: Exception) { }
            try { pfd.close() } catch (_: Exception) { }
        }
    }

    private class PcmChunk(
        val shortData: ShortArray?,
        val floatData: FloatArray?,
        val count: Int,
        val progressHint: Float = -1f
    )

    suspend fun decodeUri(
        uri: Uri,
        analyzeAllChannels: Boolean = false,
        onCalculatingMetrics: () -> Unit = {},
        onProgress: (Float) -> Unit = {}
    ): Result<DecodedAudioInfo> = withContext(Dispatchers.IO) {
        // Fast path 1: direct streaming for standard 16-bit PCM WAV (skips codec overhead)
        try {
            val wavResult = tryDecodeWavPcm16(uri, analyzeAllChannels, onCalculatingMetrics, onProgress)
            if (wavResult != null) return@withContext Result.success(wavResult)
        } catch (e: CancellationException) {
            Log.d(TAG, "WAV decode cancelled")
            throw e
        } catch (e: Exception) {
            Log.d(TAG, "WAV fast path unavailable, trying FFmpeg: ${e.message}")
        }

        // Fast path 2: in-process native FFmpeg decoder (M4A/AAC, MP3, FLAC, OGG/WebM/Opus, 24/32-bit WAV, etc.)
        if (NativeAudioDecoder.isAvailable) {
            try {
                val nativeResult = tryDecodeWithFfmpeg(uri, analyzeAllChannels, onCalculatingMetrics, onProgress)
                if (nativeResult != null) return@withContext Result.success(nativeResult)
            } catch (e: CancellationException) {
                Log.d(TAG, "FFmpeg decode cancelled")
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "FFmpeg decode failed, falling back to MediaCodec: ${e.message}")
            }
        }

        decodeWithMediaCodec(uri, analyzeAllChannels, onCalculatingMetrics, onProgress)
    }

    private suspend fun tryDecodeWavPcm16(
        uri: Uri,
        analyzeAllChannels: Boolean,
        onCalculatingMetrics: () -> Unit,
        onProgress: (Float) -> Unit
    ): DecodedAudioInfo? = withContext(Dispatchers.IO) {
        val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: return@withContext null
        pfd.use { descriptor ->
            val rawStream = FileInputStream(descriptor.fileDescriptor)
            val stream = BufferedInputStream(rawStream, 256 * 1024)
            val wavInfo = WavHeaderParser.parsePcm16Header(stream) ?: return@withContext null

            val sampleRate = wavInfo.sampleRate
            val channelCount = wavInfo.channelCount
            val channelList = AudioChannelMapper.getChannelsFromMask(wavInfo.channelMask, channelCount)
            val layoutName = formatLayoutName(channelCount, channelList)

            val analyzer = LufsAnalyzer(sampleRate, channelCount, channelList, analyzeAllChannels)
            val freeBuffers = Channel<ShortArray>(POOL_SIZE)
            repeat(POOL_SIZE) { freeBuffers.trySend(ShortArray(PCM_CHUNK_SAMPLES)) }
            val filledBuffers = Channel<PcmChunk>(POOL_SIZE)

            val startNs = System.nanoTime()
            var analyzerTimeNs = 0L
            val expectedBytes = if (wavInfo.dataBytes > 0L) wavInfo.dataBytes else Long.MAX_VALUE

            val analyzerJob = launch(Dispatchers.Default) {
                var analyzedBytes = 0L
                var lastProgressNs = System.nanoTime()
                try {
                    for (chunk in filledBuffers) {
                        ensureActive()
                        val t0 = System.nanoTime()
                        chunk.shortData?.let { buf ->
                            analyzer.processPcm16(buf, chunk.count)
                            freeBuffers.trySend(buf)
                        }
                        analyzerTimeNs += System.nanoTime() - t0
                        analyzedBytes += chunk.count.toLong() * 2L
                        if (expectedBytes < Long.MAX_VALUE) {
                            val nowNs = System.nanoTime()
                            if (nowNs - lastProgressNs >= PROGRESS_INTERVAL_NS) {
                                onProgress((analyzedBytes.toFloat() / expectedBytes.toFloat()).coerceIn(0f, 0.999f))
                                lastProgressNs = nowNs
                            }
                        }
                    }
                } finally {
                    freeBuffers.close()
                }
            }

            var totalPcmBytes = 0L
            try {
                val byteBuf = ByteArray(PCM_CHUNK_SAMPLES * 2)
                var remainingBytes = expectedBytes
                var carryByte = -1

                while (remainingBytes > 0L) {
                    coroutineContext.ensureActive()
                    val offset = if (carryByte >= 0) {
                        byteBuf[0] = carryByte.toByte()
                        carryByte = -1
                        1
                    } else {
                        0
                    }
                    val maxRead = minOf((byteBuf.size - offset).toLong(), remainingBytes).toInt()
                    val bytesRead = stream.read(byteBuf, offset, maxRead)
                    if (bytesRead <= 0) break

                    remainingBytes -= bytesRead
                    val validBytes = offset + bytesRead
                    val evenBytes = validBytes and 1.inv()
                    if (evenBytes < validBytes) {
                        carryByte = byteBuf[validBytes - 1].toInt() and 0xFF
                    }

                    if (evenBytes > 0) {
                        val numShorts = evenBytes ushr 1
                        val shortBuf = freeBuffers.receive()
                        ByteBuffer.wrap(byteBuf, 0, evenBytes)
                            .order(ByteOrder.LITTLE_ENDIAN)
                            .asShortBuffer()
                            .get(shortBuf, 0, numShorts)
                        filledBuffers.send(PcmChunk(shortBuf, null, numShorts))
                        totalPcmBytes += evenBytes
                    }
                }

                filledBuffers.close()
                analyzerJob.join()
            } catch (e: Throwable) {
                filledBuffers.close()
                analyzerJob.cancel()
                throw e
            }

            onProgress(1.0f)
            onCalculatingMetrics()
            val metrics = analyzer.calculateMetrics()
            val durationSeconds = totalPcmBytes.toDouble() / (sampleRate.toDouble() * channelCount * 2.0)
            val durationUs = (durationSeconds * 1_000_000.0).toLong()
            metrics.duration = durationSeconds

            val totalMs = (System.nanoTime() - startNs) / 1_000_000L
            Log.d(TAG, "WAV fast-path done: total=${totalMs}ms, dsp=${analyzerTimeNs / 1_000_000L}ms, bytes=$totalPcmBytes")

            DecodedAudioInfo(
                sampleRate = sampleRate,
                channelCount = channelCount,
                channelLayout = layoutName,
                channelList = channelList,
                durationUs = durationUs,
                totalPcmBytes = totalPcmBytes,
                durationSeconds = durationSeconds,
                lufsMetrics = metrics
            )
        }
    }

    private suspend fun tryDecodeWithFfmpeg(
        uri: Uri,
        analyzeAllChannels: Boolean,
        onCalculatingMetrics: () -> Unit,
        onProgress: (Float) -> Unit
    ): DecodedAudioInfo? = withContext(Dispatchers.IO) {
        val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: return@withContext null
        val session = pfd.use { descriptor ->
            val fileSize = descriptor.statSize.takeIf { it > 0L } ?: -1L
            NativeAudioDecoder.open(descriptor.fd, fileSize)
        } ?: return@withContext null

        session.use { decoder ->
            val streamInfo = decoder.info
            val sampleRate = streamInfo.sampleRate
            val channelCount = streamInfo.channelCount
            val channelList = AudioChannelMapper.getChannelsFromMask(streamInfo.channelMask, channelCount)
            val layoutName = formatLayoutName(channelCount, channelList)

            val analyzer = LufsAnalyzer(sampleRate, channelCount, channelList, analyzeAllChannels)

            // Fixed-memory recycling pool (4 x 1 MB floats = 4 MB) to avoid GC churn
            val freeBuffers = Channel<FloatArray>(POOL_SIZE)
            repeat(POOL_SIZE) { freeBuffers.trySend(FloatArray(PCM_CHUNK_SAMPLES)) }
            val filledBuffers = Channel<PcmChunk>(POOL_SIZE)

            val startNs = System.nanoTime()
            var nativeDecodeNs = 0L
            var analyzerTimeNs = 0L
            val expectedTotalFrames = if (streamInfo.durationUs > 0L) {
                (streamInfo.durationUs.toDouble() / 1_000_000.0) * sampleRate.toDouble()
            } else {
                0.0
            }

            val analyzerJob = launch(Dispatchers.Default) {
                var analyzedFrames = 0L
                var lastProgressNs = System.nanoTime()
                try {
                    for (chunk in filledBuffers) {
                        ensureActive()
                        val t0 = System.nanoTime()
                        chunk.floatData?.let { buf ->
                            analyzer.processSamples(buf, chunk.count)
                            freeBuffers.trySend(buf)
                        }
                        analyzerTimeNs += System.nanoTime() - t0
                        analyzedFrames += (chunk.count / channelCount).toLong()

                        val nowNs = System.nanoTime()
                        if (nowNs - lastProgressNs >= PROGRESS_INTERVAL_NS) {
                            val progressVal = when {
                                chunk.progressHint >= 0f -> chunk.progressHint
                                expectedTotalFrames > 0.0 ->
                                    (analyzedFrames.toDouble() / expectedTotalFrames).toFloat().coerceIn(0f, 0.999f)
                                else -> -1f
                            }
                            if (progressVal >= 0f) {
                                onProgress(progressVal)
                                lastProgressNs = nowNs
                            }
                        }
                    }
                } finally {
                    freeBuffers.close()
                }
            }

            var totalSamples = 0L
            try {
                while (true) {
                    coroutineContext.ensureActive()
                    val floatBuf = freeBuffers.receive()
                    val t0 = System.nanoTime()
                    val readCount = decoder.readFloats(floatBuf, floatBuf.size)
                    nativeDecodeNs += System.nanoTime() - t0

                    if (readCount <= 0) {
                        freeBuffers.trySend(floatBuf)
                        break
                    }
                    totalSamples += readCount
                    val hint = decoder.getProgress()
                    filledBuffers.send(PcmChunk(null, floatBuf, readCount, hint))
                }

                filledBuffers.close()
                analyzerJob.join()
            } catch (e: Throwable) {
                filledBuffers.close()
                analyzerJob.cancel()
                throw e
            }

            if (totalSamples == 0L) return@withContext null

            onProgress(1.0f)
            onCalculatingMetrics()
            val metrics = analyzer.calculateMetrics()
            val totalFrames = totalSamples / channelCount
            val durationSeconds = totalFrames.toDouble() / sampleRate.toDouble()
            val durationUs = (durationSeconds * 1_000_000.0).toLong()
            val totalPcmBytes = totalSamples * 4L // 32-bit float PCM decoded stream
            metrics.duration = durationSeconds

            val totalMs = (System.nanoTime() - startNs) / 1_000_000L
            Log.d(
                TAG,
                "FFmpeg (${streamInfo.codecLabel}) done: total=${totalMs}ms, " +
                    "nativeDecode=${nativeDecodeNs / 1_000_000L}ms, dsp=${analyzerTimeNs / 1_000_000L}ms, " +
                    "frames=$totalFrames"
            )

            DecodedAudioInfo(
                sampleRate = sampleRate,
                channelCount = channelCount,
                channelLayout = layoutName,
                channelList = channelList,
                durationUs = durationUs,
                totalPcmBytes = totalPcmBytes,
                durationSeconds = durationSeconds,
                lufsMetrics = metrics
            )
        }
    }

    private suspend fun decodeWithMediaCodec(
        uri: Uri,
        analyzeAllChannels: Boolean,
        onCalculatingMetrics: () -> Unit,
        onProgress: (Float) -> Unit
    ): Result<DecodedAudioInfo> = withContext(Dispatchers.IO) {
        var extractor: MediaExtractor? = null
        var codec: MediaCodec? = null
        var dataSource: TrackingFileDataSource? = null

        try {
            extractor = MediaExtractor()
            val pfd = context.contentResolver.openFileDescriptor(uri, "r")
                ?: throw IOException("Cannot open file descriptor")
            val fis = FileInputStream(pfd.fileDescriptor)
            val channel = fis.channel
            val fileSize = pfd.statSize.takeIf { it > 0L } ?: runCatching { channel.size() }.getOrDefault(-1L)
            if (fileSize > 0L) {
                // Byte-position MediaDataSource gives accurate 0..100% progress even on VBR MP3s
                // whose KEY_DURATION metadata is underestimated.
                val trackingSource = TrackingFileDataSource(pfd, fis, channel, fileSize)
                dataSource = trackingSource
                extractor.setDataSource(trackingSource)
            } else {
                try {
                    extractor.setDataSource(pfd.fileDescriptor, 0, pfd.statSize)
                } finally {
                    try { fis.close() } catch (_: Exception) { }
                    try { pfd.close() } catch (_: Exception) { }
                }
            }

            var trackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME)
                if (mime?.startsWith("audio/") == true) {
                    trackIndex = i
                    format = fmt
                    break
                }
            }

            if (trackIndex < 0 || format == null) return@withContext Result.failure(Exception("No audio track found"))

            extractor.selectTrack(trackIndex)
            // Start tracking byte position only after header sniffing / track selection completes
            dataSource?.trackingEnabled = true
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L

            val sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val channelCount = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val channelMask = if (format.containsKey(MediaFormat.KEY_CHANNEL_MASK)) format.getInteger(MediaFormat.KEY_CHANNEL_MASK) else 0

            val channelList = AudioChannelMapper.getChannelsFromMask(channelMask, channelCount)
            val layoutName = formatLayoutName(channelCount, channelList)

            val analyzer = LufsAnalyzer(sampleRate, channelCount, channelList, analyzeAllChannels)

            // Fixed-memory recycling pool (4 x 512 KB = 2 MB) to eliminate GC churn
            val freeBuffers = Channel<ShortArray>(POOL_SIZE)
            repeat(POOL_SIZE) { freeBuffers.trySend(ShortArray(PCM_CHUNK_SAMPLES)) }
            val filledBuffers = Channel<PcmChunk>(POOL_SIZE)

            val startNs = System.nanoTime()
            var analyzerTimeNs = 0L
            val expectedTotalFrames = if (durationUs > 0L) {
                (durationUs.toDouble() / 1_000_000.0) * sampleRate.toDouble()
            } else {
                0.0
            }

            val analyzerJob = launch(Dispatchers.Default) {
                var analyzedFrames = 0L
                var lastProgressNs = System.nanoTime()
                try {
                    for (chunk in filledBuffers) {
                        ensureActive()
                        val t0 = System.nanoTime()
                        if (chunk.shortData != null) {
                            analyzer.processPcm16(chunk.shortData, chunk.count)
                            freeBuffers.trySend(chunk.shortData)
                        } else if (chunk.floatData != null) {
                            analyzer.processSamples(chunk.floatData)
                        }
                        analyzerTimeNs += System.nanoTime() - t0
                        analyzedFrames += (chunk.count / channelCount).toLong()

                        val nowNs = System.nanoTime()
                        if (nowNs - lastProgressNs >= PROGRESS_INTERVAL_NS) {
                            val progressVal = when {
                                chunk.progressHint >= 0f -> chunk.progressHint
                                expectedTotalFrames > 0.0 ->
                                    (analyzedFrames.toDouble() / expectedTotalFrames).toFloat().coerceIn(0f, 0.999f)
                                else -> -1f
                            }
                            if (progressVal >= 0f) {
                                onProgress(progressVal)
                                lastProgressNs = nowNs
                            }
                        }
                    }
                } finally {
                    freeBuffers.close()
                }
            }

            var totalPcmBytes = 0L
            var codecName = mime
            try {
                codec = createAndStartDecoder(mime, format)
                codecName = codec.name

                val bufferInfo = MediaCodec.BufferInfo()
                var inputEos = false
                var outputEos = false
                var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT

                var currentBuf = freeBuffers.receive()
                var writeIdx = 0

                suspend fun drainOutputBuffer(outputId: Int) {
                    val outputBuf = codec.getOutputBuffer(outputId)
                    if (outputBuf != null && bufferInfo.size > 0) {
                        outputBuf.position(bufferInfo.offset)
                        outputBuf.limit(bufferInfo.offset + bufferInfo.size)
                        outputBuf.order(ByteOrder.LITTLE_ENDIAN)

                        if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
                            // Flush any queued shorts first so sample order is preserved
                            if (writeIdx > 0) {
                                val hint = dataSource?.getProgressFraction() ?: -1f
                                filledBuffers.send(PcmChunk(currentBuf, null, writeIdx, hint))
                                currentBuf = freeBuffers.receive()
                                writeIdx = 0
                            }
                            val floatBuf = outputBuf.asFloatBuffer()
                            val floats = FloatArray(floatBuf.remaining())
                            floatBuf.get(floats)
                            val hint = dataSource?.getProgressFraction() ?: -1f
                            filledBuffers.send(PcmChunk(null, floats, floats.size, hint))
                        } else {
                            // Bulk native ShortBuffer copy (no byte-by-byte DirectByteBuffer JNI calls)
                            val shortBuf = outputBuf.asShortBuffer()
                            while (shortBuf.hasRemaining()) {
                                val toRead = minOf(shortBuf.remaining(), currentBuf.size - writeIdx)
                                shortBuf.get(currentBuf, writeIdx, toRead)
                                writeIdx += toRead
                                if (writeIdx == currentBuf.size) {
                                    val hint = dataSource?.getProgressFraction() ?: -1f
                                    filledBuffers.send(PcmChunk(currentBuf, null, writeIdx, hint))
                                    currentBuf = freeBuffers.receive()
                                    writeIdx = 0
                                }
                            }
                        }
                        totalPcmBytes += bufferInfo.size
                    }
                    codec.releaseOutputBuffer(outputId, false)
                    if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        outputEos = true
                    }
                }

                while (!outputEos) {
                    coroutineContext.ensureActive()
                    var madeProgress = false

                    // 1. Feed all currently available input buffers without blocking
                    while (!inputEos) {
                        val inputId = codec.dequeueInputBuffer(0L)
                        if (inputId < 0) break
                        madeProgress = true
                        val inputBuf = codec.getInputBuffer(inputId)
                        if (inputBuf != null) {
                            val size = extractor.readSampleData(inputBuf, 0)
                            if (size < 0) {
                                codec.queueInputBuffer(inputId, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputEos = true
                            } else {
                                val sampleTime = extractor.sampleTime
                                codec.queueInputBuffer(inputId, 0, size, sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }

                    // 2. Drain all currently available output buffers without blocking
                    while (!outputEos) {
                        val outputId = codec.dequeueOutputBuffer(bufferInfo, 0L)
                        if (outputId >= 0) {
                            madeProgress = true
                            drainOutputBuffer(outputId)
                        } else if (outputId == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            madeProgress = true
                            val outFmt = codec.outputFormat
                            if (outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                                pcmEncoding = outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                            }
                        } else {
                            break
                        }
                    }

                    // 3. Only wait briefly if neither input nor output made progress
                    if (!madeProgress && !outputEos) {
                        val outputId = codec.dequeueOutputBuffer(bufferInfo, IDLE_TIMEOUT_US)
                        if (outputId >= 0) {
                            drainOutputBuffer(outputId)
                        } else if (outputId == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            val outFmt = codec.outputFormat
                            if (outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                                pcmEncoding = outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                            }
                        }
                    }
                }

                // Push final partial buffer
                if (writeIdx > 0) {
                    val hint = dataSource?.getProgressFraction() ?: -1f
                    filledBuffers.send(PcmChunk(currentBuf, null, writeIdx, hint))
                } else {
                    freeBuffers.trySend(currentBuf)
                }

                filledBuffers.close()
                analyzerJob.join()
            } catch (e: Throwable) {
                filledBuffers.close()
                analyzerJob.cancel()
                throw e
            }

            onProgress(1.0f)
            onCalculatingMetrics()
            val metrics = analyzer.calculateMetrics()
            metrics.duration = durationUs / 1_000_000.0

            val totalMs = (System.nanoTime() - startNs) / 1_000_000L
            Log.d(TAG, "MediaCodec ($codecName / $mime) done: total=${totalMs}ms, dsp=${analyzerTimeNs / 1_000_000L}ms, bytes=$totalPcmBytes")

            Result.success(
                DecodedAudioInfo(
                    sampleRate = sampleRate,
                    channelCount = channelCount,
                    channelLayout = layoutName,
                    channelList = channelList,
                    durationUs = durationUs,
                    totalPcmBytes = totalPcmBytes,
                    durationSeconds = durationUs / 1_000_000.0,
                    lufsMetrics = metrics
                )
            )
        } catch (e: Exception) {
            if (e is CancellationException) {
                Log.d(TAG, "Decode cancelled")
                throw e
            }
            Log.e(TAG, "Decode failed", e)
            Result.failure(e)
        } finally {
            try { codec?.stop(); codec?.release() } catch (_: Exception) { }
            try { extractor?.release() } catch (_: Exception) { }
            try { dataSource?.close() } catch (_: Exception) { }
        }
    }

    /**
     * Prefers an in-process Codec2 decoder (e.g. `c2.android.inproc.aac.decoder`) when the
     * device exposes one for [mime], avoiding cross-process Binder IPC to `media.swcodec`.
     * Falls back cleanly to the platform default decoder if unavailable or if configuration fails.
     */
    private fun createAndStartDecoder(mime: String, format: MediaFormat): MediaCodec {
        val inProcName = findInProcessDecoderName(mime)
        if (inProcName != null) {
            var candidate: MediaCodec? = null
            try {
                candidate = MediaCodec.createByCodecName(inProcName)
                candidate.configure(format, null, null, 0)
                candidate.start()
                Log.d(TAG, "Using in-process decoder: $inProcName for $mime")
                return candidate
            } catch (e: Exception) {
                Log.w(TAG, "In-process decoder $inProcName failed for $mime, falling back to default: ${e.message}")
                try { candidate?.release() } catch (_: Exception) { }
            }
        }

        val fallback = MediaCodec.createDecoderByType(mime)
        fallback.configure(format, null, null, 0)
        fallback.start()
        return fallback
    }

    private fun findInProcessDecoderName(mime: String): String? {
        return try {
            val codecInfos = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
            codecInfos.firstOrNull { info ->
                !info.isEncoder &&
                    info.name.contains(".inproc.", ignoreCase = true) &&
                    info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
            }?.name
        } catch (e: Exception) {
            Log.w(TAG, "Unable to query MediaCodecList for in-process decoder: ${e.message}")
            null
        }
    }

    private fun formatLayoutName(channelCount: Int, channelList: List<ChannelMetadata>): String =
        when (channelCount) {
            1 -> "Mono"
            2 -> "Stereo"
            6 -> if (channelList.any { it.name.contains("LFE") }) "5.1 Surround" else "6.0"
            8 -> "7.1 Surround"
            else -> "$channelCount Channels"
        }
}
