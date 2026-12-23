package com.pidog.lufstracer

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ShowChart
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle as ComposeTextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Active fullscreen chart view mode shared by the Short-Term Timeline and Histogram.
 */
enum class ChartViewMode {
    NONE,
    TIMELINE,
    HISTOGRAM;

    fun isAvailableFor(metrics: LufsMetrics?): Boolean {
        if (metrics == null) return false
        return when (this) {
            NONE -> false
            TIMELINE -> metrics.shortTermTimeline.isNotEmpty()
            HISTOGRAM -> LufsHistogramData.fromMetrics(metrics) != null
        }
    }
}

/**
 * Shared zoom, pan, target reference, and crosshair state so entering/exiting
 * View Mode (or switching charts) preserves each chart's exact viewport and selection.
 */
@Stable
class ChartViewState {
    var zoom by mutableFloatStateOf(1f)
    var viewStartFraction by mutableFloatStateOf(0f) // [0f, 1f - 1f/zoom]
    var selectedValue by mutableStateOf<Double?>(null)
    var targetLufs by mutableStateOf<Float?>(-14f)

    val isZoomed: Boolean
        get() = zoom > 1.02f

    fun resetZoom() {
        zoom = 1f
        viewStartFraction = 0f
    }

    fun clearSelection() {
        selectedValue = null
    }

    fun visibleRange(minValue: Double, maxValue: Double, minSpan: Double = 0.1): ChartVisibleRange {
        val totalSpan = (maxValue - minValue).coerceAtLeast(minSpan)
        val visibleFrac = 1.0 / zoom.toDouble()
        val start = minValue + viewStartFraction.toDouble() * totalSpan
        val end = (start + visibleFrac * totalSpan).coerceAtMost(maxValue)
        return ChartVisibleRange(
            start = start,
            end = end,
            span = (end - start).coerceAtLeast(minSpan)
        )
    }

    fun applyZoom(
        newZoom: Float,
        anchorFractionInView: Float,
        maxZoom: Float
    ) {
        val clampedZoom = newZoom.coerceIn(1f, maxZoom)
        val oldVisibleFrac = 1f / zoom
        val anchorDataFrac = viewStartFraction + anchorFractionInView.coerceIn(0f, 1f) * oldVisibleFrac
        val newVisibleFrac = 1f / clampedZoom
        val newStart = (anchorDataFrac - anchorFractionInView.coerceIn(0f, 1f) * newVisibleFrac)
            .coerceIn(0f, (1f - newVisibleFrac).coerceAtLeast(0f))
        zoom = clampedZoom
        viewStartFraction = newStart
    }

    fun panByFractionOfView(deltaViewFraction: Float) {
        if (zoom <= 1.001f) {
            viewStartFraction = 0f
            return
        }
        val visibleFrac = 1f / zoom
        val newStart = (viewStartFraction + deltaViewFraction * visibleFrac)
            .coerceIn(0f, (1f - visibleFrac).coerceAtLeast(0f))
        viewStartFraction = newStart
    }
}

data class ChartVisibleRange(
    val start: Double,
    val end: Double,
    val span: Double
)

@Composable
fun rememberChartViewState(key: Any?): ChartViewState {
    return remember(key) { ChartViewState() }
}

private enum class ChartGestureMode {
    UNDECIDED,
    SCRUB,
    PAN,
    PINCH,
    RELEASED_TO_SCROLL
}

private data class TargetLufsPreset(
    val lufs: Float?,
    val shortLabel: String,
    val menuLabel: String
)

private val TARGET_LUFS_PRESETS = listOf(
    TargetLufsPreset(-14f, "-14", "-14 LUFS · Streaming / YouTube"),
    TargetLufsPreset(-16f, "-16", "-16 LUFS · Apple / Podcast"),
    TargetLufsPreset(-23f, "-23", "-23 LUFS · Broadcast (EBU R128)"),
    TargetLufsPreset(null, "Off", "Off")
)

internal fun targetReferenceColor(surfaceColor: Color): Color {
    return if (surfaceColor.luminance() < 0.5f) {
        Color(0xFF4ADE80)
    } else {
        Color(0xFF15803D)
    }
}

internal fun formatTargetDeltaSuffix(integratedLufs: Double, targetLufs: Float?): String {
    return targetLufs?.let { target ->
        val delta = integratedLufs - target.toDouble()
        val sign = if (delta >= 0.0) "+" else ""
        " · $sign${"%.1f".format(delta)} dB vs ${target.toInt()}"
    } ?: ""
}

@Composable
internal fun TargetLufsSelector(
    targetLufs: Float?,
    onSelectTarget: (Float?) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    val colorScheme = MaterialTheme.colorScheme
    val accentColor = targetReferenceColor(colorScheme.surface)
    val activeLabel = TARGET_LUFS_PRESETS.firstOrNull { it.lufs == targetLufs }?.shortLabel
        ?: targetLufs?.let { "${it.toInt()}" }
        ?: "Off"

    Box {
        TextButton(
            onClick = { expanded = true },
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
            modifier = Modifier.height(32.dp)
        ) {
            if (targetLufs != null) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(accentColor)
                )
                Spacer(modifier = Modifier.width(5.dp))
            }
            Text(
                text = if (targetLufs != null) "Target $activeLabel" else "Target Off",
                fontSize = 12.sp,
                color = if (targetLufs != null) accentColor else colorScheme.onSurfaceVariant,
                fontWeight = if (targetLufs != null) FontWeight.SemiBold else FontWeight.Normal
            )
            Icon(
                imageVector = Icons.Default.ArrowDropDown,
                contentDescription = "Select target LUFS",
                modifier = Modifier.size(16.dp),
                tint = if (targetLufs != null) accentColor else colorScheme.onSurfaceVariant
            )
        }

        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false }
        ) {
            TARGET_LUFS_PRESETS.forEach { preset ->
                val isSelected = preset.lufs == targetLufs
                DropdownMenuItem(
                    text = {
                        Text(
                            text = preset.menuLabel,
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                            color = if (isSelected && preset.lufs != null) accentColor else colorScheme.onSurface
                        )
                    },
                    onClick = {
                        onSelectTarget(preset.lufs)
                        expanded = false
                    }
                )
            }
        }
    }
}

/**
 * Shared inline card shell used by both Short-Term Timeline and Short-Term Histogram cards.
 */
@Composable
internal fun ChartCardScaffold(
    title: String,
    subtitle: String,
    fullscreenContentDescription: String,
    state: ChartViewState,
    onExpandFullscreen: () -> Unit,
    modifier: Modifier = Modifier,
    chartContent: @Composable () -> Unit
) {
    val colorScheme = MaterialTheme.colorScheme
    val isZoomed = state.isZoomed

    Card(
        modifier = modifier,
        colors = CardDefaults.cardColors(
            containerColor = colorScheme.surfaceVariant
        )
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        fontWeight = FontWeight.Bold,
                        fontSize = 16.sp
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = colorScheme.onSurfaceVariant
                    )
                }

                IconButton(
                    onClick = onExpandFullscreen,
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Fullscreen,
                        contentDescription = fullscreenContentDescription,
                        tint = colorScheme.primary
                    )
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TargetLufsSelector(
                    targetLufs = state.targetLufs,
                    onSelectTarget = { state.targetLufs = it }
                )

                if (isZoomed) {
                    TextButton(
                        onClick = { state.resetZoom() },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        modifier = Modifier.height(32.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = "Reset zoom",
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = "${"%.1f".format(state.zoom)}×",
                            fontSize = 12.sp
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(4.dp))

            chartContent()

            Spacer(modifier = Modifier.height(6.dp))

            ChartFooterHint(
                isZoomed = isZoomed,
                hasSelection = state.selectedValue != null,
                onClearSelection = { state.clearSelection() }
            )
        }
    }
}

/**
 * Upper-level fullscreen View Mode screen shared by both Timeline and Histogram.
 * Locks landscape orientation once for the entire View Mode session and lets the user
 * switch seamlessly between Timeline and Histogram when both are available.
 */
@Composable
fun ChartViewModeScreen(
    mode: ChartViewMode,
    fileName: String,
    metrics: LufsMetrics,
    timelineState: ChartViewState,
    histogramState: ChartViewState,
    onSwitchMode: (ChartViewMode) -> Unit,
    onExitFullscreen: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current

    // Automatically rotate to landscape in View Mode and restore on exit
    DisposableEffect(Unit) {
        val activity = context.findActivity()
        val previousOrientation = activity?.requestedOrientation ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        onDispose {
            activity?.requestedOrientation = previousOrientation
        }
    }

    BackHandler(onBack = onExitFullscreen)

    val timelineSeries = remember(metrics) {
        if (metrics.shortTermTimeline.isNotEmpty()) {
            LufsTimelineSeries(
                samples = metrics.shortTermTimeline,
                stepSeconds = metrics.shortTermStepSeconds,
                startOffsetSeconds = metrics.shortTermStartOffsetSeconds,
                totalDurationSeconds = metrics.duration,
                integratedLufs = metrics.integrated
            )
        } else {
            null
        }
    }
    val histogramData = remember(metrics) { LufsHistogramData.fromMetrics(metrics) }

    val activeAvailable = when (mode) {
        ChartViewMode.TIMELINE -> timelineSeries != null
        ChartViewMode.HISTOGRAM -> histogramData != null
        ChartViewMode.NONE -> false
    }
    if (!activeAvailable) {
        LaunchedEffect(mode) { onExitFullscreen() }
        return
    }

    val activeState = when (mode) {
        ChartViewMode.TIMELINE -> timelineState
        ChartViewMode.HISTOGRAM -> histogramState
        ChartViewMode.NONE -> timelineState
    }

    val fallbackTitle = when (mode) {
        ChartViewMode.TIMELINE -> "Short-Term Loudness Timeline"
        ChartViewMode.HISTOGRAM -> "Short-Term Histogram"
        ChartViewMode.NONE -> ""
    }

    val targetDeltaText = formatTargetDeltaSuffix(metrics.integrated, activeState.targetLufs)
    val subtitle = when (mode) {
        ChartViewMode.TIMELINE ->
            "Short-Term LUFS (3 s) · Integrated ${"%.1f".format(metrics.integrated)} LUFS$targetDeltaText"
        ChartViewMode.HISTOGRAM -> {
            val peakDb = histogramData?.peakDb ?: metrics.integrated
            "Short-Term Histogram (.1 dB) · Int ${"%.1f".format(metrics.integrated)} · Peak ${"%.1f".format(peakDb)} LUFS$targetDeltaText"
        }
        ChartViewMode.NONE -> ""
    }

    val otherMode = when (mode) {
        ChartViewMode.TIMELINE -> if (histogramData != null) ChartViewMode.HISTOGRAM else null
        ChartViewMode.HISTOGRAM -> if (timelineSeries != null) ChartViewMode.TIMELINE else null
        ChartViewMode.NONE -> null
    }

    val colorScheme = MaterialTheme.colorScheme
    val isZoomed = activeState.isZoomed

    Surface(
        modifier = modifier.fillMaxSize(),
        color = colorScheme.background
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.displayCutout)
                .padding(horizontal = 16.dp, vertical = 8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (fileName.isNotEmpty()) fileName else fallbackTitle,
                        fontWeight = FontWeight.Bold,
                        fontSize = 15.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (otherMode != null) {
                        val switchLabel = if (otherMode == ChartViewMode.HISTOGRAM) "Histogram" else "Timeline"
                        val switchIcon = if (otherMode == ChartViewMode.HISTOGRAM) {
                            Icons.Default.BarChart
                        } else {
                            Icons.AutoMirrored.Filled.ShowChart
                        }
                        TextButton(
                            onClick = { onSwitchMode(otherMode) },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            modifier = Modifier.height(32.dp)
                        ) {
                            Icon(
                                imageVector = switchIcon,
                                contentDescription = "Switch to $switchLabel",
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(switchLabel, fontSize = 12.sp)
                        }
                    }

                    TargetLufsSelector(
                        targetLufs = activeState.targetLufs,
                        onSelectTarget = { activeState.targetLufs = it }
                    )

                    if (activeState.selectedValue != null) {
                        TextButton(
                            onClick = { activeState.clearSelection() },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "Clear crosshair",
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(2.dp))
                            Text("Clear", fontSize = 12.sp)
                        }
                    }

                    if (isZoomed) {
                        FilledTonalButton(
                            onClick = { activeState.resetZoom() },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            modifier = Modifier.height(34.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Refresh,
                                contentDescription = "Reset zoom",
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Reset (${"%.1f".format(activeState.zoom)}×)", fontSize = 12.sp)
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                    }

                    IconButton(onClick = onExitFullscreen) {
                        Icon(
                            imageVector = Icons.Default.FullscreenExit,
                            contentDescription = "Exit fullscreen",
                            tint = colorScheme.primary
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(4.dp))

            val canvasModifier = Modifier
                .fillMaxWidth()
                .weight(1f)

            when (mode) {
                ChartViewMode.TIMELINE -> {
                    LufsTimelineCanvas(
                        series = timelineSeries!!,
                        state = timelineState,
                        isFullscreen = true,
                        modifier = canvasModifier
                    )
                }
                ChartViewMode.HISTOGRAM -> {
                    LufsHistogramCanvas(
                        data = histogramData!!,
                        state = histogramState,
                        isFullscreen = true,
                        modifier = canvasModifier
                    )
                }
                ChartViewMode.NONE -> Unit
            }

            Spacer(modifier = Modifier.height(4.dp))

            ChartFooterHint(
                isZoomed = isZoomed,
                hasSelection = false, // Clear button is already in the fullscreen header
                onClearSelection = { activeState.clearSelection() }
            )
        }
    }
}

@Composable
internal fun ChartFooterHint(
    isZoomed: Boolean,
    hasSelection: Boolean,
    onClearSelection: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = if (isZoomed) {
                "Drag to pan · Tap or hold+drag to scrub · Pinch to zoom"
            } else {
                "Drag to scrub · Pinch to zoom"
            },
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )

        if (hasSelection) {
            TextButton(
                onClick = onClearSelection,
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                modifier = Modifier.height(24.dp)
            ) {
                Text("Clear", fontSize = 11.sp)
            }
        }
    }
}

/**
 * Shared touch gesture engine for interactive horizontal charts:
 * - Tap: place/move crosshair
 * - Drag (unzoomed): scrub crosshair (releases vertical scroll to parent when inline)
 * - Drag (zoomed): pan horizontally; long-press + drag: scrub with haptic feedback
 * - Pinch: zoom around centroid + two-finger pan
 */
internal fun Modifier.chartViewportGestures(
    gestureKey: Any,
    state: ChartViewState,
    minValue: Double,
    maxValue: Double,
    maxZoom: Float,
    yAxisWidthPx: Float,
    rightPadPx: Float,
    isFullscreen: Boolean,
    haptic: HapticFeedback
): Modifier = pointerInput(gestureKey, isFullscreen) {
    val touchSlop = viewConfiguration.touchSlop
    val longPressTimeoutMs = viewConfiguration.longPressTimeoutMillis
    val totalSpan = (maxValue - minValue).coerceAtLeast(0.1)

    fun xToValue(xPx: Float, currentPlotWidth: Float): Double {
        val frac = ((xPx - yAxisWidthPx) / currentPlotWidth).coerceIn(0f, 1f).toDouble()
        val curVisibleFrac = 1.0 / state.zoom.toDouble()
        val curStart = minValue + state.viewStartFraction.toDouble() * totalSpan
        return (curStart + frac * curVisibleFrac * totalSpan).coerceIn(minValue, maxValue)
    }

    fun xToViewFraction(xPx: Float, currentPlotWidth: Float): Float {
        return ((xPx - yAxisWidthPx) / currentPlotWidth).coerceIn(0f, 1f)
    }

    awaitEachGesture {
        val firstDown = awaitFirstDown(requireUnconsumed = false)
        val downPos = firstDown.position
        val downUptimeMs = SystemClock.uptimeMillis()

        var mode = ChartGestureMode.UNDECIDED
        var lastX = downPos.x
        var prevPinchSpan = 0f
        var prevPinchCentroidX = 0f
        var hadMultiTouch = false

        while (true) {
            val currentPlotWidth = (size.width - yAxisWidthPx - rightPadPx).coerceAtLeast(1f)
            val remainingForLongPress = if (mode == ChartGestureMode.UNDECIDED && state.isZoomed) {
                val elapsed = SystemClock.uptimeMillis() - downUptimeMs
                (longPressTimeoutMs - elapsed).coerceAtLeast(16L)
            } else {
                null
            }

            val event = if (remainingForLongPress != null) {
                withTimeoutOrNull(remainingForLongPress) { awaitPointerEvent() }
            } else {
                awaitPointerEvent()
            }

            // Long press timeout fired while finger stayed still -> enter SCRUB mode
            if (event == null) {
                if (mode == ChartGestureMode.UNDECIDED) {
                    mode = ChartGestureMode.SCRUB
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    state.selectedValue = xToValue(lastX, currentPlotWidth)
                }
                continue
            }

            val pressed = event.changes.filter { it.pressed }

            if (pressed.isEmpty()) {
                if (mode == ChartGestureMode.UNDECIDED && !hadMultiTouch) {
                    state.selectedValue = xToValue(downPos.x, currentPlotWidth)
                }
                break
            }

            // 2+ fingers -> PINCH zoom & pan
            if (pressed.size >= 2) {
                hadMultiTouch = true
                val p0 = pressed[0].position
                val p1 = pressed[1].position
                val span = hypot((p1.x - p0.x).toDouble(), (p1.y - p0.y).toDouble()).toFloat()
                val centroidX = (p0.x + p1.x) * 0.5f

                if (mode != ChartGestureMode.PINCH) {
                    mode = ChartGestureMode.PINCH
                    prevPinchSpan = span
                    prevPinchCentroidX = centroidX
                } else {
                    if (prevPinchSpan > 12f && span > 12f) {
                        val zoomFactor = span / prevPinchSpan
                        val anchorFrac = xToViewFraction(centroidX, currentPlotWidth)
                        state.applyZoom(
                            newZoom = state.zoom * zoomFactor,
                            anchorFractionInView = anchorFrac,
                            maxZoom = maxZoom
                        )
                    }
                    val dx = centroidX - prevPinchCentroidX
                    if (abs(dx) > 0.5f && currentPlotWidth > 1f) {
                        state.panByFractionOfView(-dx / currentPlotWidth)
                    }
                    prevPinchSpan = span
                    prevPinchCentroidX = centroidX
                }
                pressed.forEach { it.consume() }
                continue
            }

            // Single finger remaining after pinch ended: don't snap-jump into pan/scrub
            if (mode == ChartGestureMode.PINCH) {
                val p = pressed[0]
                lastX = p.position.x
                p.consume()
                continue
            }

            if (mode == ChartGestureMode.RELEASED_TO_SCROLL) {
                continue
            }

            val change: PointerInputChange = pressed[0]
            val curPos = change.position
            val dxFromDown = curPos.x - downPos.x
            val dyFromDown = curPos.y - downPos.y

            if (mode == ChartGestureMode.UNDECIDED) {
                val dist = hypot(dxFromDown.toDouble(), dyFromDown.toDouble()).toFloat()
                if (dist > touchSlop) {
                    if (!isFullscreen && abs(dyFromDown) > abs(dxFromDown) * 1.2f) {
                        mode = ChartGestureMode.RELEASED_TO_SCROLL
                        continue
                    }
                    mode = if (!state.isZoomed) {
                        ChartGestureMode.SCRUB
                    } else {
                        ChartGestureMode.PAN
                    }
                    lastX = curPos.x
                }
            }

            when (mode) {
                ChartGestureMode.SCRUB -> {
                    state.selectedValue = xToValue(curPos.x, currentPlotWidth)
                    lastX = curPos.x
                    if (change.positionChanged()) change.consume()
                }
                ChartGestureMode.PAN -> {
                    val dx = curPos.x - lastX
                    if (abs(dx) > 0.25f && currentPlotWidth > 1f) {
                        state.panByFractionOfView(-dx / currentPlotWidth)
                    }
                    lastX = curPos.x
                    if (change.positionChanged()) change.consume()
                }
                else -> Unit
            }
        }
    }
}

internal data class ChartPlotArea(
    val left: Float,
    val right: Float,
    val top: Float,
    val bottom: Float
) {
    val width: Float get() = (right - left).coerceAtLeast(1f)
    val height: Float get() = (bottom - top).coerceAtLeast(1f)
}

internal fun DrawScope.drawPlotBorderAxes(
    plot: ChartPlotArea,
    axisLabelColor: Color
) {
    drawLine(
        color = axisLabelColor.copy(alpha = 0.35f),
        start = Offset(plot.left, plot.bottom),
        end = Offset(plot.right, plot.bottom),
        strokeWidth = 1.dp.toPx()
    )
    drawLine(
        color = axisLabelColor.copy(alpha = 0.25f),
        start = Offset(plot.left, plot.top),
        end = Offset(plot.left, plot.bottom),
        strokeWidth = 1.dp.toPx()
    )
}

internal fun DrawScope.drawChartPill(
    layoutResult: TextLayoutResult,
    x: Float,
    y: Float,
    width: Float,
    height: Float,
    padH: Float,
    padV: Float,
    bgColor: Color,
    borderColor: Color,
    cornerRadiusPx: Float = 4.dp.toPx()
) {
    drawRoundRect(
        color = bgColor,
        topLeft = Offset(x, y),
        size = Size(width, height),
        cornerRadius = CornerRadius(cornerRadiusPx, cornerRadiusPx)
    )
    drawRoundRect(
        color = borderColor,
        topLeft = Offset(x, y),
        size = Size(width, height),
        cornerRadius = CornerRadius(cornerRadiusPx, cornerRadiusPx),
        style = Stroke(width = 1.dp.toPx())
    )
    drawText(
        textLayoutResult = layoutResult,
        topLeft = Offset(x + padH, y + padV)
    )
}

internal fun DrawScope.drawChartCrosshairOverlay(
    cx: Float,
    cy: Float,
    readoutText: String,
    plot: ChartPlotArea,
    crosshairColor: Color,
    pillBgColor: Color,
    textColor: Color,
    textMeasurer: TextMeasurer
) {
    if (cx !in plot.left..plot.right) return

    drawLine(
        color = crosshairColor,
        start = Offset(cx, plot.top),
        end = Offset(cx, plot.bottom),
        strokeWidth = 1.5.dp.toPx()
    )

    drawCircle(
        color = pillBgColor,
        radius = 5.dp.toPx(),
        center = Offset(cx, cy)
    )
    drawCircle(
        color = crosshairColor,
        radius = 3.5.dp.toPx(),
        center = Offset(cx, cy)
    )

    val readoutResult = textMeasurer.measure(
        text = readoutText,
        style = ComposeTextStyle(
            fontSize = 10.sp,
            color = textColor,
            fontWeight = FontWeight.SemiBold
        )
    )

    val padH = 6.dp.toPx()
    val padV = 2.5.dp.toPx()
    val pillW = readoutResult.size.width + padH * 2
    val pillH = readoutResult.size.height + padV * 2
    val pillX = (cx - pillW / 2f).coerceIn(plot.left, (plot.right - pillW).coerceAtLeast(plot.left))
    val pillY = (plot.top - pillH - 4.dp.toPx()).coerceAtLeast(0f)

    drawChartPill(
        layoutResult = readoutResult,
        x = pillX,
        y = pillY,
        width = pillW,
        height = pillH,
        padH = padH,
        padV = padV,
        bgColor = pillBgColor,
        borderColor = crosshairColor.copy(alpha = 0.6f),
        cornerRadiusPx = 6.dp.toPx()
    )
}

internal tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
