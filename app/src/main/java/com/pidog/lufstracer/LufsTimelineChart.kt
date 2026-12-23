package com.pidog.lufstracer

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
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
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextStyle as ComposeTextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Shared zoom, pan, and crosshair state so entering/exiting fullscreen
 * preserves the exact viewport and inspected timestamp.
 */
@Stable
class LufsTimelineState {
    var zoom by mutableFloatStateOf(1f)
    var viewStartFraction by mutableFloatStateOf(0f) // [0f, 1f - 1f/zoom]
    var selectedTimeSec by mutableStateOf<Double?>(null)
    var targetLufs by mutableStateOf<Float?>(-14f)

    fun resetZoom() {
        zoom = 1f
        viewStartFraction = 0f
    }

    fun clearSelection() {
        selectedTimeSec = null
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

@Composable
fun rememberLufsTimelineState(key: Any?): LufsTimelineState {
    return remember(key) { LufsTimelineState() }
}

private enum class TimelineGestureMode {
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

@Composable
fun ShortTermTimelineCard(
    metrics: LufsMetrics,
    state: LufsTimelineState,
    onExpandFullscreen: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (metrics.shortTermTimeline.isEmpty()) return

    val series = remember(metrics) {
        LufsTimelineSeries(
            samples = metrics.shortTermTimeline,
            stepSeconds = metrics.shortTermStepSeconds,
            startOffsetSeconds = metrics.shortTermStartOffsetSeconds,
            totalDurationSeconds = metrics.duration,
            integratedLufs = metrics.integrated
        )
    }

    val colorScheme = MaterialTheme.colorScheme
    val isZoomed = state.zoom > 1.02f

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
                        text = "Short-Term Loudness Timeline",
                        fontWeight = FontWeight.Bold,
                        fontSize = 16.sp
                    )
                    Text(
                        text = "3 s sliding window · ${formatTimelineTimestamp(series.effectiveDurationSeconds, series.effectiveDurationSeconds)}",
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
                        contentDescription = "Fullscreen timeline",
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

            LufsTimelineCanvas(
                series = series,
                state = state,
                isFullscreen = false,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(260.dp)
            )

            Spacer(modifier = Modifier.height(6.dp))

            TimelineFooterHint(
                isZoomed = isZoomed,
                hasSelection = state.selectedTimeSec != null,
                onClearSelection = { state.clearSelection() }
            )
        }
    }
}

@Composable
fun FullscreenLufsTimelineScreen(
    fileName: String,
    metrics: LufsMetrics,
    state: LufsTimelineState,
    onExitFullscreen: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current

    // Automatically rotate to landscape in fullscreen and restore on exit
    DisposableEffect(Unit) {
        val activity = context.findActivity()
        val previousOrientation = activity?.requestedOrientation ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        onDispose {
            activity?.requestedOrientation = previousOrientation
        }
    }

    BackHandler(onBack = onExitFullscreen)

    val series = remember(metrics) {
        LufsTimelineSeries(
            samples = metrics.shortTermTimeline,
            stepSeconds = metrics.shortTermStepSeconds,
            startOffsetSeconds = metrics.shortTermStartOffsetSeconds,
            totalDurationSeconds = metrics.duration,
            integratedLufs = metrics.integrated
        )
    }

    val colorScheme = MaterialTheme.colorScheme
    val isZoomed = state.zoom > 1.02f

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
                        text = if (fileName.isNotEmpty()) fileName else "Short-Term Loudness Timeline",
                        fontWeight = FontWeight.Bold,
                        fontSize = 15.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    val targetDeltaText = state.targetLufs?.let { target ->
                        val delta = metrics.integrated - target.toDouble()
                        val sign = if (delta >= 0.0) "+" else ""
                        " · $sign${"%.1f".format(delta)} dB vs ${target.toInt()}"
                    } ?: ""
                    Text(
                        text = "Short-Term LUFS (3 s) · Integrated ${"%.1f".format(metrics.integrated)} LUFS$targetDeltaText",
                        style = MaterialTheme.typography.labelSmall,
                        color = colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    TargetLufsSelector(
                        targetLufs = state.targetLufs,
                        onSelectTarget = { state.targetLufs = it }
                    )

                    if (state.selectedTimeSec != null) {
                        TextButton(
                            onClick = { state.clearSelection() },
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
                            onClick = { state.resetZoom() },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            modifier = Modifier.height(34.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Refresh,
                                contentDescription = "Reset zoom",
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Reset (${"%.1f".format(state.zoom)}×)", fontSize = 12.sp)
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

            LufsTimelineCanvas(
                series = series,
                state = state,
                isFullscreen = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            )

            Spacer(modifier = Modifier.height(4.dp))

            TimelineFooterHint(
                isZoomed = isZoomed,
                hasSelection = false, // Clear button is already in the fullscreen header
                onClearSelection = { state.clearSelection() }
            )
        }
    }
}

@Composable
private fun TimelineFooterHint(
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

@Composable
private fun LufsTimelineCanvas(
    series: LufsTimelineSeries,
    state: LufsTimelineState,
    isFullscreen: Boolean,
    modifier: Modifier = Modifier
) {
    val colorScheme = MaterialTheme.colorScheme
    val lineColor = colorScheme.primary
    val envelopeColor = colorScheme.primary.copy(alpha = 0.24f)
    val gridColor = colorScheme.onSurface.copy(alpha = 0.14f)
    val axisLabelColor = colorScheme.onSurfaceVariant
    val integratedLineColor = colorScheme.error
    val targetLineColor = targetReferenceColor(colorScheme.surface)
    val crosshairColor = colorScheme.tertiary
    val pillBgColor = colorScheme.surface
    val textMeasurer = rememberTextMeasurer()
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current

    val yBounds = remember(series, state.targetLufs) {
        series.yBoundsForTarget(state.targetLufs)
    }

    var canvasSize by remember { mutableStateOf(IntSize.Zero) }

    val yAxisWidthPx = with(density) { 40.dp.toPx() }
    val rightPadPx = with(density) { 10.dp.toPx() }
    val topPadPx = with(density) { 26.dp.toPx() }
    val bottomPadPx = with(density) { 26.dp.toPx() }

    val totalDur = series.effectiveDurationSeconds
    val visibleFrac = 1.0 / state.zoom.toDouble()
    val viewStartSec = state.viewStartFraction.toDouble() * totalDur
    val viewEndSec = (viewStartSec + visibleFrac * totalDur).coerceAtMost(totalDur)
    val visibleSpanSec = (viewEndSec - viewStartSec).coerceAtLeast(0.1)

    val plotWidthPx = (canvasSize.width - yAxisWidthPx - rightPadPx).coerceAtLeast(1f)
    val targetBins = (plotWidthPx / 2.2f).toInt().coerceIn(80, 750)

    val renderData = remember(series, viewStartSec, viewEndSec, targetBins) {
        series.computeRenderData(
            viewStartSec = viewStartSec,
            viewEndSec = viewEndSec,
            maxBins = targetBins
        )
    }

    val crosshairReading = remember(series, state.selectedTimeSec, visibleSpanSec, plotWidthPx) {
        state.selectedTimeSec?.let { t ->
            series.inspectAtTime(t, visibleSpanSec, plotWidthPx)
        }
    }

    val maxTimeTicks = if (isFullscreen) 8 else 5
    val timeTicks = remember(viewStartSec, viewEndSec, maxTimeTicks) {
        computeTimeTicks(viewStartSec, viewEndSec, maxTimeTicks)
    }

    fun xToTime(xPx: Float, currentPlotWidth: Float): Double {
        val frac = ((xPx - yAxisWidthPx) / currentPlotWidth).coerceIn(0f, 1f).toDouble()
        val curVisibleFrac = 1.0 / state.zoom.toDouble()
        val curStart = state.viewStartFraction.toDouble() * totalDur
        return (curStart + frac * curVisibleFrac * totalDur).coerceIn(0.0, totalDur)
    }

    fun xToViewFraction(xPx: Float, currentPlotWidth: Float): Float {
        return ((xPx - yAxisWidthPx) / currentPlotWidth).coerceIn(0f, 1f)
    }

    val gestureModifier = Modifier
        .onSizeChanged { canvasSize = it }
        .pointerInput(series, isFullscreen) {
            val touchSlop = viewConfiguration.touchSlop
            val longPressTimeoutMs = viewConfiguration.longPressTimeoutMillis

            awaitEachGesture {
                val firstDown = awaitFirstDown(requireUnconsumed = false)
                val downPos = firstDown.position
                val downUptimeMs = SystemClock.uptimeMillis()

                var mode = TimelineGestureMode.UNDECIDED
                var lastX = downPos.x
                var prevPinchSpan = 0f
                var prevPinchCentroidX = 0f
                var hadMultiTouch = false

                while (true) {
                    val currentPlotWidth = (size.width - yAxisWidthPx - rightPadPx).coerceAtLeast(1f)
                    val remainingForLongPress = if (mode == TimelineGestureMode.UNDECIDED && state.zoom > 1.02f) {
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
                        if (mode == TimelineGestureMode.UNDECIDED) {
                            mode = TimelineGestureMode.SCRUB
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            state.selectedTimeSec = xToTime(lastX, currentPlotWidth)
                        }
                        continue
                    }

                    val pressed = event.changes.filter { it.pressed }

                    if (pressed.isEmpty()) {
                        // Finger(s) lifted
                        if (mode == TimelineGestureMode.UNDECIDED && !hadMultiTouch) {
                            // Clean tap -> place/move crosshair
                            state.selectedTimeSec = xToTime(downPos.x, currentPlotWidth)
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

                        if (mode != TimelineGestureMode.PINCH) {
                            mode = TimelineGestureMode.PINCH
                            prevPinchSpan = span
                            prevPinchCentroidX = centroidX
                        } else {
                            if (prevPinchSpan > 12f && span > 12f) {
                                val zoomFactor = span / prevPinchSpan
                                val anchorFrac = xToViewFraction(centroidX, currentPlotWidth)
                                state.applyZoom(
                                    newZoom = state.zoom * zoomFactor,
                                    anchorFractionInView = anchorFrac,
                                    maxZoom = series.maxZoom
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
                    if (mode == TimelineGestureMode.PINCH) {
                        val p = pressed[0]
                        lastX = p.position.x
                        p.consume()
                        continue
                    }

                    if (mode == TimelineGestureMode.RELEASED_TO_SCROLL) {
                        // Let parent verticalScroll own this gesture
                        continue
                    }

                    val change: PointerInputChange = pressed[0]
                    val curPos = change.position
                    val dxFromDown = curPos.x - downPos.x
                    val dyFromDown = curPos.y - downPos.y

                    if (mode == TimelineGestureMode.UNDECIDED) {
                        val dist = hypot(dxFromDown.toDouble(), dyFromDown.toDouble()).toFloat()
                        if (dist > touchSlop) {
                            if (!isFullscreen && abs(dyFromDown) > abs(dxFromDown) * 1.2f) {
                                mode = TimelineGestureMode.RELEASED_TO_SCROLL
                                continue
                            }
                            mode = if (state.zoom <= 1.02f) {
                                TimelineGestureMode.SCRUB
                            } else {
                                TimelineGestureMode.PAN
                            }
                            lastX = curPos.x
                        }
                    }

                    when (mode) {
                        TimelineGestureMode.SCRUB -> {
                            state.selectedTimeSec = xToTime(curPos.x, currentPlotWidth)
                            lastX = curPos.x
                            if (change.positionChanged()) change.consume()
                        }
                        TimelineGestureMode.PAN -> {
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

    Canvas(modifier = modifier.then(gestureModifier)) {
        val plotLeft = yAxisWidthPx
        val plotRight = size.width - rightPadPx
        val plotW = (plotRight - plotLeft).coerceAtLeast(1f)
        val plotTop = topPadPx
        val plotBottom = size.height - bottomPadPx
        val plotH = (plotBottom - plotTop).coerceAtLeast(1f)

        val yMin = yBounds.minDb
        val yMax = yBounds.maxDb
        val ySpan = (yMax - yMin).coerceAtLeast(1f)

        fun dbToY(db: Float): Float {
            val norm = ((db - yMin) / ySpan).coerceIn(0f, 1f)
            return plotBottom - norm * plotH
        }

        fun timeToX(tSec: Double): Float {
            val norm = ((tSec - viewStartSec) / visibleSpanSec).toFloat()
            return plotLeft + norm * plotW
        }

        // 1. Horizontal Y-axis gridlines & labels
        for (tickDb in yBounds.ticks) {
            val y = dbToY(tickDb)
            drawLine(
                color = gridColor,
                start = Offset(plotLeft, y),
                end = Offset(plotRight, y),
                strokeWidth = 1.dp.toPx()
            )

            val labelResult = textMeasurer.measure(
                text = "${tickDb.toInt()}",
                style = ComposeTextStyle(
                    fontSize = 10.sp,
                    color = axisLabelColor
                )
            )
            drawText(
                textLayoutResult = labelResult,
                topLeft = Offset(
                    x = (plotLeft - labelResult.size.width - 6.dp.toPx()).coerceAtLeast(0f),
                    y = (y - labelResult.size.height / 2f).coerceIn(0f, size.height - labelResult.size.height)
                )
            )
        }

        // Small "LUFS" unit label at top-left above Y-axis numbers
        val unitLabel = textMeasurer.measure(
            text = "LUFS",
            style = ComposeTextStyle(
                fontSize = 9.sp,
                color = axisLabelColor,
                fontWeight = FontWeight.Medium
            )
        )
        drawText(
            textLayoutResult = unitLabel,
            topLeft = Offset(
                x = (plotLeft - unitLabel.size.width - 6.dp.toPx()).coerceAtLeast(0f),
                y = (plotTop - unitLabel.size.height - 6.dp.toPx()).coerceAtLeast(0f)
            )
        )

        // 2. Vertical X-axis gridlines & adaptive time labels
        val showTickTenths = visibleSpanSec < 20.0
        var lastLabelRight = Float.NEGATIVE_INFINITY
        for (tickSec in timeTicks) {
            val x = timeToX(tickSec)
            if (x < plotLeft - 1f || x > plotRight + 1f) continue

            drawLine(
                color = gridColor,
                start = Offset(x, plotTop),
                end = Offset(x, plotBottom),
                strokeWidth = 1.dp.toPx()
            )

            val tickText = formatTimelineTimestamp(tickSec, totalDur, showTenths = showTickTenths)
            val labelResult = textMeasurer.measure(
                text = tickText,
                style = ComposeTextStyle(
                    fontSize = 10.sp,
                    color = axisLabelColor
                )
            )
            val labelX = (x - labelResult.size.width / 2f)
                .coerceIn(plotLeft, (plotRight - labelResult.size.width).coerceAtLeast(plotLeft))
            if (labelX >= lastLabelRight + 6.dp.toPx()) {
                drawText(
                    textLayoutResult = labelResult,
                    topLeft = Offset(x = labelX, y = plotBottom + 5.dp.toPx())
                )
                lastLabelRight = labelX + labelResult.size.width
            }
        }

        // 3. Plot area border baseline
        drawLine(
            color = axisLabelColor.copy(alpha = 0.35f),
            start = Offset(plotLeft, plotBottom),
            end = Offset(plotRight, plotBottom),
            strokeWidth = 1.dp.toPx()
        )
        drawLine(
            color = axisLabelColor.copy(alpha = 0.25f),
            start = Offset(plotLeft, plotTop),
            end = Offset(plotLeft, plotBottom),
            strokeWidth = 1.dp.toPx()
        )

        // 4. Loudness curve (clipped strictly to plot area)
        clipRect(left = plotLeft, top = plotTop, right = plotRight, bottom = plotBottom) {
            when (renderData) {
                is TimelineRenderData.Envelope -> {
                    val bins = renderData.bins
                    if (bins.size >= 2) {
                        // Shaded min–max envelope polygon
                        val envelopePath = Path()
                        envelopePath.moveTo(timeToX(bins.first().timeSec), dbToY(bins.first().maxLufs))
                        for (i in 1 until bins.size) {
                            envelopePath.lineTo(timeToX(bins[i].timeSec), dbToY(bins[i].maxLufs))
                        }
                        for (i in bins.lastIndex downTo 0) {
                            envelopePath.lineTo(timeToX(bins[i].timeSec), dbToY(bins[i].minLufs))
                        }
                        envelopePath.close()
                        drawPath(path = envelopePath, color = envelopeColor)

                        // Average (energy-weighted) line over the envelope
                        val avgPath = Path()
                        avgPath.moveTo(timeToX(bins.first().timeSec), dbToY(bins.first().avgLufs))
                        for (i in 1 until bins.size) {
                            avgPath.lineTo(timeToX(bins[i].timeSec), dbToY(bins[i].avgLufs))
                        }
                        drawPath(
                            path = avgPath,
                            color = lineColor,
                            style = Stroke(
                                width = 1.6.dp.toPx(),
                                cap = StrokeCap.Round,
                                join = StrokeJoin.Round
                            )
                        )
                    }
                }

                is TimelineRenderData.ExactPoints -> {
                    val pts = renderData.points
                    if (pts.size >= 2) {
                        val areaPath = Path()
                        val linePath = Path()
                        val firstX = timeToX(pts.first().timeSec)
                        val firstY = dbToY(pts.first().lufs)
                        linePath.moveTo(firstX, firstY)
                        areaPath.moveTo(firstX, plotBottom)
                        areaPath.lineTo(firstX, firstY)

                        for (i in 1 until pts.size) {
                            val px = timeToX(pts[i].timeSec)
                            val py = dbToY(pts[i].lufs)
                            linePath.lineTo(px, py)
                            areaPath.lineTo(px, py)
                        }
                        areaPath.lineTo(timeToX(pts.last().timeSec), plotBottom)
                        areaPath.close()

                        drawPath(path = areaPath, color = envelopeColor.copy(alpha = 0.14f))
                        drawPath(
                            path = linePath,
                            color = lineColor,
                            style = Stroke(
                                width = 2.dp.toPx(),
                                cap = StrokeCap.Round,
                                join = StrokeJoin.Round
                            )
                        )
                    }
                }
            }

            // 5a. Target LUFS reference line (e.g. -14 LUFS)
            val targetDb = state.targetLufs
            if (targetDb != null && targetDb in yMin..yMax) {
                val targetY = dbToY(targetDb)
                drawLine(
                    color = targetLineColor,
                    start = Offset(plotLeft, targetY),
                    end = Offset(plotRight, targetY),
                    strokeWidth = 1.25.dp.toPx(),
                    pathEffect = PathEffect.dashPathEffect(
                        floatArrayOf(10.dp.toPx(), 4.dp.toPx(), 2.dp.toPx(), 4.dp.toPx())
                    )
                )
            }

            // 5b. Integrated LUFS dashed reference line
            val intDb = series.integratedLufs.toFloat()
            if (intDb in yMin..yMax) {
                val intY = dbToY(intDb)
                drawLine(
                    color = integratedLineColor,
                    start = Offset(plotLeft, intY),
                    end = Offset(plotRight, intY),
                    strokeWidth = 1.25.dp.toPx(),
                    pathEffect = PathEffect.dashPathEffect(
                        floatArrayOf(6.dp.toPx(), 4.dp.toPx())
                    )
                )
            }
        }

        // 6a. Target LUFS badge pill on the left edge (never overlaps INT badge on the right)
        val targetDb = state.targetLufs
        if (targetDb != null) {
            val targetLabelText = when {
                targetDb > yMax -> "↑ TARGET ${targetDb.toInt()}"
                targetDb < yMin -> "↓ TARGET ${targetDb.toInt()}"
                else -> "TARGET ${targetDb.toInt()}"
            }
            val targetLabelResult = textMeasurer.measure(
                text = targetLabelText,
                style = ComposeTextStyle(
                    fontSize = 9.sp,
                    color = targetLineColor,
                    fontWeight = FontWeight.Bold
                )
            )
            val padH = 4.dp.toPx()
            val padV = 1.5.dp.toPx()
            val pillW = targetLabelResult.size.width + padH * 2
            val pillH = targetLabelResult.size.height + padV * 2
            val pillX = plotLeft + 4.dp.toPx()
            val pillY = when {
                targetDb > yMax -> plotTop + 2.dp.toPx()
                targetDb < yMin -> plotBottom - pillH - 2.dp.toPx()
                else -> (dbToY(targetDb) - pillH - 3.dp.toPx())
                    .coerceIn(plotTop + 2.dp.toPx(), plotBottom - pillH - 2.dp.toPx())
            }

            drawRoundRect(
                color = pillBgColor.copy(alpha = 0.88f),
                topLeft = Offset(pillX, pillY),
                size = Size(pillW, pillH),
                cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx())
            )
            drawRoundRect(
                color = targetLineColor.copy(alpha = 0.45f),
                topLeft = Offset(pillX, pillY),
                size = Size(pillW, pillH),
                cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx()),
                style = Stroke(width = 1.dp.toPx())
            )
            drawText(
                textLayoutResult = targetLabelResult,
                topLeft = Offset(pillX + padH, pillY + padV)
            )
        }

        // 6b. Integrated LUFS badge pill on the right edge
        val intDb = series.integratedLufs.toFloat()
        if (intDb in yMin..yMax) {
            val intY = dbToY(intDb)
            val intLabelResult = textMeasurer.measure(
                text = "INT ${"%.1f".format(series.integratedLufs)}",
                style = ComposeTextStyle(
                    fontSize = 9.sp,
                    color = integratedLineColor,
                    fontWeight = FontWeight.Bold
                )
            )
            val padH = 4.dp.toPx()
            val padV = 1.5.dp.toPx()
            val pillW = intLabelResult.size.width + padH * 2
            val pillH = intLabelResult.size.height + padV * 2
            val pillX = (plotRight - pillW - 4.dp.toPx()).coerceAtLeast(plotLeft)
            val pillY = (intY - pillH - 3.dp.toPx()).coerceIn(plotTop + 2.dp.toPx(), plotBottom - pillH - 2.dp.toPx())

            drawRoundRect(
                color = pillBgColor.copy(alpha = 0.88f),
                topLeft = Offset(pillX, pillY),
                size = Size(pillW, pillH),
                cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx())
            )
            drawRoundRect(
                color = integratedLineColor.copy(alpha = 0.45f),
                topLeft = Offset(pillX, pillY),
                size = Size(pillW, pillH),
                cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx()),
                style = Stroke(width = 1.dp.toPx())
            )
            drawText(
                textLayoutResult = intLabelResult,
                topLeft = Offset(pillX + padH, pillY + padV)
            )
        }

        // 7. Crosshair overlay & top readout pill
        crosshairReading?.let { reading ->
            val cx = timeToX(reading.timeSec)
            if (cx in plotLeft..plotRight) {
                drawLine(
                    color = crosshairColor,
                    start = Offset(cx, plotTop),
                    end = Offset(cx, plotBottom),
                    strokeWidth = 1.5.dp.toPx()
                )

                val cy = dbToY(reading.exactLufs)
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

                val showTenths = visibleSpanSec < 60.0
                val timeStr = formatTimelineTimestamp(reading.timeSec, totalDur, showTenths = showTenths)
                val lufsStr = if (reading.exactLufs <= -69.9f) "< -70 LUFS" else "${"%.1f".format(reading.exactLufs)} LUFS"
                val rangeStr = if (reading.rangeMinLufs != null && reading.rangeMaxLufs != null) {
                    val loStr = if (reading.rangeMinLufs <= -69.9f) "-70" else "${"%.1f".format(reading.rangeMinLufs)}"
                    val hiStr = if (reading.rangeMaxLufs <= -69.9f) "-70" else "${"%.1f".format(reading.rangeMaxLufs)}"
                    " ($loStr..$hiStr)"
                } else {
                    ""
                }

                val readoutResult = textMeasurer.measure(
                    text = "$timeStr  ·  $lufsStr$rangeStr",
                    style = ComposeTextStyle(
                        fontSize = 10.sp,
                        color = colorScheme.onSurface,
                        fontWeight = FontWeight.SemiBold
                    )
                )

                val padH = 6.dp.toPx()
                val padV = 2.5.dp.toPx()
                val pillW = readoutResult.size.width + padH * 2
                val pillH = readoutResult.size.height + padV * 2
                val pillX = (cx - pillW / 2f).coerceIn(plotLeft, (plotRight - pillW).coerceAtLeast(plotLeft))
                val pillY = (plotTop - pillH - 4.dp.toPx()).coerceAtLeast(0f)

                drawRoundRect(
                    color = pillBgColor,
                    topLeft = Offset(pillX, pillY),
                    size = Size(pillW, pillH),
                    cornerRadius = CornerRadius(6.dp.toPx(), 6.dp.toPx())
                )
                drawRoundRect(
                    color = crosshairColor.copy(alpha = 0.6f),
                    topLeft = Offset(pillX, pillY),
                    size = Size(pillW, pillH),
                    cornerRadius = CornerRadius(6.dp.toPx(), 6.dp.toPx()),
                    style = Stroke(width = 1.dp.toPx())
                )
                drawText(
                    textLayoutResult = readoutResult,
                    topLeft = Offset(pillX + padH, pillY + padV)
                )
            }
        }
    }
}

internal tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
