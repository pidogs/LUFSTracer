package com.pidog.lufstracer

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp


@Composable
fun TimeInfoItem(
    label: String,
    time: String,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = time,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium
        )
    }
}

@Composable
fun MetricCard(label: String, value: String, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer
        )
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            horizontalAlignment = Alignment.Start
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onPrimaryContainer
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = value,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onPrimaryContainer
            )
        }
    }
}

@Composable
fun LoudnessTabs(
    metrics: LufsMetrics,
    channelList: List<ChannelMetadata>?,
    timelineState: LufsTimelineState,
    histogramState: LufsHistogramState,
    onExpandTimelineFullscreen: () -> Unit,
    onExpandHistogramFullscreen: () -> Unit
) {
    val channelMetrics = metrics.channelMetrics
    val tabs = mutableListOf("Combined")

    channelMetrics.forEach { cm ->
        tabs.add(cm.channelName)
    }

    var selectedTabIndex by remember { mutableIntStateOf(0) }

    Column(modifier = Modifier.fillMaxWidth()) {
        TabRow(
            selectedTabIndex = selectedTabIndex,
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
            contentColor = MaterialTheme.colorScheme.onSurface
        ) {
            tabs.forEachIndexed { index, title ->
                Tab(
                    selected = selectedTabIndex == index,
                    onClick = { selectedTabIndex = index },
                    text = {
                        Text(
                            text = title,
                            maxLines = 1,
                            fontSize = 12.sp
                        )
                    }
                )
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        when (selectedTabIndex) {
            0 -> CombinedMetricsGrid(
                metrics = metrics,
                timelineState = timelineState,
                histogramState = histogramState,
                onExpandTimelineFullscreen = onExpandTimelineFullscreen,
                onExpandHistogramFullscreen = onExpandHistogramFullscreen
            )
            else -> {
                val cm = channelMetrics.getOrNull(selectedTabIndex - 1)
                if (cm != null) {
                    ChannelMetricsGrid(
                        channelMetric = cm,
                        channelInfo = channelList?.getOrNull(selectedTabIndex - 1)
                    )
                }
            }
        }
    }
}

@Composable
fun CombinedMetricsGrid(
    metrics: LufsMetrics,
    timelineState: LufsTimelineState,
    histogramState: LufsHistogramState,
    onExpandTimelineFullscreen: () -> Unit,
    onExpandHistogramFullscreen: () -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = "Loudness Metrics (All Channels)",
            fontWeight = FontWeight.Bold,
            fontSize = 16.sp,
            modifier = Modifier.padding(bottom = 12.dp)
        )

        Row(modifier = Modifier.fillMaxWidth()) {
            MetricCard("Integrated", "${"%.2f".format(metrics.integrated)} LUFS", Modifier.weight(1f))
            Spacer(modifier = Modifier.width(8.dp))
            MetricCard("True Peak", "${"%.2f".format(metrics.truePeak)} dBTP", Modifier.weight(1f))
        }
        Spacer(modifier = Modifier.height(8.dp))

        Row(modifier = Modifier.fillMaxWidth()) {
            MetricCard("Short-Term", "${"%.2f".format(metrics.shortTerm)} LUFS", Modifier.weight(1f))
            Spacer(modifier = Modifier.width(8.dp))
            MetricCard("Momentary", "${"%.2f".format(metrics.momentary)} LUFS", Modifier.weight(1f))
        }
        Spacer(modifier = Modifier.height(8.dp))

        Row(modifier = Modifier.fillMaxWidth()) {
            MetricCard("Dynamic Range", "${"%.2f".format(metrics.dynamicRange)} LU", Modifier.weight(1f))
            Spacer(modifier = Modifier.width(8.dp))
            MetricCard("PLR / PSR", "${"%.2f".format(metrics.plr)} / ${"%.2f".format(metrics.psr)} LU", Modifier.weight(1f))
        }
        Spacer(modifier = Modifier.height(8.dp))

        Row(modifier = Modifier.fillMaxWidth()) {
            MetricCard("Relative Threshold", "${"%.2f".format(metrics.relativeThreshold)} dBFS", Modifier.weight(1f))
            Spacer(modifier = Modifier.width(8.dp))
            MetricCard("Sample Peak", "${"%.2f".format(metrics.samplePeak)} dBFS", Modifier.weight(1f))
        }
        Spacer(modifier = Modifier.height(8.dp))

        if (metrics.channelMetrics.size >= 2) {
            val shiftText = if (metrics.leftRightShift >= 0) {
                "${"%.2f".format(metrics.leftRightShift)} dB Right"
            } else {
                "${"%.2f".format(-metrics.leftRightShift)} dB Left"
            }
            MetricCard("L/R Shift", shiftText, Modifier.fillMaxWidth())
        }
        if (metrics.shortTermHistogram.isNotEmpty()) {
            Spacer(modifier = Modifier.height(16.dp))
            ShortTermHistogramCard(
                metrics = metrics,
                state = histogramState,
                onExpandFullscreen = onExpandHistogramFullscreen,
                modifier = Modifier.fillMaxWidth()
            )
        }
        if (metrics.shortTermTimeline.isNotEmpty()) {
            Spacer(modifier = Modifier.height(16.dp))
            ShortTermTimelineCard(
                metrics = metrics,
                state = timelineState,
                onExpandFullscreen = onExpandTimelineFullscreen,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

@Composable
fun ChannelMetricsGrid(
    channelMetric: ChannelLoudness,
    channelInfo: ChannelMetadata?
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "${channelMetric.channelName} Metrics",
                fontWeight = FontWeight.Bold,
                fontSize = 16.sp
            )
            if (channelInfo != null) {
                Spacer(modifier = Modifier.width(8.dp))
                if (!channelMetric.isUsedInLufs) {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        shape = MaterialTheme.shapes.small
                    ) {
                        Text(
                            text = "Not in LUFS",
                            fontSize = 10.sp,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                    }
                } else if (channelMetric.lufsWeight != 1.0f) {
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        shape = MaterialTheme.shapes.small
                    ) {
                        Text(
                            text = "+${"%.1f".format(20 * kotlin.math.log10(channelMetric.lufsWeight.toDouble()))}dB",
                            fontSize = 10.sp,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        Row(modifier = Modifier.fillMaxWidth()) {
            MetricCard("Integrated", "${"%.2f".format(channelMetric.integrated)} LUFS", Modifier.weight(1f))
            Spacer(modifier = Modifier.width(8.dp))
            MetricCard("True Peak", "${"%.2f".format(channelMetric.truePeak)} dBTP", Modifier.weight(1f))
        }
        Spacer(modifier = Modifier.height(8.dp))

        Row(modifier = Modifier.fillMaxWidth()) {
            MetricCard("Short-Term", "${"%.2f".format(channelMetric.shortTerm)} LUFS", Modifier.weight(1f))
            Spacer(modifier = Modifier.width(8.dp))
            MetricCard("Momentary", "${"%.2f".format(channelMetric.momentary)} LUFS", Modifier.weight(1f))
        }
        Spacer(modifier = Modifier.height(8.dp))

        Row(modifier = Modifier.fillMaxWidth()) {
            MetricCard("Sample Peak", "${"%.2f".format(channelMetric.samplePeak)} dBFS", Modifier.weight(1f))
            Spacer(modifier = Modifier.width(8.dp))
            MetricCard(
                "LUFS Weight",
                if (channelMetric.lufsWeight > 0) "${channelMetric.lufsWeight}x" else "Ignored",
                Modifier.weight(1f)
            )
        }
    }
}