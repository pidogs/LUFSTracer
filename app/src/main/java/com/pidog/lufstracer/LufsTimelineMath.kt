package com.pidog.lufstracer

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

data class YAxisBounds(
    val minDb: Float,
    val maxDb: Float,
    val gridStepDb: Float,
    val ticks: List<Float>
)

data class TimelinePoint(
    val timeSec: Double,
    val lufs: Float
)

data class EnvelopeBin(
    val timeSec: Double,
    val minLufs: Float,
    val maxLufs: Float,
    val avgLufs: Float
)

sealed class TimelineRenderData {
    data class ExactPoints(val points: List<TimelinePoint>) : TimelineRenderData()
    data class Envelope(val bins: List<EnvelopeBin>) : TimelineRenderData()
}

data class CrosshairReading(
    val timeSec: Double,
    val exactLufs: Float,
    val rangeMinLufs: Float? = null,
    val rangeMaxLufs: Float? = null
)

/**
 * Precomputed Short-Term LUFS time series with O(1) prefix-sum energy lookups
 * and smart Y-axis bounds so 60–90+ minute files zoom and pan at 60+ fps.
 */
class LufsTimelineSeries(
    val samples: FloatArray,
    val stepSeconds: Double,
    val startOffsetSeconds: Double,
    val totalDurationSeconds: Double,
    val integratedLufs: Double
) {
    private val prefixPower: DoubleArray = DoubleArray(samples.size + 1)
    val yBounds: YAxisBounds

    init {
        var acc = 0.0
        for (i in samples.indices) {
            val clamped = samples[i].coerceAtLeast(-70f).toDouble()
            acc += 10.0.pow(clamped / 10.0)
            prefixPower[i + 1] = acc
        }
        yBounds = computeSmartYBounds(samples, integratedLufs)
    }

    fun yBoundsForTarget(targetLufs: Float?): YAxisBounds {
        if (targetLufs == null) return yBounds
        return computeSmartYBounds(samples, integratedLufs, targetLufs = targetLufs)
    }

    val effectiveDurationSeconds: Double
        get() {
            val inferred = if (samples.isEmpty()) 0.0 else startOffsetSeconds + (samples.size - 1) * stepSeconds + startOffsetSeconds
            return max(totalDurationSeconds, inferred).coerceAtLeast(1.0)
        }

    val maxZoom: Float
        get() {
            val dur = effectiveDurationSeconds
            val minVisible = min(15.0, max(3.0, dur * 0.25))
            return max(1.0, dur / minVisible).toFloat()
        }

    fun timeOfIndex(index: Int): Double = startOffsetSeconds + index * stepSeconds

    fun indexForTime(timeSec: Double): Int {
        if (samples.isEmpty()) return -1
        val raw = ((timeSec - startOffsetSeconds) / stepSeconds).roundToInt()
        return raw.coerceIn(0, samples.lastIndex)
    }

    fun computeRenderData(
        viewStartSec: Double,
        viewEndSec: Double,
        maxBins: Int
    ): TimelineRenderData {
        if (samples.isEmpty() || viewEndSec <= viewStartSec || maxBins <= 0) {
            return TimelineRenderData.ExactPoints(emptyList())
        }

        val clampedMaxBins = maxBins.coerceIn(32, 900)
        val rawStartIdx = floor((viewStartSec - startOffsetSeconds) / stepSeconds).toInt()
        val rawEndIdx = ceil((viewEndSec - startOffsetSeconds) / stepSeconds).toInt()

        val firstIdx = rawStartIdx.coerceIn(0, samples.lastIndex)
        val lastIdx = rawEndIdx.coerceIn(0, samples.lastIndex)
        val visibleCount = (lastIdx - firstIdx + 1).coerceAtLeast(0)

        if (visibleCount <= clampedMaxBins) {
            val lo = (firstIdx - 1).coerceAtLeast(0)
            val hi = (lastIdx + 1).coerceAtMost(samples.lastIndex)
            val points = ArrayList<TimelinePoint>(hi - lo + 1)
            for (i in lo..hi) {
                points.add(TimelinePoint(timeOfIndex(i), samples[i]))
            }
            return TimelineRenderData.ExactPoints(points)
        }

        val viewSpan = viewEndSec - viewStartSec
        val binDuration = viewSpan / clampedMaxBins
        val bins = ArrayList<EnvelopeBin>(clampedMaxBins)

        for (b in 0 until clampedMaxBins) {
            val t0 = viewStartSec + b * binDuration
            val t1 = t0 + binDuration

            val s0 = ceil((t0 - startOffsetSeconds) / stepSeconds).toInt().coerceIn(0, samples.size)
            val s1 = ceil((t1 - startOffsetSeconds) / stepSeconds).toInt().coerceIn(0, samples.size)

            if (s0 >= s1) continue

            var minV = Float.POSITIVE_INFINITY
            var maxV = Float.NEGATIVE_INFINITY
            for (i in s0 until s1) {
                val v = samples[i]
                if (v < minV) minV = v
                if (v > maxV) maxV = v
            }

            val count = s1 - s0
            val meanPower = ((prefixPower[s1] - prefixPower[s0]) / count).coerceAtLeast(1e-7)
            val avgV = (10.0 * log10(meanPower)).toFloat().coerceIn(minV, maxV)

            bins.add(
                EnvelopeBin(
                    timeSec = (t0 + t1) * 0.5,
                    minLufs = minV,
                    maxLufs = maxV,
                    avgLufs = avgV
                )
            )
        }

        return TimelineRenderData.Envelope(bins)
    }

    fun inspectAtTime(timeSec: Double, visibleSpanSeconds: Double, plotWidthPx: Float): CrosshairReading? {
        if (samples.isEmpty()) return null
        val clampedTime = timeSec.coerceIn(0.0, effectiveDurationSeconds)
        val nearestIdx = indexForTime(clampedTime)
        if (nearestIdx < 0) return null

        val exactLufs = samples[nearestIdx]
        val secondsPerPixel = if (plotWidthPx > 1f) visibleSpanSeconds / plotWidthPx else 0.0
        val halfWindowSec = secondsPerPixel * 3.0 // ~6 px window under finger

        if (halfWindowSec >= stepSeconds * 2.0) {
            val lo = floor((clampedTime - halfWindowSec - startOffsetSeconds) / stepSeconds)
                .toInt().coerceIn(0, samples.lastIndex)
            val hi = ceil((clampedTime + halfWindowSec - startOffsetSeconds) / stepSeconds)
                .toInt().coerceIn(0, samples.lastIndex)
            if (hi > lo) {
                var minV = Float.POSITIVE_INFINITY
                var maxV = Float.NEGATIVE_INFINITY
                for (i in lo..hi) {
                    val v = samples[i]
                    if (v < minV) minV = v
                    if (v > maxV) maxV = v
                }
                return CrosshairReading(
                    timeSec = clampedTime,
                    exactLufs = exactLufs,
                    rangeMinLufs = minV,
                    rangeMaxLufs = maxV
                )
            }
        }

        return CrosshairReading(
            timeSec = clampedTime,
            exactLufs = exactLufs
        )
    }
}

fun computeSmartYBounds(
    samples: FloatArray,
    integratedLufs: Double,
    silenceFloorDb: Float = -60f,
    targetLufs: Float? = null
): YAxisBounds {
    val active = ArrayList<Float>(samples.size)
    for (v in samples) {
        if (v > silenceFloorDb && v.isFinite()) {
            active.add(v)
        }
    }

    if (active.isEmpty()) {
        val ticks = listOf(-70f, -60f, -50f, -40f, -30f, -20f, -10f)
        return YAxisBounds(minDb = -70f, maxDb = -10f, gridStepDb = 10f, ticks = ticks)
    }

    active.sort()
    val p02 = active[(active.size * 0.02).toInt().coerceIn(0, active.lastIndex)]
    val maxActive = active.last()
    val intFloat = integratedLufs.toFloat().coerceIn(-70f, 6f)

    val signalTop = max(maxActive, intFloat)
    var rawMax = signalTop + 2.0f
    if (signalTop <= -1.0f && rawMax > 0f) {
        rawMax = 0f
    }

    var rawMin = min(p02 - 3.0f, intFloat - 6.0f)
    if (targetLufs != null && targetLufs.isFinite()) {
        val clampedTarget = targetLufs.coerceIn(-70f, 0f)
        if (clampedTarget in (rawMin - 16f)..(rawMax + 16f)) {
            rawMax = max(rawMax, clampedTarget + 1.5f)
            rawMin = min(rawMin, clampedTarget - 1.5f)
            if (signalTop <= -1.0f && clampedTarget <= -1.0f && rawMax > 0f) {
                rawMax = 0f
            }
        }
    }

    if (rawMax - rawMin < 12f) {
        val deficit = 12f - (rawMax - rawMin)
        rawMin -= deficit * 0.7f
        rawMax += deficit * 0.3f
        if (signalTop <= -1.0f && rawMax > 0f) {
            rawMin -= rawMax
            rawMax = 0f
        }
    }

    rawMin = rawMin.coerceAtLeast(-70f)
    val rawSpan = (rawMax - rawMin).coerceAtLeast(6f)

    val candidateSteps = floatArrayOf(2f, 3f, 5f, 6f, 10f, 15f)
    val gridStep = candidateSteps.firstOrNull { rawSpan / it <= 6.5f } ?: 15f

    val snappedMin = (floor(rawMin / gridStep) * gridStep).coerceAtLeast(-70f)
    val snappedMax = ceil(rawMax / gridStep) * gridStep

    val ticks = mutableListOf<Float>()
    var t = snappedMin
    while (t <= snappedMax + 0.001f) {
        ticks.add(t)
        t += gridStep
    }

    return YAxisBounds(
        minDb = snappedMin,
        maxDb = snappedMax,
        gridStepDb = gridStep,
        ticks = ticks
    )
}

private val NICE_TIME_STEPS_SECONDS = doubleArrayOf(
    1.0, 2.0, 5.0, 10.0, 15.0, 30.0,
    60.0, 120.0, 300.0, 600.0, 900.0, 1200.0, 1800.0,
    3600.0, 7200.0
)

fun computeTimeTicks(
    viewStartSec: Double,
    viewEndSec: Double,
    maxTicks: Int
): List<Double> {
    val span = viewEndSec - viewStartSec
    if (span <= 0.0 || maxTicks <= 0) return emptyList()

    val step = NICE_TIME_STEPS_SECONDS.firstOrNull { span / it <= maxTicks }
        ?: NICE_TIME_STEPS_SECONDS.last()

    val firstTick = ceil(viewStartSec / step) * step
    val ticks = mutableListOf<Double>()
    var t = firstTick
    while (t <= viewEndSec + 1e-6) {
        ticks.add(t)
        t += step
    }
    return ticks
}

fun formatTimelineTimestamp(
    seconds: Double,
    totalDurationSeconds: Double,
    showTenths: Boolean = false
): String {
    val clamped = seconds.coerceAtLeast(0.0)
    val totalTenths = (clamped * 10.0).roundToInt()
    val tenths = totalTenths % 10
    val wholeSeconds = totalTenths / 10
    val hours = wholeSeconds / 3600
    val minutes = (wholeSeconds % 3600) / 60
    val secs = wholeSeconds % 60

    val useHours = totalDurationSeconds >= 3600.0 || hours > 0
    return when {
        useHours && showTenths -> String.format("%d:%02d:%02d.%d", hours, minutes, secs, tenths)
        useHours -> String.format("%d:%02d:%02d", hours, minutes, secs)
        showTenths -> String.format("%02d:%02d.%d", minutes, secs, tenths)
        else -> String.format("%02d:%02d", minutes, secs)
    }
}
