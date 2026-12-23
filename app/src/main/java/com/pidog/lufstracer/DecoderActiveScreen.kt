package com.pidog.lufstracer

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun DecoderActiveScreen(
    modifier: Modifier = Modifier,
    isDecoding: Boolean,
    isProcessingPhase: Boolean,
    progress: Float,
    fileName: String,
    elapsedTime: Long,
    predictedRemaining: Long,
    etaTimestampMs: Long = 0L,
    audioInfo: DecodedAudioInfo?,
    metrics: LufsMetrics?,
    timelineState: LufsTimelineState,
    histogramState: LufsHistogramState,
    isResultOutdated: Boolean = false,
    canReanalyze: Boolean = false,
    analyzedAppVersionName: String? = null,
    analyzedDataVersion: Int = CURRENT_ANALYSIS_DATA_VERSION,
    statusText: String,
    onPickNewAudioClick: () -> Unit,
    onCancelClick: () -> Unit = {},
    onReanalyzeClick: () -> Unit = {},
    onExpandTimelineFullscreen: () -> Unit = {},
    onExpandHistogramFullscreen: () -> Unit = {}
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Button(
            onClick = onPickNewAudioClick,
            enabled = !isDecoding,
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp),
            shape = RoundedCornerShape(12.dp)
        ) {
            Text(
                text = if (isDecoding) "Analyzing..." else "Pick New Audio File",
                style = MaterialTheme.typography.titleMedium
            )
        }

        Spacer(modifier = Modifier.height(4.dp))

        if (isDecoding) {
                Spacer(modifier = Modifier.height(16.dp))
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant
                    )
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = "Decoding and analyzing audio...",
                            fontWeight = FontWeight.Bold,
                            fontSize = 16.sp,
                            color = MaterialTheme.colorScheme.primary
                        )
                        if (fileName.isNotEmpty()) {
                            Text(
                                text = fileName,
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.fillMaxWidth(),
                                textAlign = TextAlign.Center
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                        }
                        Spacer(modifier = Modifier.height(12.dp))

                        if (isProcessingPhase) {
                            LinearProgressIndicator(
                                modifier = Modifier.fillMaxWidth().height(8.dp),
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = "Calculating loudness metrics...",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            LinearProgressIndicator(
                                progress = { progress },
                                modifier = Modifier.fillMaxWidth().height(8.dp),
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = "${(progress * 100).toInt()}%",
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.Medium
                            )
                            Spacer(modifier = Modifier.height(12.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceEvenly
                            ) {
                                TimeInfoItem(label = "Elapsed", time = formatTime(elapsedTime))
                                TimeInfoItem(
                                    label = "Remaining",
                                    time = if (etaTimestampMs > 0L) formatTime(predictedRemaining) else "--:--"
                                )
                                TimeInfoItem(
                                    label = "ETA",
                                    time = if (etaTimestampMs > 0L) formatClockTime(etaTimestampMs) else "--:--:--"
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(16.dp))

                        Button(
                            onClick = onCancelClick,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.error,
                                contentColor = MaterialTheme.colorScheme.onError
                            ),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "Cancel Processing",
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Cancel Processing",
                                style = MaterialTheme.typography.titleMedium
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            if (!isDecoding && isResultOutdated && metrics != null) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.tertiaryContainer
                    )
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Saved with an older data format",
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp,
                                color = MaterialTheme.colorScheme.onTertiaryContainer
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            val originText = when {
                                !analyzedAppVersionName.isNullOrBlank() ->
                                    "Analyzed with v$analyzedAppVersionName (format v$analyzedDataVersion)."
                                analyzedDataVersion > 0 ->
                                    "Analyzed with format v$analyzedDataVersion."
                                else ->
                                    "Analyzed before version tracking was added."
                            }
                            Text(
                                text = "$originText Re-analyze to update with the latest metrics.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onTertiaryContainer
                            )
                        }
                        if (canReanalyze) {
                            Spacer(modifier = Modifier.width(8.dp))
                            FilledTonalButton(
                                onClick = onReanalyzeClick,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Refresh,
                                    contentDescription = "Re-analyze",
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Re-analyze", fontSize = 12.sp)
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
            }

            audioInfo?.let { info ->
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant
                    )
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(
                            text = "File Information",
                            fontWeight = FontWeight.Bold,
                            fontSize = 16.sp
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        if (fileName.isNotEmpty()) {
                            Text("File: $fileName")
                        }
                        Text("Sample Rate: ${info.sampleRate} Hz")
                        Text("Channels: ${info.channelCount}")
                        Text("Layout: ${info.channelLayout}")
                        Text("Duration: ${"%.2f".format(info.durationSeconds)}s")
                        if (info.processingTimeMs > 0) {
                            Text("Processing Time: ${"%.2f".format(info.processingTimeMs / 1000.0)}s (${info.processingTimeMs} ms)")
                        }
                        val versionLabel = when {
                            !analyzedAppVersionName.isNullOrBlank() ->
                                "v$analyzedAppVersionName (format v$analyzedDataVersion)"
                            analyzedDataVersion > 0 ->
                                "Format v$analyzedDataVersion"
                            else ->
                                "Legacy format"
                        }
                        Text("Analyzed With: $versionLabel")
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            metrics?.let { m ->
                LoudnessTabs(
                    metrics = m,
                    channelList = audioInfo?.channelList,
                    timelineState = timelineState,
                    histogramState = histogramState,
                    onExpandTimelineFullscreen = onExpandTimelineFullscreen,
                    onExpandHistogramFullscreen = onExpandHistogramFullscreen
                )
            }

            if (metrics == null && !isDecoding) {
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.padding(top = 16.dp)
                )
            }
    }
}