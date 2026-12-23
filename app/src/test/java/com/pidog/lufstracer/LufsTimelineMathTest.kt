package com.pidog.lufstracer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sin

class LufsTimelineMathTest {

    @Test
    fun smartYBounds_ignoresSilencePausesAndFitsActiveRange() {
        // 90-minute (54,000 samples at 0.1s) simulated podcast:
        // Speech around -18..-12 LUFS with periodic -70 LUFS silence gaps and one -9.5 LUFS spike
        val samples = FloatArray(54_000) { i ->
            when {
                i == 25_200 -> -9.5f    // peak spike
                i % 1000 < 50 -> -70.0f // 5% silence gaps
                else -> -16.0f + 3.0f * sin(i * 0.01).toFloat()
            }
        }

        val bounds = computeSmartYBounds(samples, integratedLufs = -16.0)

        assertTrue("Silence should be clipped above -40 LUFS, got ${bounds.minDb}", bounds.minDb >= -35f)
        assertTrue("Loudest peak (-9.5) must fit below maxDb, got ${bounds.maxDb}", bounds.maxDb >= -9.5f)
        assertTrue("Integrated (-16) must fall inside bounds", -16f in bounds.minDb..bounds.maxDb)
        assertTrue("Should generate reasonable grid tick count", bounds.ticks.size in 4..9)
    }

    @Test
    fun smartYBounds_handlesAllSilenceAndFlatSignals() {
        val silent = FloatArray(100) { -70f }
        val silentBounds = computeSmartYBounds(silent, integratedLufs = -70.0)
        assertEquals(-70f, silentBounds.minDb, 0.01f)
        assertEquals(-10f, silentBounds.maxDb, 0.01f)

        val flat = FloatArray(1000) { -14.0f }
        val flatBounds = computeSmartYBounds(flat, integratedLufs = -14.0)
        assertTrue("Minimum span should be >= 12 dB", flatBounds.maxDb - flatBounds.minDb >= 12f)
        assertTrue(-14f in flatBounds.minDb..flatBounds.maxDb)
    }

    @Test
    fun renderData_preservesSpikesInEnvelopeModeAndResolvesToExactPointsWhenZoomedIn() {
        // 90-minute file (54,000 samples at 0.1s step)
        val samples = FloatArray(54_000) { -18.0f }
        samples[27_000] = -6.0f  // loud spike at ~45 min
        samples[27_005] = -42.0f // quiet dip right next to it

        val series = LufsTimelineSeries(
            samples = samples,
            stepSeconds = 0.1,
            startOffsetSeconds = 1.5,
            totalDurationSeconds = 5400.0,
            integratedLufs = -18.0
        )

        // Zoomed all the way out: 54,000 samples into 300 bins -> Envelope mode
        val zoomedOut = series.computeRenderData(0.0, 5400.0, maxBins = 300)
        assertTrue(zoomedOut is TimelineRenderData.Envelope)
        val bins = (zoomedOut as TimelineRenderData.Envelope).bins
        assertTrue(bins.size in 250..300)

        // Verify neither the -6.0 spike nor the -42.0 dip was averaged away
        assertEquals(-6.0f, bins.maxOf { it.maxLufs }, 0.01f)
        assertEquals(-42.0f, bins.minOf { it.minLufs }, 0.01f)
        for (b in bins) {
            assertTrue("avg ${b.avgLufs} must be within [${b.minLufs}, ${b.maxLufs}]", b.avgLufs in b.minLufs..b.maxLufs)
        }

        // Zoomed in to a 20-second window around 2700s -> ExactPoints mode
        val zoomedIn = series.computeRenderData(2695.0, 2715.0, maxBins = 300)
        assertTrue(zoomedIn is TimelineRenderData.ExactPoints)
        val pts = (zoomedIn as TimelineRenderData.ExactPoints).points
        assertTrue(pts.any { it.lufs == -6.0f })
        assertTrue(pts.any { it.lufs == -42.0f })
    }

    @Test
    fun inspectAtTime_returnsRangeWhenZoomedOutAndExactWhenZoomedIn() {
        val samples = FloatArray(54_000) { -16.0f }
        samples[10_000] = -8.0f
        samples[10_010] = -28.0f

        val series = LufsTimelineSeries(
            samples = samples,
            stepSeconds = 0.1,
            startOffsetSeconds = 1.5,
            totalDurationSeconds = 5400.0,
            integratedLufs = -16.0
        )

        val t = series.timeOfIndex(10_005)
        val zoomedOutReading = series.inspectAtTime(t, visibleSpanSeconds = 5400.0, plotWidthPx = 800f)
        assertNotNull(zoomedOutReading)
        assertNotNull(zoomedOutReading!!.rangeMinLufs)
        assertNotNull(zoomedOutReading.rangeMaxLufs)
        assertEquals(-28.0f, zoomedOutReading.rangeMinLufs!!, 0.01f)
        assertEquals(-8.0f, zoomedOutReading.rangeMaxLufs!!, 0.01f)

        val zoomedInReading = series.inspectAtTime(t, visibleSpanSeconds = 15.0, plotWidthPx = 800f)
        assertNotNull(zoomedInReading)
        assertNull(zoomedInReading!!.rangeMinLufs)
        assertEquals(-16.0f, zoomedInReading.exactLufs, 0.01f)
    }

    @Test
    fun timeTicksAndFormatting_workForLongFilesAndZoomedWindows() {
        val ticks90Min = computeTimeTicks(0.0, 5400.0, maxTicks = 6)
        assertTrue(ticks90Min.size in 4..7)
        assertEquals("0:00:00", formatTimelineTimestamp(0.0, 5400.0))
        assertEquals("1:30:00", formatTimelineTimestamp(5400.0, 5400.0))
        assertEquals("1:12:05.3", formatTimelineTimestamp(4325.3, 5400.0, showTenths = true))
        assertEquals("05:12", formatTimelineTimestamp(312.0, 600.0))
    }

    @Test
    fun smartYBounds_includesNearbyTargetLufsWithoutSquashingDistantTarget() {
        // Quiet sermon peaking around -18 LUFS: -14 target should be included in Y-axis bounds
        val quietSpeech = FloatArray(1000) { i -> -22.0f + 4.0f * sin(i * 0.05).toFloat() }
        val boundsWithTarget = computeSmartYBounds(quietSpeech, integratedLufs = -21.0, targetLufs = -14.0f)
        assertTrue("Expected -14 target to fit inside [${boundsWithTarget.minDb}, ${boundsWithTarget.maxDb}]", -14.0f in boundsWithTarget.minDb..boundsWithTarget.maxDb)

        // Ultra-quiet ambient recording around -50 LUFS: -14 target is too distant and should not squash the axis
        val roomTone = FloatArray(1000) { i -> -50.0f + 2.0f * sin(i * 0.05).toFloat() }
        val boundsRoomTone = computeSmartYBounds(roomTone, integratedLufs = -50.0, targetLufs = -14.0f)
        assertTrue("Distant target should not stretch maxDb up to -14, got ${boundsRoomTone.maxDb}", boundsRoomTone.maxDb < -25.0f)
    }
}
