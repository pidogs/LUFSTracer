package com.pidog.lufstracer

import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AnalysisVersionTest {

    private val gson = Gson()

    @Test
    fun legacyMetricsJson_deserializesAsOutdatedAndSanitizesSafely() {
        val legacyJson = """
            {
              "integrated": -14.2,
              "truePeak": -1.0,
              "shortTerm": -11.5,
              "momentary": -9.8,
              "dynamicRange": 6.4,
              "plr": 13.2,
              "psr": 10.5,
              "relativeThreshold": -24.2,
              "samplePeak": -1.1,
              "leftRightShift": 0.0,
              "histogramMin": -70,
              "histogramMax": 0,
              "duration": 180.0
            }
        """.trimIndent()

        val deserialized = gson.fromJson(legacyJson, LufsMetrics::class.java).sanitized()

        assertEquals(0, deserialized.analysisDataVersion)
        assertEquals(0, deserialized.appVersionCode)
        assertNull(deserialized.appVersionName)
        assertTrue(deserialized.isOutdated)
        assertEquals(0, deserialized.shortTermTimeline.size)
        assertEquals(0.1, deserialized.shortTermStepSeconds, 1e-6)
        assertEquals(1.5, deserialized.shortTermStartOffsetSeconds, 1e-6)
    }

    @Test
    fun versionedDecodedAudioInfo_roundTripsThroughGsonAsUpToDate() {
        val metrics = LufsMetrics(
            integrated = -14.0,
            truePeak = -1.2,
            shortTerm = -12.0,
            momentary = -10.5,
            dynamicRange = 5.5,
            plr = 12.8,
            psr = 10.8,
            relativeThreshold = -24.0,
            samplePeak = -1.3,
            leftRightShift = 0.1,
            shortTermTimeline = floatArrayOf(-15f, -14f, -13.5f),
            histogramMin = -70,
            histogramMax = 0,
            duration = 60.0,
            analysisDataVersion = CURRENT_ANALYSIS_DATA_VERSION,
            appVersionCode = 1,
            appVersionName = "1.0"
        )
        val info = DecodedAudioInfo(
            sampleRate = 48000,
            channelCount = 2,
            channelLayout = "Stereo",
            channelList = emptyList(),
            durationUs = 60_000_000L,
            totalPcmBytes = 1024L,
            durationSeconds = 60.0,
            lufsMetrics = metrics,
            processingTimeMs = 1234L,
            analysisDataVersion = CURRENT_ANALYSIS_DATA_VERSION,
            appVersionCode = 1,
            appVersionName = "1.0"
        )

        val json = gson.toJson(info)
        val restored = gson.fromJson(json, DecodedAudioInfo::class.java)

        assertFalse(restored.isOutdated)
        assertEquals(CURRENT_ANALYSIS_DATA_VERSION, restored.analysisDataVersion)
        assertEquals(1, restored.appVersionCode)
        assertEquals("1.0", restored.appVersionName)
        assertFalse(restored.lufsMetrics!!.isOutdated)
        assertEquals("1.0", restored.lufsMetrics!!.appVersionName)
    }

    @Test
    fun outdatedHelper_detectsOlderFormatVersions() {
        assertTrue(isAnalysisDataOutdated(0))
        assertTrue(isAnalysisDataOutdated(CURRENT_ANALYSIS_DATA_VERSION - 1))
        assertFalse(isAnalysisDataOutdated(CURRENT_ANALYSIS_DATA_VERSION))
        assertFalse(isAnalysisDataOutdated(CURRENT_ANALYSIS_DATA_VERSION + 1))
    }

    @Test
    fun historyEntry_isOutdatedWhenEitherEntryOrMetricsIsOlder() {
        val currentMetrics = LufsMetrics(
            integrated = -16.0,
            truePeak = -1.0,
            shortTerm = -14.0,
            momentary = -12.0,
            dynamicRange = 7.0,
            plr = 15.0,
            psr = 13.0,
            relativeThreshold = -26.0,
            samplePeak = -1.1,
            leftRightShift = 0.0,
            histogramMin = -70,
            histogramMax = 0,
            duration = 30.0,
            analysisDataVersion = CURRENT_ANALYSIS_DATA_VERSION,
            appVersionCode = 1,
            appVersionName = "1.0"
        )

        val upToDateEntry = HistoryEntry(
            fileName = "track.wav",
            fileUri = "content://track.wav",
            metrics = currentMetrics,
            analysisDataVersion = CURRENT_ANALYSIS_DATA_VERSION,
            appVersionCode = 1,
            appVersionName = "1.0"
        )
        assertFalse(upToDateEntry.isOutdated)

        val outdatedEntry = upToDateEntry.copy(analysisDataVersion = 0)
        assertTrue(outdatedEntry.isOutdated)

        val outdatedMetricsEntry = upToDateEntry.copy(metrics = currentMetrics.copy(analysisDataVersion = 0))
        assertTrue(outdatedMetricsEntry.isOutdated)
    }
}
