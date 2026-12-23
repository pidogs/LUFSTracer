package com.pidog.lufstracer

import android.content.pm.ActivityInfo
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle as ComposeTextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot

/**
 * Shared zoom, pan, target reference, and crosshair state so entering/exiting
 * fullscreen preserves the exact viewport and inspected LUFS bucket.
 */
@Stable
class LufsHistogramState {
    var zoom by mutableFloatStateOf(1f)
    var viewStartFraction by mutableFloatStateOf(0f) // [0f, 1f - 1f/zoom]
    var selectedDb by mutableStateOf<Double?>(null)
    var targetLufs by mutableStateOf<Float?>(-14f)

    fun resetZoom() {
        zoom = 1f
        viewStartFraction = 0f
    }

    fun clearSelection() {
        selectedDb = null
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
fun rememberLufsHistogramState(key: Any?): LufsHistogramState {
    return remember(key) { LufsHistogramState() }
}

private enum class HistogramGestureMode {
    UNDECIDED,
    SCRUB,
    PAN,
    PINCH,
    RELEASED_TO_SCROLL
}

@Composable
fun ShortTermHistogramCard(
    metrics: LufsMetrics,
    state: LufsHistogramState,
    onExpandFullscreen: () -> Unit,
    modifier: Modifier = Modifier
) {
    val data = remember(metrics) { LufsHistogramData.fromMetrics(metrics) } ?: return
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
                        text = "Short-Term Histogram",
                        fontWeight = FontWeight.Bold,
                        fontSize = 16.sp
                    )
                    Text(
                        text = ".1 dB buckets · 3 s sliding window",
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
                        contentDescription = "Fullscreen histogram",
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

            LufsHistogramCanvas(
                data = data,
                state = state,
                isFullscreen = false,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(270.dp)
            )

            Spacer(modifier = Modifier.height(6.dp))

            HistogramFooterHint(
                isZoomed = isZoomed,
                hasSelection = state.selectedDb != null,
                onClearSelection = { state.clearSelection() }
            )
        }
    }
}

@Composable
fun FullscreenLufsHistogramScreen(
    fileName: String,
    metrics: LufsMetrics,
    state: LufsHistogramState,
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

    val data = remember(metrics) { LufsHistogramData.fromMetrics(metrics) }
    if (data == null) {
        LaunchedEffect(Unit) { onExitFullscreen() }
        return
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
                        text = if (fileName.isNotEmpty()) fileName else "Short-Term Histogram",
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
                        text = "Short-Term Histogram (.1 dB) · Int ${"%.1f".format(metrics.integrated)} · Peak ${"%.1f".format(data.peakDb)} LUFS$targetDeltaText",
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

                    if (state.selectedDb != null) {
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

            LufsHistogramCanvas(
                data = data,
                state = state,
                isFullscreen = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            )

            Spacer(modifier = Modifier.height(4.dp))

            HistogramFooterHint(
                isZoomed = isZoomed,
                hasSelection = false, // Clear button is already in the fullscreen header
                onClearSelection = { state.clearSelection() }
            )
        }
    }
}

@Composable
private fun HistogramFooterHint(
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

private data class ReferencePillSpec(
    val layoutResult: TextLayoutResult,
    val color: Color,
    val lineX: Float?,
    val pillX: Float,
    val pillW: Float,
    val pillH: Float,
    val dashIntervals: FloatArray
)

@Composable
private fun LufsHistogramCanvas(
    data: LufsHistogramData,
    state: LufsHistogramState,
    isFullscreen: Boolean,
    modifier: Modifier = Modifier
) {
    val colorScheme = MaterialTheme.colorScheme
    val barColor = colorScheme.primary
    val selectedBarColor = colorScheme.tertiary
    val zeroBarColor = colorScheme.outlineVariant
    val gridColor = colorScheme.onSurface.copy(alpha = 0.14f)
    val axisLabelColor = colorScheme.onSurfaceVariant
    val integratedLineColor = colorScheme.error
    val peakLineColor = colorScheme.tertiary
    val targetLineColor = targetReferenceColor(colorScheme.surface)
    val crosshairColor = colorScheme.tertiary
    val pillBgColor = colorScheme.surface
    val textMeasurer = rememberTextMeasurer()
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current

    var canvasSize by remember { mutableStateOf(IntSize.Zero) }

    val yAxisWidthPx = with(density) { 40.dp.toPx() }
    val rightPadPx = with(density) { 10.dp.toPx() }
    val topPadPx = with(density) { 26.dp.toPx() }
    val bottomPadPx = with(density) { 26.dp.toPx() }

    val totalSpanDb = data.spanDb
    val visibleFrac = 1.0 / state.zoom.toDouble()
    val viewMinDb = data.minDb + state.viewStartFraction.toDouble() * totalSpanDb
    val viewMaxDb = (viewMinDb + visibleFrac * totalSpanDb).coerceAtMost(data.maxDb)
    val visibleSpanDb = (viewMaxDb - viewMinDb).coerceAtLeast(0.1)

    val maxDbTicks = if (isFullscreen) 10 else 6
    val dbAxisTicks = remember(viewMinDb, viewMaxDb, maxDbTicks) {
        computeDbTicks(viewMinDb, viewMaxDb, maxDbTicks)
    }

    val crosshairReading = remember(data, state.selectedDb) {
        state.selectedDb?.let { data.inspectAtDb(it) }
    }

    fun xToDb(xPx: Float, currentPlotWidth: Float): Double {
        val frac = ((xPx - yAxisWidthPx) / currentPlotWidth).coerceIn(0f, 1f).toDouble()
        val curVisibleFrac = 1.0 / state.zoom.toDouble()
        val curStartDb = data.minDb + state.viewStartFraction.toDouble() * totalSpanDb
        return (curStartDb + frac * curVisibleFrac * totalSpanDb).coerceIn(data.minDb, data.maxDb)
    }

    fun xToViewFraction(xPx: Float, currentPlotWidth: Float): Float {
        return ((xPx - yAxisWidthPx) / currentPlotWidth).coerceIn(0f, 1f)
    }

    val gestureModifier = Modifier
        .onSizeChanged { canvasSize = it }
        .pointerInput(data, isFullscreen) {
            val touchSlop = viewConfiguration.touchSlop
            val longPressTimeoutMs = viewConfiguration.longPressTimeoutMillis

            awaitEachGesture {
                val firstDown = awaitFirstDown(requireUnconsumed = false)
                val downPos = firstDown.position
                val downUptimeMs = SystemClock.uptimeMillis()

                var mode = HistogramGestureMode.UNDECIDED
                var lastX = downPos.x
                var prevPinchSpan = 0f
                var prevPinchCentroidX = 0f
                var hadMultiTouch = false

                while (true) {
                    val currentPlotWidth = (size.width - yAxisWidthPx - rightPadPx).coerceAtLeast(1f)
                    val remainingForLongPress = if (mode == HistogramGestureMode.UNDECIDED && state.zoom > 1.02f) {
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
                        if (mode == HistogramGestureMode.UNDECIDED) {
                            mode = HistogramGestureMode.SCRUB
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            state.selectedDb = xToDb(lastX, currentPlotWidth)
                        }
                        continue
                    }

                    val pressed = event.changes.filter { it.pressed }

                    if (pressed.isEmpty()) {
                        if (mode == HistogramGestureMode.UNDECIDED && !hadMultiTouch) {
                            state.selectedDb = xToDb(downPos.x, currentPlotWidth)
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

                        if (mode != HistogramGestureMode.PINCH) {
                            mode = HistogramGestureMode.PINCH
                            prevPinchSpan = span
                            prevPinchCentroidX = centroidX
                        } else {
                            if (prevPinchSpan > 12f && span > 12f) {
                                val zoomFactor = span / prevPinchSpan
                                val anchorFrac = xToViewFraction(centroidX, currentPlotWidth)
                                state.applyZoom(
                                    newZoom = state.zoom * zoomFactor,
                                    anchorFractionInView = anchorFrac,
                                    maxZoom = data.maxZoom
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
                    if (mode == HistogramGestureMode.PINCH) {
                        val p = pressed[0]
                        lastX = p.position.x
                        p.consume()
                        continue
                    }

                    if (mode == HistogramGestureMode.RELEASED_TO_SCROLL) {
                        continue
                    }

                    val change: PointerInputChange = pressed[0]
                    val curPos = change.position
                    val dxFromDown = curPos.x - downPos.x
                    val dyFromDown = curPos.y - downPos.y

                    if (mode == HistogramGestureMode.UNDECIDED) {
                        val dist = hypot(dxFromDown.toDouble(), dyFromDown.toDouble()).toFloat()
                        if (dist > touchSlop) {
                            if (!isFullscreen && abs(dyFromDown) > abs(dxFromDown) * 1.2f) {
                                mode = HistogramGestureMode.RELEASED_TO_SCROLL
                                continue
                            }
                            mode = if (state.zoom <= 1.02f) {
                                HistogramGestureMode.SCRUB
                            } else {
                                HistogramGestureMode.PAN
                            }
                            lastX = curPos.x
                        }
                    }

                    when (mode) {
                        HistogramGestureMode.SCRUB -> {
                            state.selectedDb = xToDb(curPos.x, currentPlotWidth)
                            lastX = curPos.x
                            if (change.positionChanged()) change.consume()
                        }
                        HistogramGestureMode.PAN -> {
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

        val maxPercent = data.yBounds.maxPercent.coerceAtLeast(0.1)

        fun percentToY(percent: Double): Float {
            val norm = (percent / maxPercent).coerceIn(0.0, 1.0).toFloat()
            return plotBottom - norm * plotH
        }

        fun dbToX(db: Double): Float {
            val norm = ((db - viewMinDb) / visibleSpanDb).toFloat()
            return plotLeft + norm * plotW
        }

        // 1. Horizontal Y-axis gridlines & % labels
        for (tickPercent in data.yBounds.ticks) {
            val y = percentToY(tickPercent)
            drawLine(
                color = gridColor,
                start = Offset(plotLeft, y),
                end = Offset(plotRight, y),
                strokeWidth = 1.dp.toPx()
            )

            val labelResult = textMeasurer.measure(
                text = formatPercentTick(tickPercent, data.yBounds.gridStepPercent),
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

        // Small "%" unit label at top-left above Y-axis numbers
        val unitLabel = textMeasurer.measure(
            text = "%",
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

        // 2. Vertical X-axis gridlines & adaptive LUFS labels
        var lastLabelRight = Float.NEGATIVE_INFINITY
        for (tickDb in dbAxisTicks.ticks) {
            val x = dbToX(tickDb)
            if (x < plotLeft - 1f || x > plotRight + 1f) continue

            drawLine(
                color = gridColor,
                start = Offset(x, plotTop),
                end = Offset(x, plotBottom),
                strokeWidth = 1.dp.toPx()
            )

            val labelResult = textMeasurer.measure(
                text = formatDbTick(tickDb, dbAxisTicks.stepDb),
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

        // Small "LUFS" unit label near bottom-left under Y-axis
        val xUnitLabel = textMeasurer.measure(
            text = "LUFS",
            style = ComposeTextStyle(
                fontSize = 9.sp,
                color = axisLabelColor,
                fontWeight = FontWeight.Medium
            )
        )
        drawText(
            textLayoutResult = xUnitLabel,
            topLeft = Offset(
                x = (plotLeft - xUnitLabel.size.width - 6.dp.toPx()).coerceAtLeast(0f),
                y = (plotBottom + 5.dp.toPx()).coerceAtMost(size.height - xUnitLabel.size.height)
            )
        )

        // 3. Plot area border axes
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

        // 4. Histogram bars (clipped strictly to plot area)
        val selectedBucketStartDb = crosshairReading?.bucket?.rangeStartDb
        val bucketWidthPx = (0.1 / visibleSpanDb * plotW).toFloat()
        val gapPx = if (bucketWidthPx > 3.dp.toPx()) 0.5.dp.toPx() else 0f

        val firstVisibleIdx = floor((viewMinDb - data.minDb) * 10.0).toInt().coerceIn(0, data.buckets.lastIndex)
        val lastVisibleIdx = ceil((viewMaxDb - data.minDb) * 10.0).toInt().coerceIn(0, data.buckets.lastIndex)

        clipRect(left = plotLeft, top = plotTop, right = plotRight, bottom = plotBottom) {
            for (i in firstVisibleIdx..lastVisibleIdx) {
                val bucket = data.buckets[i]
                val bLeftDb = bucket.rangeStartDb / 10.0
                val x = dbToX(bLeftDb)
                val barX = x + gapPx
                val barW = (bucketWidthPx - gapPx * 2f).coerceAtLeast(1f)
                val isSelected = selectedBucketStartDb == bucket.rangeStartDb

                if (bucket.count > 0) {
                    val pct = data.bucketPercent(bucket)
                    val topY = percentToY(pct)
                    val barH = (plotBottom - topY).coerceAtLeast(2.dp.toPx())
                    drawRect(
                        color = if (isSelected) selectedBarColor else barColor,
                        topLeft = Offset(barX, plotBottom - barH),
                        size = Size(barW, barH)
                    )
                } else {
                    val zeroH = 2.dp.toPx()
                    drawRect(
                        color = if (isSelected) selectedBarColor.copy(alpha = 0.65f) else zeroBarColor,
                        topLeft = Offset(barX, plotBottom - zeroH),
                        size = Size(barW, zeroH)
                    )
                }
            }
        }

        // 5. Build & pack reference pills (Target, Peak, Integrated) so they never overlap
        val pillPadH = 4.dp.toPx()
        val pillPadV = 1.5.dp.toPx()
        val pillGapH = 4.dp.toPx()
        val pillGapV = 3.dp.toPx()

        val specs = mutableListOf<ReferencePillSpec>()

        // Target LUFS reference
        val targetDb = state.targetLufs
        if (targetDb != null) {
            val targetD = targetDb.toDouble()
            val targetLabelText = when {
                targetD < viewMinDb -> "← TARGET ${targetDb.toInt()}"
                targetD > viewMaxDb -> "TARGET ${targetDb.toInt()} →"
                else -> "TARGET ${targetDb.toInt()}"
            }
            val layout = textMeasurer.measure(
                text = targetLabelText,
                style = ComposeTextStyle(
                    fontSize = 9.sp,
                    color = targetLineColor,
                    fontWeight = FontWeight.Bold
                )
            )
            val pillW = layout.size.width + pillPadH * 2
            val pillH = layout.size.height + pillPadV * 2
            val lineX = if (targetD in viewMinDb..viewMaxDb) dbToX(targetD) else null
            val pillX = when {
                targetD < viewMinDb -> plotLeft + 4.dp.toPx()
                targetD > viewMaxDb -> (plotRight - pillW - 4.dp.toPx()).coerceAtLeast(plotLeft)
                else -> (dbToX(targetD) - pillW / 2f).coerceIn(plotLeft + 2.dp.toPx(), (plotRight - pillW - 2.dp.toPx()).coerceAtLeast(plotLeft))
            }
            specs.add(
                ReferencePillSpec(
                    layoutResult = layout,
                    color = targetLineColor,
                    lineX = lineX,
                    pillX = pillX,
                    pillW = pillW,
                    pillH = pillH,
                    dashIntervals = floatArrayOf(10.dp.toPx(), 4.dp.toPx(), 2.dp.toPx(), 4.dp.toPx())
                )
            )
        }

        // Histogram Peak (Mode) reference
        if (data.peakCenterDb in viewMinDb..viewMaxDb) {
            val peakX = dbToX(data.peakCenterDb)
            val layout = textMeasurer.measure(
                text = "PEAK ${"%.1f".format(data.peakDb)}",
                style = ComposeTextStyle(
                    fontSize = 9.sp,
                    color = peakLineColor,
                    fontWeight = FontWeight.Bold
                )
            )
            val pillW = layout.size.width + pillPadH * 2
            val pillH = layout.size.height + pillPadV * 2
            val pillX = (peakX - pillW / 2f)
                .coerceIn(plotLeft + 2.dp.toPx(), (plotRight - pillW - 2.dp.toPx()).coerceAtLeast(plotLeft))
            specs.add(
                ReferencePillSpec(
                    layoutResult = layout,
                    color = peakLineColor,
                    lineX = peakX,
                    pillX = pillX,
                    pillW = pillW,
                    pillH = pillH,
                    dashIntervals = floatArrayOf(6.dp.toPx(), 4.dp.toPx())
                )
            )
        }

        // Integrated LUFS reference
        if (data.integratedLufs in viewMinDb..viewMaxDb) {
            val intX = dbToX(data.integratedLufs)
            val layout = textMeasurer.measure(
                text = "INT ${"%.1f".format(data.integratedLufs)}",
                style = ComposeTextStyle(
                    fontSize = 9.sp,
                    color = integratedLineColor,
                    fontWeight = FontWeight.Bold
                )
            )
            val pillW = layout.size.width + pillPadH * 2
            val pillH = layout.size.height + pillPadV * 2
            val pillX = (intX - pillW / 2f)
                .coerceIn(plotLeft + 2.dp.toPx(), (plotRight - pillW - 2.dp.toPx()).coerceAtLeast(plotLeft))
            specs.add(
                ReferencePillSpec(
                    layoutResult = layout,
                    color = integratedLineColor,
                    lineX = intX,
                    pillX = pillX,
                    pillW = pillW,
                    pillH = pillH,
                    dashIntervals = floatArrayOf(6.dp.toPx(), 4.dp.toPx())
                )
            )
        }

        // Greedy row assignment to prevent any pill overlap
        val rowIntervals = mutableListOf<MutableList<Pair<Float, Float>>>()
        val rowYStarts = mutableListOf<Float>()
        val pillYs = FloatArray(specs.size)

        for (i in specs.indices) {
            val s = specs[i]
            val left = s.pillX
            val right = s.pillX + s.pillW
            var assignedRow = -1
            for (r in rowIntervals.indices) {
                val overlaps = rowIntervals[r].any { (a, b) ->
                    left < b + pillGapH && a < right + pillGapH
                }
                if (!overlaps) {
                    assignedRow = r
                    break
                }
            }
            if (assignedRow == -1) {
                assignedRow = rowIntervals.size
                rowIntervals.add(mutableListOf())
                val yStart = if (assignedRow == 0) {
                    plotTop + 2.dp.toPx()
                } else {
                    rowYStarts[assignedRow - 1] + s.pillH + pillGapV
                }
                rowYStarts.add(yStart)
            }
            rowIntervals[assignedRow].add(left to right)
            pillYs[i] = rowYStarts[assignedRow]
        }

        // Draw dashed vertical lines first (behind pills)
        clipRect(left = plotLeft, top = plotTop, right = plotRight, bottom = plotBottom) {
            for (i in specs.indices) {
                val s = specs[i]
                val lx = s.lineX ?: continue
                val lineTop = (pillYs[i] + s.pillH).coerceIn(plotTop, plotBottom)
                drawLine(
                    color = s.color,
                    start = Offset(lx, lineTop),
                    end = Offset(lx, plotBottom),
                    strokeWidth = 1.25.dp.toPx(),
                    pathEffect = PathEffect.dashPathEffect(s.dashIntervals)
                )
            }
        }

        // Draw reference pills on top of lines
        for (i in specs.indices) {
            val s = specs[i]
            val py = pillYs[i].coerceIn(plotTop + 2.dp.toPx(), (plotBottom - s.pillH - 2.dp.toPx()).coerceAtLeast(plotTop))
            drawRoundRect(
                color = pillBgColor.copy(alpha = 0.90f),
                topLeft = Offset(s.pillX, py),
                size = Size(s.pillW, s.pillH),
                cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx())
            )
            drawRoundRect(
                color = s.color.copy(alpha = 0.45f),
                topLeft = Offset(s.pillX, py),
                size = Size(s.pillW, s.pillH),
                cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx()),
                style = Stroke(width = 1.dp.toPx())
            )
            drawText(
                textLayoutResult = s.layoutResult,
                topLeft = Offset(s.pillX + pillPadH, py + pillPadV)
            )
        }

        // 6. Crosshair overlay & top readout pill
        crosshairReading?.let { reading ->
            val centerDb = (reading.bucket.rangeStartDb + 0.5) / 10.0
            val cx = dbToX(centerDb)
            if (cx in plotLeft..plotRight) {
                drawLine(
                    color = crosshairColor,
                    start = Offset(cx, plotTop),
                    end = Offset(cx, plotBottom),
                    strokeWidth = 1.5.dp.toPx()
                )

                val cy = percentToY(reading.percentage)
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

                val dbStr = "${"%.1f".format(reading.lufsDb)} LUFS"
                val durStr = formatHistogramDuration(reading.durationSeconds)
                val pctStr = "${"%.1f".format(reading.percentage)}%"
                val readoutResult = textMeasurer.measure(
                    text = "$dbStr  ·  $durStr ($pctStr)",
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
