package com.pidog.lufstracer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LufsHistogramMathTest {

    @Test
    fun fromBuckets_trimsSparseOutliersAndIdentifiesPeak() {
        // 10-minute file (600s) -> minCount = 5
        val buckets = (-250..-100).map { db10 ->
            val count = when {
                db10 == -250 || db10 == -100 -> 2 // sparse outliers below minCount=5
                db10 == -142 -> 120               // mode / peak
                db10 in -200..-120 -> 20
                else -> 0
            }
            HistogramBucket(rangeStartDb = db10, count = count)
        }

        val data = LufsHistogramData.fromBuckets(
            histogram = buckets,
            duration = 600.0,
            integratedLufs = -14.5,
            stepSeconds = 0.1
        )

        assertNotNull(data)
        data!!
        assertEquals(-20.0, data.minDb, 1e-6)
        assertEquals(-11.9, data.maxDb, 1e-6)
        assertEquals(-14.2, data.peakDb, 1e-6)
        assertEquals(120, data.maxCount)
        assertTrue("Y-axis maxPercent should exceed peakPercent for pill headroom", data.yBounds.maxPercent > data.peakPercent)
        assertTrue("maxZoom should allow zooming into 81-bucket histogram", data.maxZoom > 1.0f)
    }

    @Test
    fun fromBuckets_fallsBackToNonZeroForShortClips() {
        // Every bucket has count == 1 (none > minCount=1)
        val buckets = listOf(
            HistogramBucket(-180, 0),
            HistogramBucket(-179, 1),
            HistogramBucket(-178, 1),
            HistogramBucket(-177, 0)
        )

        val data = LufsHistogramData.fromBuckets(
            histogram = buckets,
            duration = 5.0,
            integratedLufs = -17.9,
            stepSeconds = 0.1
        )

        assertNotNull(data)
        data!!
        assertEquals(2, data.buckets.size)
        assertEquals(-17.9, data.minDb, 1e-6)
        assertEquals(1.0f, data.maxZoom, 1e-6f)
    }

    @Test
    fun fromBuckets_returnsNullForEmptyOrAllZero() {
        assertNull(LufsHistogramData.fromBuckets(emptyList(), duration = 10.0, integratedLufs = -14.0))
        assertNull(
            LufsHistogramData.fromBuckets(
                listOf(HistogramBucket(-200, 0), HistogramBucket(-199, 0)),
                duration = 10.0,
                integratedLufs = -70.0
            )
        )
    }

    @Test
    fun inspectAtDb_returnsExactBucketDurationAndPercentage() {
        val buckets = listOf(
            HistogramBucket(-160, 10),
            HistogramBucket(-159, 40),
            HistogramBucket(-158, 50)
        )
        val data = LufsHistogramData.fromBuckets(
            histogram = buckets,
            duration = 10.0,
            integratedLufs = -15.8,
            stepSeconds = 0.1
        )!!

        val reading = data.inspectAtDb(-15.85)
        assertNotNull(reading)
        reading!!
        assertEquals(-15.9, reading.lufsDb, 1e-6)
        assertEquals(40, reading.count)
        assertEquals(4.0, reading.durationSeconds, 1e-6)
        assertEquals(40.0, reading.percentage, 1e-6)

        // Clamping beyond bounds stays within first/last bucket
        assertEquals(-16.0, data.inspectAtDb(-50.0)!!.lufsDb, 1e-6)
        assertEquals(-15.8, data.inspectAtDb(0.0)!!.lufsDb, 1e-6)
    }

    @Test
    fun dbTicksAndFormatters_handleZoomedAndFullRanges() {
        val fullTicks = computeDbTicks(-30.0, -6.0, maxTicks = 6)
        assertTrue(fullTicks.ticks.size in 4..7)
        assertEquals("-15", formatDbTick(-15.0, fullTicks.stepDb))

        val zoomedTicks = computeDbTicks(-15.0, -13.0, maxTicks = 6)
        assertTrue(zoomedTicks.stepDb <= 0.5)
        assertEquals("-14.5", formatDbTick(-14.5, zoomedTicks.stepDb))
        assertEquals("0.0", formatDbTick(-0.0, 0.5))

        assertEquals("4.2s", formatHistogramDuration(4.2))
        assertEquals("2m 5s", formatHistogramDuration(125.0))
        assertEquals("1h 2m", formatHistogramDuration(3720.0))
    }
}
