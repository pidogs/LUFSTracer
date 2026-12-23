package com.pidog.lufstracer

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.math.tan

private class PrimitiveDoubleList(initialCapacity: Int = 256) {
    var data = DoubleArray(initialCapacity)
        private set
    var size = 0
        private set

    fun add(value: Double) {
        if (size == data.size) data = data.copyOf(size * 2)
        data[size++] = value
    }

    fun get(index: Int): Double = data[index]
    fun toDoubleArray(): DoubleArray = data.copyOf(size)
    fun isEmpty() = size == 0
}

class LufsAnalyzer(
    private val sampleRate: Int,
    private val channelCount: Int,
    private val channelList: List<ChannelMetadata>,
    private val analyzeAllChannels: Boolean = false
) {
    companion object {
        // 4096 doubles = 32 KB per channel, fits comfortably in L1 data cache
        private const val TILE_FRAMES = 4096
        private const val INV_32768 = 1.0 / 32768.0

        private fun getKWeightingCoeffs(fs: Int): Pair<Pair<DoubleArray, DoubleArray>, Pair<DoubleArray, DoubleArray>> {
            val fsD = fs.toDouble()
            val f0 = 1681.97445095022
            val G = 3.9988776988675
            val Q = 0.7071
            val K = tan(PI * f0 / fsD)
            val Vh = 10.0.pow(G / 20.0)
            val Vb = sqrt(Vh)
            val d = 1.0 + Vb / Q * K + K * K
            val b1 = doubleArrayOf((Vh + Vb / Q * K + K * K) / d, 2.0 * (K * K - Vh) / d, (Vh - Vb / Q * K + K * K) / d)
            val a1 = doubleArrayOf(1.0, 2.0 * (K * K - 1.0) / d, (1.0 - Vb / Q * K + K * K) / d)

            val f0Hp = 38.1354708760226
            val kHp = tan(PI * f0Hp / fsD)
            val dHp = 1.0 + kHp / 0.5 + kHp * kHp
            val b2 = doubleArrayOf(1.0 / dHp, -2.0 / dHp, 1.0 / dHp)
            val a2 = doubleArrayOf(1.0, 2.0 * (kHp * kHp - 1.0) / dHp, (1.0 - kHp / 0.5 + kHp * kHp) / dHp)

            return Pair(Pair(b1, a1), Pair(b2, a2))
        }
    }

    // K-weighting biquad coefficients (scalar fields for register-resident hot loop)
    private val f1b0: Double
    private val f1b1: Double
    private val f1b2: Double
    private val f1a1: Double
    private val f1a2: Double

    private val f2b0: Double
    private val f2b1: Double
    private val f2b2: Double
    private val f2a1: Double
    private val f2a2: Double

    // Per-channel Direct Form II Transposed biquad states: [z1, z2]
    private val f1State = Array(channelCount) { DoubleArray(2) }
    private val f2State = Array(channelCount) { DoubleArray(2) }

    private val weights: DoubleArray

    private val blockSize = (0.4 * sampleRate).toInt()
    private val stepSize = (0.1 * sampleRate).toInt()
    private val invBlockSize = if (blockSize > 0) 1.0 / blockSize else 0.0
    private val useSubBlockAccum = (stepSize > 0 && blockSize == 4 * stepSize)

    private val powers400ms = PrimitiveDoubleList(8192)
    private val channelPowers400ms = Array(channelCount) { PrimitiveDoubleList(8192) }
    private val truePeakDetector = TruePeakDetector(channelCount)

    // Fixed small L1-resident tile buffer per channel (32 KB/ch, never grows)
    private val tileBufs = Array(channelCount) { DoubleArray(TILE_FRAMES) }

    // Fast 100ms sub-block accumulators (used when blockSize == 4 * stepSize)
    private val subBlockRings = Array(channelCount) { DoubleArray(4) }
    private val subBlockCompleted = IntArray(channelCount)
    private val curSubSumSq = DoubleArray(channelCount)
    private val curSubCount = IntArray(channelCount)

    // General overlap fallback (used only for rare rates where blockSize != 4 * stepSize, e.g. 11025 Hz)
    private val fallbackOverlap: Array<DoubleArray> =
        if (useSubBlockAccum) emptyArray() else Array(channelCount) { DoubleArray(blockSize + TILE_FRAMES) }
    private val fallbackOverlapLen = IntArray(channelCount)

    // Misaligned partial-frame carryover between chunks
    private var leftoverFloats = FloatArray(0)
    private var leftoverShorts = ShortArray(0)

    init {
        val (coeffs1, coeffs2) = getKWeightingCoeffs(sampleRate)
        f1b0 = coeffs1.first[0]
        f1b1 = coeffs1.first[1]
        f1b2 = coeffs1.first[2]
        f1a1 = coeffs1.second[1]
        f1a2 = coeffs1.second[2]

        f2b0 = coeffs2.first[0]
        f2b1 = coeffs2.first[1]
        f2b2 = coeffs2.first[2]
        f2a1 = coeffs2.second[1]
        f2a2 = coeffs2.second[2]

        weights = DoubleArray(channelCount) { ch ->
            when {
                isLfeChannel(ch) -> 0.0
                isSurroundChannel(ch) -> 1.41
                else -> 1.0
            }
        }
    }

    private fun isLfeChannel(ch: Int): Boolean {
        val name = channelList.getOrNull(ch)?.name?.uppercase() ?: ""
        if ("LFE" in name || "SUB" in name) return true
        return channelCount >= 6 && ch == 3
    }

    private fun isSurroundChannel(ch: Int): Boolean {
        val name = channelList.getOrNull(ch)?.name?.uppercase() ?: ""
        if ("SURROUND" in name || "SIDE" in name || "REAR" in name) return true
        return channelCount >= 6 && (ch == 4 || ch == 5)
    }

    // ── Public Processing Entry Points ────────────────────────────────────────

    /**
     * Processes interleaved normalized float samples in [-1f, 1f].
     * Uses L1-cache tiling and fused single-pass K-weighting + power accumulation.
     */
    suspend fun processSamples(
        interleavedSamples: FloatArray,
        sampleCount: Int = interleavedSamples.size
    ) = coroutineScope {
        if (sampleCount <= 0) return@coroutineScope

        val source: FloatArray
        val totalFloats: Int
        if (leftoverFloats.isNotEmpty()) {
            totalFloats = leftoverFloats.size + sampleCount
            source = FloatArray(totalFloats)
            leftoverFloats.copyInto(source)
            interleavedSamples.copyInto(source, leftoverFloats.size, 0, sampleCount)
        } else {
            source = interleavedSamples
            totalFloats = sampleCount
        }

        val completeFrames = totalFloats / channelCount
        val usedFloats = completeFrames * channelCount

        leftoverFloats = if (usedFloats < totalFloats) {
            source.copyOfRange(usedFloats, totalFloats)
        } else {
            FloatArray(0)
        }

        if (completeFrames == 0) return@coroutineScope

        if (channelCount == 1) {
            processChannelFloats(0, source, completeFrames)
        } else {
            val jobs = (1 until channelCount).map { ch ->
                async(Dispatchers.Default) {
                    processChannelFloats(ch, source, completeFrames)
                }
            }
            processChannelFloats(0, source, completeFrames)
            jobs.awaitAll()
        }

        aggregateOverallBlocks()
    }

    /**
     * Fast path for interleaved 16-bit signed PCM directly from MediaCodec or WAV streams.
     * Bit-identical to converting each Short via `sample.toFloat() / 32768.0f` before `.toDouble()`.
     */
    suspend fun processPcm16(interleavedPcm16: ShortArray, sampleCount: Int = interleavedPcm16.size) = coroutineScope {
        if (sampleCount <= 0) return@coroutineScope

        val source: ShortArray
        val totalShorts: Int
        if (leftoverShorts.isNotEmpty()) {
            totalShorts = leftoverShorts.size + sampleCount
            source = ShortArray(totalShorts)
            leftoverShorts.copyInto(source)
            interleavedPcm16.copyInto(source, leftoverShorts.size, 0, sampleCount)
        } else {
            source = interleavedPcm16
            totalShorts = sampleCount
        }

        val completeFrames = totalShorts / channelCount
        val usedShorts = completeFrames * channelCount

        leftoverShorts = if (usedShorts < totalShorts) {
            source.copyOfRange(usedShorts, totalShorts)
        } else {
            ShortArray(0)
        }

        if (completeFrames == 0) return@coroutineScope

        if (channelCount == 1) {
            processChannelPcm16(0, source, completeFrames)
        } else {
            val jobs = (1 until channelCount).map { ch ->
                async(Dispatchers.Default) {
                    processChannelPcm16(ch, source, completeFrames)
                }
            }
            processChannelPcm16(0, source, completeFrames)
            jobs.awaitAll()
        }

        aggregateOverallBlocks()
    }

    // ── Per-Channel L1-Tiled Fused DSP Core ───────────────────────────────────

    private fun processChannelFloats(ch: Int, source: FloatArray, completeFrames: Int) {
        if (useSubBlockAccum) {
            processChannelFloatsFused(ch, source, completeFrames)
            return
        }

        val tile = tileBufs[ch]
        val stride = channelCount
        var frameOffset = 0

        while (frameOffset < completeFrames) {
            val tileLen = min(TILE_FRAMES, completeFrames - frameOffset)
            var tileMaxAbs = 0.0
            var srcIdx = frameOffset * stride + ch
            var i = 0
            while (i < tileLen) {
                val v = source[srcIdx].toDouble()
                tile[i] = v
                val a = abs(v)
                if (a > tileMaxAbs) tileMaxAbs = a
                srcIdx += stride
                i++
            }

            truePeakDetector.processChannel(ch, tile, tileLen, tileMaxAbs)
            processFusedFallback(ch, tile, tileLen)
            frameOffset += tileLen
        }
    }

    /**
     * Single-pass fused deinterleave -> tileMaxAbs -> DF2T K-weighting -> 100ms sub-block sumSq,
     * followed by tile-level skipped TruePeak detection. Reads source once with zero second tile pass.
     */
    private fun processChannelFloatsFused(ch: Int, source: FloatArray, completeFrames: Int) {
        val tile = tileBufs[ch]
        val stride = channelCount

        val st1 = f1State[ch]
        var z1_1 = st1[0]; var z1_2 = st1[1]
        val st2 = f2State[ch]
        var z2_1 = st2[0]; var z2_2 = st2[1]

        val b1_0 = f1b0; val b1_1 = f1b1; val b1_2 = f1b2
        val a1_1 = f1a1; val a1_2 = f1a2
        val b2_0 = f2b0; val b2_1 = f2b1; val b2_2 = f2b2
        val a2_1 = f2a1; val a2_2 = f2a2

        val ring = subBlockRings[ch]
        var completed = subBlockCompleted[ch]
        var curSum = curSubSumSq[ch]
        var curCnt = curSubCount[ch]
        val step = stepSize
        val invBlock = invBlockSize
        val chPowers = channelPowers400ms[ch]

        var frameOffset = 0
        var srcIdx = ch
        while (frameOffset < completeFrames) {
            val tileLen = min(TILE_FRAMES, completeFrames - frameOffset)
            var tileMaxAbs = 0.0
            var i = 0
            while (i < tileLen) {
                val segLen = min(tileLen - i, step - curCnt)
                val end = i + segLen
                while (i < end) {
                    val xn = source[srcIdx].toDouble()
                    srcIdx += stride
                    tile[i] = xn
                    val a = abs(xn)
                    if (a > tileMaxAbs) tileMaxAbs = a

                    val y1 = b1_0 * xn + z1_1
                    z1_1 = b1_1 * xn - a1_1 * y1 + z1_2
                    z1_2 = b1_2 * xn - a1_2 * y1

                    val y2 = b2_0 * y1 + z2_1
                    z2_1 = b2_1 * y1 - a2_1 * y2 + z2_2
                    z2_2 = b2_2 * y1 - a2_2 * y2

                    curSum += y2 * y2
                    i++
                }
                curCnt += segLen
                if (curCnt == step) {
                    ring[completed and 3] = curSum
                    completed++
                    curSum = 0.0
                    curCnt = 0
                    if (completed >= 4) {
                        chPowers.add((ring[0] + ring[1] + ring[2] + ring[3]) * invBlock)
                    }
                }
            }
            truePeakDetector.processChannel(ch, tile, tileLen, tileMaxAbs)
            frameOffset += tileLen
        }

        st1[0] = z1_1; st1[1] = z1_2
        st2[0] = z2_1; st2[1] = z2_2
        subBlockCompleted[ch] = completed
        curSubSumSq[ch] = curSum
        curSubCount[ch] = curCnt
    }

    private fun processChannelPcm16(ch: Int, source: ShortArray, completeFrames: Int) {
        if (useSubBlockAccum) {
            processChannelPcm16Fused(ch, source, completeFrames)
            return
        }

        val tile = tileBufs[ch]
        val stride = channelCount
        val scale = INV_32768
        var frameOffset = 0

        while (frameOffset < completeFrames) {
            val tileLen = min(TILE_FRAMES, completeFrames - frameOffset)
            var tileMaxInt = 0
            var srcIdx = frameOffset * stride + ch
            var i = 0
            while (i < tileLen) {
                val s = source[srcIdx].toInt()
                tile[i] = s.toDouble() * scale
                val a = if (s < 0) -s else s
                if (a > tileMaxInt) tileMaxInt = a
                srcIdx += stride
                i++
            }

            truePeakDetector.processChannel(ch, tile, tileLen, tileMaxInt.toDouble() * scale)
            processFusedFallback(ch, tile, tileLen)
            frameOffset += tileLen
        }
    }

    private fun processChannelPcm16Fused(ch: Int, source: ShortArray, completeFrames: Int) {
        val tile = tileBufs[ch]
        val stride = channelCount
        val scale = INV_32768

        val st1 = f1State[ch]
        var z1_1 = st1[0]; var z1_2 = st1[1]
        val st2 = f2State[ch]
        var z2_1 = st2[0]; var z2_2 = st2[1]

        val b1_0 = f1b0; val b1_1 = f1b1; val b1_2 = f1b2
        val a1_1 = f1a1; val a1_2 = f1a2
        val b2_0 = f2b0; val b2_1 = f2b1; val b2_2 = f2b2
        val a2_1 = f2a1; val a2_2 = f2a2

        val ring = subBlockRings[ch]
        var completed = subBlockCompleted[ch]
        var curSum = curSubSumSq[ch]
        var curCnt = curSubCount[ch]
        val step = stepSize
        val invBlock = invBlockSize
        val chPowers = channelPowers400ms[ch]

        var frameOffset = 0
        var srcIdx = ch
        while (frameOffset < completeFrames) {
            val tileLen = min(TILE_FRAMES, completeFrames - frameOffset)
            var tileMaxInt = 0
            var i = 0
            while (i < tileLen) {
                val segLen = min(tileLen - i, step - curCnt)
                val end = i + segLen
                while (i < end) {
                    val s = source[srcIdx].toInt()
                    srcIdx += stride
                    val a = if (s < 0) -s else s
                    if (a > tileMaxInt) tileMaxInt = a
                    val xn = s.toDouble() * scale
                    tile[i] = xn

                    val y1 = b1_0 * xn + z1_1
                    z1_1 = b1_1 * xn - a1_1 * y1 + z1_2
                    z1_2 = b1_2 * xn - a1_2 * y1

                    val y2 = b2_0 * y1 + z2_1
                    z2_1 = b2_1 * y1 - a2_1 * y2 + z2_2
                    z2_2 = b2_2 * y1 - a2_2 * y2

                    curSum += y2 * y2
                    i++
                }
                curCnt += segLen
                if (curCnt == step) {
                    ring[completed and 3] = curSum
                    completed++
                    curSum = 0.0
                    curCnt = 0
                    if (completed >= 4) {
                        chPowers.add((ring[0] + ring[1] + ring[2] + ring[3]) * invBlock)
                    }
                }
            }
            truePeakDetector.processChannel(ch, tile, tileLen, tileMaxInt.toDouble() * scale)
            frameOffset += tileLen
        }

        st1[0] = z1_1; st1[1] = z1_2
        st2[0] = z2_1; st2[1] = z2_2
        subBlockCompleted[ch] = completed
        curSubSumSq[ch] = curSum
        curSubCount[ch] = curCnt
    }

    /**
     * Exact overlap-buffer fallback for rare sample rates where blockSize != 4 * stepSize (e.g. 11025 Hz).
     */
    private fun processFusedFallback(ch: Int, tile: DoubleArray, tileLen: Int) {
        val st1 = f1State[ch]
        var z1_1 = st1[0]; var z1_2 = st1[1]

        val st2 = f2State[ch]
        var z2_1 = st2[0]; var z2_2 = st2[1]

        val b1_0 = f1b0; val b1_1 = f1b1; val b1_2 = f1b2
        val a1_1 = f1a1; val a1_2 = f1a2
        val b2_0 = f2b0; val b2_1 = f2b1; val b2_2 = f2b2
        val a2_1 = f2a1; val a2_2 = f2a2

        val ov = fallbackOverlap[ch]
        val ovLen = fallbackOverlapLen[ch]

        var i = 0
        while (i < tileLen) {
            val xn = tile[i]
            val y1 = b1_0 * xn + z1_1
            z1_1 = b1_1 * xn - a1_1 * y1 + z1_2
            z1_2 = b1_2 * xn - a1_2 * y1

            val y2 = b2_0 * y1 + z2_1
            z2_1 = b2_1 * y1 - a2_1 * y2 + z2_2
            z2_2 = b2_2 * y1 - a2_2 * y2

            ov[ovLen + i] = y2
            i++
        }

        st1[0] = z1_1; st1[1] = z1_2
        st2[0] = z2_1; st2[1] = z2_2

        val totalLen = ovLen + tileLen
        val chPowers = channelPowers400ms[ch]
        var pos = 0
        while (pos + blockSize <= totalLen) {
            var sumSq = 0.0
            val end = pos + blockSize
            var k = pos
            while (k < end) {
                val v = ov[k]
                sumSq += v * v
                k++
            }
            chPowers.add(sumSq * invBlockSize)
            pos += stepSize
        }

        val remaining = totalLen - pos
        if (remaining > 0 && pos > 0) {
            ov.copyInto(ov, destinationOffset = 0, startIndex = pos, endIndex = totalLen)
        }
        fallbackOverlapLen[ch] = remaining
    }

    private fun aggregateOverallBlocks() {
        val oldBlocks = powers400ms.size
        val newBlocks = channelPowers400ms[0].size
        for (i in oldBlocks until newBlocks) {
            var weightedSum = 0.0
            for (ch in 0 until channelCount) {
                weightedSum += channelPowers400ms[ch].get(i) * weights[ch]
            }
            powers400ms.add(weightedSum)
        }
    }

    // ── Final metrics ─────────────────────────────────────────────────────────

    fun calculateMetrics(): LufsMetrics {
        val chPowers = Array(channelCount) { ch -> channelPowers400ms[ch].toDoubleArray() }
        val overallPowers = powers400ms.toDoubleArray()
        val tpPerCh = truePeakDetector.getTruePeakDb()
        val spPerCh = truePeakDetector.getSamplePeakDb()
        return buildFinalMetrics(overallPowers, chPowers, tpPerCh, spPerCh)
    }

    /**
     * Computes final [LufsMetrics] from per-channel 400 ms block powers and linear peaks
     * produced by the native C++ DSP core, reusing the exact same gating, histogram,
     * short-term, and channel-weighting logic as [calculateMetrics].
     */
    fun calculateMetricsFromNative(
        chPowers: Array<DoubleArray>,
        truePeakLin: DoubleArray,
        samplePeakLin: DoubleArray
    ): LufsMetrics {
        val numBlocks = if (chPowers.isNotEmpty()) chPowers[0].size else 0
        if (numBlocks == 0) return emptyMetrics()

        val overallPowers = DoubleArray(numBlocks)
        for (i in 0 until numBlocks) {
            var weightedSum = 0.0
            for (ch in 0 until channelCount) {
                weightedSum += chPowers[ch][i] * weights[ch]
            }
            overallPowers[i] = weightedSum
        }

        val tpPerCh = DoubleArray(channelCount) { ch ->
            val v = truePeakLin.getOrElse(ch) { 0.0 }
            if (v > 0.0) 20.0 * log10(v) else Double.NEGATIVE_INFINITY
        }
        val spPerCh = DoubleArray(channelCount) { ch ->
            val v = samplePeakLin.getOrElse(ch) { 0.0 }
            if (v > 0.0) 20.0 * log10(v) else Double.NEGATIVE_INFINITY
        }
        return buildFinalMetrics(overallPowers, chPowers, tpPerCh, spPerCh)
    }

    private fun buildFinalMetrics(
        powers: DoubleArray,
        chPowers: Array<DoubleArray>,
        tpPerCh: DoubleArray,
        spPerCh: DoubleArray
    ): LufsMetrics {
        if (powers.isEmpty()) return emptyMetrics()

        val (integrated, relThreshold) = computeGatedLoudnessWithThreshold(powers)
        val momentary = computeMomentaryMax(powers)
        val stValues = computeShortTermValues(powers)
        val shortTerm = if (stValues.isNotEmpty()) stValues.max() else integrated
        val shortTermTimeline = FloatArray(stValues.size) { stValues[it].toFloat() }
        val histogram = buildHistogram(stValues)
        val minval = histogram.firstOrNull()?.rangeStartDb ?: -70
        val maxval = histogram.lastOrNull()?.rangeStartDb ?: 0
        val lra = computeLra(stValues)

        val tpDb = tpPerCh.max()
        val samplePeakDb = spPerCh.max()

        val channelMetrics = List(channelCount) { ch ->
            val cp = chPowers[ch]
            val chIntegrated = computeGatedLoudness(cp)
            val chMomentary = computeMomentaryMax(cp)
            val chStValues = computeShortTermValues(cp)
            val chShortTerm = if (chStValues.isNotEmpty()) chStValues.max() else chIntegrated

            ChannelLoudness(
                channelName = channelList.getOrNull(ch)?.name ?: "Ch ${ch + 1}",
                integrated = chIntegrated,
                truePeak = tpPerCh[ch],
                shortTerm = chShortTerm,
                momentary = chMomentary,
                samplePeak = spPerCh[ch],
                isUsedInLufs = weights[ch] > 0.0,
                lufsWeight = weights[ch].toFloat()
            )
        }

        val lrShift = if (channelCount >= 2 && chPowers[0].isNotEmpty() && chPowers[1].isNotEmpty()) {
            computeGatedLoudness(chPowers[1]) - computeGatedLoudness(chPowers[0])
        } else {
            0.0
        }

        return LufsMetrics(
            integrated = integrated,
            truePeak = tpDb,
            shortTerm = shortTerm,
            momentary = momentary,
            dynamicRange = lra,
            plr = tpDb - integrated,
            psr = tpDb - shortTerm,
            relativeThreshold = relThreshold,
            samplePeak = samplePeakDb,
            leftRightShift = lrShift,
            channelMetrics = channelMetrics,
            shortTermHistogram = histogram,
            shortTermTimeline = shortTermTimeline,
            shortTermStepSeconds = 0.1,
            shortTermStartOffsetSeconds = 1.5,
            histogramMin = minval,
            histogramMax = maxval,
            duration = 0.0
        )
    }

    fun calculateLrShift(): Double {
        if (channelCount < 2) return 0.0
        val leftPowers = channelPowers400ms[0].toDoubleArray()
        val rightPowers = channelPowers400ms[1].toDoubleArray()
        if (leftPowers.isEmpty() || rightPowers.isEmpty()) return 0.0
        return computeGatedLoudness(rightPowers) - computeGatedLoudness(leftPowers)
    }

    private fun computeGatedLoudness(powers: DoubleArray): Double = computeGatedLoudnessWithThreshold(powers).first

    private fun computeGatedLoudnessWithThreshold(powers: DoubleArray): Pair<Double, Double> {
        if (powers.isEmpty()) return Pair(-70.0, -70.0)

        val blockLoudness = DoubleArray(powers.size) { -0.691 + 10.0 * log10(powers[it] + 1e-12) }

        var absCount = 0
        var absSum = 0.0
        for (i in powers.indices) {
            if (blockLoudness[i] > -70.0) {
                absSum += powers[i]
                absCount++
            }
        }
        if (absCount == 0) return Pair(-70.0, -70.0)

        val relThreshold = -0.691 + 10.0 * log10(absSum / absCount + 1e-12) - 10.0

        var relCount = 0
        var relSum = 0.0
        for (i in powers.indices) {
            val l = blockLoudness[i]
            if (l > relThreshold && l > -70.0) {
                relSum += powers[i]
                relCount++
            }
        }
        if (relCount == 0) return Pair(-70.0, relThreshold)

        val integrated = -0.691 + 10.0 * log10(relSum / relCount + 1e-12)
        return Pair(integrated, relThreshold)
    }

    private fun computeMomentaryMax(powers: DoubleArray): Double {
        if (powers.isEmpty()) return -70.0
        return powers.maxOf { -0.691 + 10.0 * log10(it + 1e-12) }
    }

    private fun computeShortTermValues(powers: DoubleArray): DoubleArray {
        val stWindow = 30
        if (powers.size < stWindow) return DoubleArray(0)

        val stCount = powers.size - stWindow + 1
        val lSt = DoubleArray(stCount)

        var sum = 0.0
        for (i in 0 until stWindow) sum += powers[i]
        lSt[0] = -0.691 + 10.0 * log10(sum / stWindow + 1e-12)

        for (i in 1 until stCount) {
            sum += powers[i + stWindow - 1] - powers[i - 1]
            lSt[i] = -0.691 + 10.0 * log10(sum.coerceAtLeast(0.0) / stWindow + 1e-12)
        }
        return lSt
    }

    private fun computeLra(stValues: DoubleArray): Double {
        if (stValues.isEmpty()) return 0.0
        // Primitive copy + in-place sort avoids boxing every Double into List<Double>
        val sorted = stValues.copyOf()
        sorted.sort()
        val hi = sorted[(sorted.size * 0.95).toInt().coerceAtMost(sorted.lastIndex)]
        val lo = sorted[(sorted.size * 0.10).toInt()]
        return hi - lo
    }

    private fun buildHistogram(stValues: DoubleArray): List<HistogramBucket> {
        if (stValues.isEmpty()) return emptyList()

        val buckets = mutableMapOf<Int, Int>()
        for (v in stValues) {
            if (v > -70.0) {
                val key = floor(v * 10).toInt()
                buckets[key] = (buckets[key] ?: 0) + 1
            }
        }
        if (buckets.isEmpty()) return emptyList()

        val minKey = buckets.keys.min()
        val maxKey = buckets.keys.max()
        return (minKey..maxKey).map { key -> HistogramBucket(key, buckets[key] ?: 0) }
    }

    private fun emptyMetrics() = LufsMetrics(
        integrated = -70.0,
        truePeak = -70.0,
        shortTerm = -70.0,
        momentary = -70.0,
        dynamicRange = 0.0,
        plr = 0.0,
        psr = 0.0,
        relativeThreshold = -70.0,
        samplePeak = -70.0,
        leftRightShift = 0.0,
        channelMetrics = emptyList(),
        shortTermHistogram = emptyList(),
        histogramMin = -70,
        histogramMax = 30,
        duration = 0.0
    )
}
