package com.pidog.lufstracer

data class HistogramBucket(
    val rangeStartDb: Int, // e.g. -14 means [-14, -13)
    val count: Int
)

data class LufsMetrics(
    val integrated: Double,
    val truePeak: Double,
    val shortTerm: Double,
    val momentary: Double,
    val dynamicRange: Double,
    val plr: Double,
    val psr: Double,
    val relativeThreshold: Double,
    val samplePeak: Double,
    val leftRightShift: Double,
    val channelMetrics: List<ChannelLoudness> = emptyList(),
    val shortTermHistogram: List<HistogramBucket> = emptyList(),
    val shortTermTimeline: FloatArray = FloatArray(0),
    val shortTermStepSeconds: Double = 0.1,
    val shortTermStartOffsetSeconds: Double = 1.5,
    val histogramMin: Int,
    val histogramMax: Int,
    var duration: Double
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        other as LufsMetrics
        return integrated == other.integrated &&
            truePeak == other.truePeak &&
            shortTerm == other.shortTerm &&
            momentary == other.momentary &&
            dynamicRange == other.dynamicRange &&
            plr == other.plr &&
            psr == other.psr &&
            relativeThreshold == other.relativeThreshold &&
            samplePeak == other.samplePeak &&
            leftRightShift == other.leftRightShift &&
            channelMetrics == other.channelMetrics &&
            shortTermHistogram == other.shortTermHistogram &&
            shortTermTimeline.contentEquals(other.shortTermTimeline) &&
            shortTermStepSeconds == other.shortTermStepSeconds &&
            shortTermStartOffsetSeconds == other.shortTermStartOffsetSeconds &&
            histogramMin == other.histogramMin &&
            histogramMax == other.histogramMax &&
            duration == other.duration
    }

    override fun hashCode(): Int {
        var result = integrated.hashCode()
        result = 31 * result + truePeak.hashCode()
        result = 31 * result + shortTerm.hashCode()
        result = 31 * result + momentary.hashCode()
        result = 31 * result + dynamicRange.hashCode()
        result = 31 * result + plr.hashCode()
        result = 31 * result + psr.hashCode()
        result = 31 * result + relativeThreshold.hashCode()
        result = 31 * result + samplePeak.hashCode()
        result = 31 * result + leftRightShift.hashCode()
        result = 31 * result + channelMetrics.hashCode()
        result = 31 * result + shortTermHistogram.hashCode()
        result = 31 * result + shortTermTimeline.contentHashCode()
        result = 31 * result + shortTermStepSeconds.hashCode()
        result = 31 * result + shortTermStartOffsetSeconds.hashCode()
        result = 31 * result + histogramMin
        result = 31 * result + histogramMax
        result = 31 * result + duration.hashCode()
        return result
    }

    /**
     * Normalizes fields that Gson may leave null or zero when deserializing
     * legacy JSON saved before short-term timeline fields were added.
     */
    fun sanitized(): LufsMetrics {
        @Suppress("USELESS_ELVIS")
        val safeTimeline = shortTermTimeline ?: FloatArray(0)
        val hasLegacyTiming = shortTermStepSeconds <= 0.0
        val safeStep = if (hasLegacyTiming) 0.1 else shortTermStepSeconds
        val safeOffset = if (hasLegacyTiming) 1.5 else shortTermStartOffsetSeconds
        return if (
            safeTimeline === shortTermTimeline &&
            safeStep == shortTermStepSeconds &&
            safeOffset == shortTermStartOffsetSeconds
        ) {
            this
        } else {
            copy(
                shortTermTimeline = safeTimeline,
                shortTermStepSeconds = safeStep,
                shortTermStartOffsetSeconds = safeOffset
            )
        }
    }
}

data class ChannelLoudness(
    val channelName: String,
    val integrated: Double,
    val truePeak: Double,
    val shortTerm: Double,
    val momentary: Double,
    val samplePeak: Double,
    val isUsedInLufs: Boolean,
    val lufsWeight: Float
)

data class FileHistoryEntry(
    val id: String,
    val fileName: String,
    val timestamp: Long,
    val integratedLufs: Double,
    val truePeak: Double,
    val processingTimeMs: Long = 0L
)