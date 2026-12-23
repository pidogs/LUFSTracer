package com.pidog.lufstracer

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class HistogramYAxisBounds(
    val maxPercent: Double,
    val gridStepPercent: Double,
    val ticks: List<Double>
)

data class HistogramReading(
    val bucket: HistogramBucket,
    val lufsDb: Double,
    val count: Int,
    val durationSeconds: Double,
    val percentage: Double
)

/**
 * Trimmed Short-Term LUFS histogram model with percentage Y-axis bounds,
 * adaptive zoom limits, and O(1) bucket inspection for interactive scrubbing.
 */
class LufsHistogramData private constructor(
    val buckets: List<HistogramBucket>,
    val totalCount: Long,
    val maxCount: Int,
    val peakIndex: Int,
    val stepSeconds: Double,
    val integratedLufs: Double
) {
    val firstRangeStartDb: Int = buckets.first().rangeStartDb
    val lastRangeStartDb: Int = buckets.last().rangeStartDb

    /** Left edge of first bucket in LUFS (e.g. -24.0). */
    val minDb: Double = firstRangeStartDb / 10.0

    /** Right edge of last bucket in LUFS (e.g. -8.9 for last bucket -90). */
    val maxDb: Double = (lastRangeStartDb + 1) / 10.0

    val spanDb: Double = (maxDb - minDb).coerceAtLeast(0.1)

    val peakBucket: HistogramBucket = buckets[peakIndex]
    val peakDb: Double = peakBucket.rangeStartDb / 10.0
    val peakCenterDb: Double = (peakBucket.rangeStartDb + 0.5) / 10.0

    val peakPercent: Double = if (totalCount > 0L) {
        maxCount.toDouble() * 100.0 / totalCount.toDouble()
    } else {
        0.0
    }

    val yBounds: HistogramYAxisBounds = computeHistogramYBounds(peakPercent)

    val maxZoom: Float
        get() {
            val count = buckets.size
            if (count <= 5) return 1f
            val minVisibleBuckets = min(20.0, max(5.0, count * 0.25))
            return max(1.0, count / minVisibleBuckets).toFloat()
        }

    fun bucketPercent(bucket: HistogramBucket): Double {
        if (totalCount <= 0L) return 0.0
        return bucket.count.toDouble() * 100.0 / totalCount.toDouble()
    }

    fun inspectAtDb(db: Double): HistogramReading? {
        if (buckets.isEmpty()) return null
        val clampedDb = db.coerceIn(minDb, maxDb - 1e-6)
        val rawIdx = floor((clampedDb - minDb) * 10.0).toInt()
        val idx = rawIdx.coerceIn(0, buckets.lastIndex)
        val bucket = buckets[idx]
        return HistogramReading(
            bucket = bucket,
            lufsDb = bucket.rangeStartDb / 10.0,
            count = bucket.count,
            durationSeconds = bucket.count * stepSeconds,
            percentage = bucketPercent(bucket)
        )
    }

    companion object {
        fun fromMetrics(metrics: LufsMetrics): LufsHistogramData? {
            return fromBuckets(
                histogram = metrics.shortTermHistogram,
                duration = metrics.duration,
                integratedLufs = metrics.integrated,
                stepSeconds = if (metrics.shortTermStepSeconds > 0.0) metrics.shortTermStepSeconds else 0.1
            )
        }

        fun fromBuckets(
            histogram: List<HistogramBucket>,
            duration: Double,
            integratedLufs: Double,
            stepSeconds: Double = 0.1
        ): LufsHistogramData? {
            if (histogram.isEmpty()) return null

            val minCount = (duration / 120.0).toInt().coerceAtLeast(1)
            var startIndex = histogram.indexOfFirst { it.count > minCount }
            var endIndex = histogram.indexOfLast { it.count > minCount }

            // Fallback for short clips where every bucket has count == 1
            if (startIndex < 0 || endIndex < 0) {
                startIndex = histogram.indexOfFirst { it.count > 0 }
                endIndex = histogram.indexOfLast { it.count > 0 }
            }
            if (startIndex < 0 || endIndex < 0 || startIndex > endIndex) return null

            val trimmed = histogram.subList(startIndex, endIndex + 1)
            if (trimmed.isEmpty()) return null

            var total = 0L
            for (b in histogram) {
                if (b.count > 0) total += b.count
            }
            if (total <= 0L) return null

            var maxCount = 0
            var peakIndex = 0
            for (i in trimmed.indices) {
                val c = trimmed[i].count
                if (c > maxCount) {
                    maxCount = c
                    peakIndex = i
                }
            }
            if (maxCount <= 0) return null

            return LufsHistogramData(
                buckets = trimmed,
                totalCount = total,
                maxCount = maxCount,
                peakIndex = peakIndex,
                stepSeconds = if (stepSeconds > 0.0) stepSeconds else 0.1,
                integratedLufs = integratedLufs
            )
        }
    }
}

private val NICE_PERCENT_STEPS = doubleArrayOf(
    0.05, 0.1, 0.2, 0.25, 0.5, 1.0, 2.0, 2.5, 5.0, 10.0, 20.0, 25.0, 50.0
)

fun computeHistogramYBounds(peakPercent: Double): HistogramYAxisBounds {
    val safePeak = peakPercent.coerceAtLeast(0.1)
    // Add ~18% headroom above tallest bar so top indicator pills stay clear of bars
    val targetMax = (safePeak * 1.18).coerceAtMost(100.0)
    val step = NICE_PERCENT_STEPS.firstOrNull { targetMax / it <= 4.5 }
        ?: NICE_PERCENT_STEPS.last()
    val snappedMax = (ceil(targetMax / step) * step).coerceAtMost(100.0).coerceAtLeast(step)

    val ticks = mutableListOf<Double>()
    var t = 0.0
    while (t <= snappedMax + 1e-6) {
        ticks.add(t)
        t += step
    }

    return HistogramYAxisBounds(
        maxPercent = snappedMax,
        gridStepPercent = step,
        ticks = ticks
    )
}

private val NICE_DB_STEPS = doubleArrayOf(
    0.2, 0.5, 1.0, 2.0, 3.0, 5.0, 10.0, 15.0, 20.0
)

data class DbAxisTicks(
    val stepDb: Double,
    val ticks: List<Double>
)

fun computeDbTicks(
    viewMinDb: Double,
    viewMaxDb: Double,
    maxTicks: Int
): DbAxisTicks {
    val span = viewMaxDb - viewMinDb
    if (span <= 0.0 || maxTicks <= 0) return DbAxisTicks(1.0, emptyList())

    val step = NICE_DB_STEPS.firstOrNull { span / it <= maxTicks }
        ?: NICE_DB_STEPS.last()

    val firstTick = ceil(viewMinDb / step) * step
    val ticks = mutableListOf<Double>()
    var t = firstTick
    while (t <= viewMaxDb + 1e-6) {
        // Avoid -0.0 formatting artifacts
        val normalized = if (kotlin.math.abs(t) < 1e-6) 0.0 else t
        ticks.add(normalized)
        t += step
    }
    return DbAxisTicks(stepDb = step, ticks = ticks)
}

fun formatDbTick(db: Double, stepDb: Double): String {
    val normalized = if (kotlin.math.abs(db) < 1e-6) 0.0 else db
    return if (stepDb < 1.0) {
        "%.1f".format(normalized)
    } else {
        "${normalized.roundToInt()}"
    }
}

fun formatPercentTick(percent: Double, stepPercent: Double): String {
    return when {
        percent < 1e-6 -> "0"
        stepPercent < 0.1 -> "%.2f".format(percent)
        stepPercent < 1.0 -> "%.1f".format(percent)
        else -> "${percent.roundToInt()}"
    }
}

fun formatHistogramDuration(seconds: Double): String {
    val clamped = seconds.coerceAtLeast(0.0)
    return when {
        clamped < 60.0 -> "${"%.1f".format(clamped)}s"
        clamped < 3600.0 -> {
            val totalSec = clamped.roundToInt()
            val mins = totalSec / 60
            val secs = totalSec % 60
            "${mins}m ${secs}s"
        }
        else -> {
            val totalSec = clamped.roundToInt()
            val hours = totalSec / 3600
            val mins = (totalSec % 3600) / 60
            "${hours}h ${mins}m"
        }
    }
}
