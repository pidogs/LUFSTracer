package com.pidog.lufstracer

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextStyle as ComposeTextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun ShortTermTimelineCard(
    metrics: LufsMetrics,
    state: ChartViewState,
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

    ChartCardScaffold(
        title = "Short-Term Loudness Timeline",
        subtitle = "3 s sliding window · ${formatTimelineTimestamp(series.effectiveDurationSeconds, series.effectiveDurationSeconds)}",
        fullscreenContentDescription = "Fullscreen timeline",
        state = state,
        onExpandFullscreen = onExpandFullscreen,
        modifier = modifier
    ) {
        LufsTimelineCanvas(
            series = series,
            state = state,
            isFullscreen = false,
            modifier = Modifier
                .fillMaxWidth()
                .height(260.dp)
        )
    }
}

@Composable
internal fun LufsTimelineCanvas(
    series: LufsTimelineSeries,
    state: ChartViewState,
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
    val visibleRange = state.visibleRange(0.0, totalDur)
    val viewStartSec = visibleRange.start
    val viewEndSec = visibleRange.end
    val visibleSpanSec = visibleRange.span

    val plotWidthPx = (canvasSize.width - yAxisWidthPx - rightPadPx).coerceAtLeast(1f)
    val targetBins = (plotWidthPx / 2.2f).toInt().coerceIn(80, 750)

    val renderData = remember(series, viewStartSec, viewEndSec, targetBins) {
        series.computeRenderData(
            viewStartSec = viewStartSec,
            viewEndSec = viewEndSec,
            maxBins = targetBins
        )
    }

    val crosshairReading = remember(series, state.selectedValue, visibleSpanSec, plotWidthPx) {
        state.selectedValue?.let { t ->
            series.inspectAtTime(t, visibleSpanSec, plotWidthPx)
        }
    }

    val maxTimeTicks = if (isFullscreen) 8 else 5
    val timeTicks = remember(viewStartSec, viewEndSec, maxTimeTicks) {
        computeTimeTicks(viewStartSec, viewEndSec, maxTimeTicks)
    }

    val gestureModifier = Modifier
        .onSizeChanged { canvasSize = it }
        .chartViewportGestures(
            gestureKey = series,
            state = state,
            minValue = 0.0,
            maxValue = totalDur,
            maxZoom = series.maxZoom,
            yAxisWidthPx = yAxisWidthPx,
            rightPadPx = rightPadPx,
            isFullscreen = isFullscreen,
            haptic = haptic
        )

    Canvas(modifier = modifier.then(gestureModifier)) {
        val plot = ChartPlotArea(
            left = yAxisWidthPx,
            right = size.width - rightPadPx,
            top = topPadPx,
            bottom = size.height - bottomPadPx
        )

        val yMin = yBounds.minDb
        val yMax = yBounds.maxDb
        val ySpan = (yMax - yMin).coerceAtLeast(1f)

        fun dbToY(db: Float): Float {
            val norm = ((db - yMin) / ySpan).coerceIn(0f, 1f)
            return plot.bottom - norm * plot.height
        }

        fun timeToX(tSec: Double): Float {
            val norm = ((tSec - viewStartSec) / visibleSpanSec).toFloat()
            return plot.left + norm * plot.width
        }

        // 1. Horizontal Y-axis gridlines & labels
        for (tickDb in yBounds.ticks) {
            val y = dbToY(tickDb)
            drawLine(
                color = gridColor,
                start = Offset(plot.left, y),
                end = Offset(plot.right, y),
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
                    x = (plot.left - labelResult.size.width - 6.dp.toPx()).coerceAtLeast(0f),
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
                x = (plot.left - unitLabel.size.width - 6.dp.toPx()).coerceAtLeast(0f),
                y = (plot.top - unitLabel.size.height - 6.dp.toPx()).coerceAtLeast(0f)
            )
        )

        // 2. Vertical X-axis gridlines & adaptive time labels
        val showTickTenths = visibleSpanSec < 20.0
        var lastLabelRight = Float.NEGATIVE_INFINITY
        for (tickSec in timeTicks) {
            val x = timeToX(tickSec)
            if (x < plot.left - 1f || x > plot.right + 1f) continue

            drawLine(
                color = gridColor,
                start = Offset(x, plot.top),
                end = Offset(x, plot.bottom),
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
                .coerceIn(plot.left, (plot.right - labelResult.size.width).coerceAtLeast(plot.left))
            if (labelX >= lastLabelRight + 6.dp.toPx()) {
                drawText(
                    textLayoutResult = labelResult,
                    topLeft = Offset(x = labelX, y = plot.bottom + 5.dp.toPx())
                )
                lastLabelRight = labelX + labelResult.size.width
            }
        }

        // 3. Plot area border axes
        drawPlotBorderAxes(plot, axisLabelColor)

        // 4. Loudness curve (clipped strictly to plot area)
        clipRect(left = plot.left, top = plot.top, right = plot.right, bottom = plot.bottom) {
            when (renderData) {
                is TimelineRenderData.Envelope -> {
                    val bins = renderData.bins
                    if (bins.size >= 2) {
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
                        areaPath.moveTo(firstX, plot.bottom)
                        areaPath.lineTo(firstX, firstY)

                        for (i in 1 until pts.size) {
                            val px = timeToX(pts[i].timeSec)
                            val py = dbToY(pts[i].lufs)
                            linePath.lineTo(px, py)
                            areaPath.lineTo(px, py)
                        }
                        areaPath.lineTo(timeToX(pts.last().timeSec), plot.bottom)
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

            // 5a. Target LUFS reference line
            val targetDb = state.targetLufs
            if (targetDb != null && targetDb in yMin..yMax) {
                val targetY = dbToY(targetDb)
                drawLine(
                    color = targetLineColor,
                    start = Offset(plot.left, targetY),
                    end = Offset(plot.right, targetY),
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
                    start = Offset(plot.left, intY),
                    end = Offset(plot.right, intY),
                    strokeWidth = 1.25.dp.toPx(),
                    pathEffect = PathEffect.dashPathEffect(
                        floatArrayOf(6.dp.toPx(), 4.dp.toPx())
                    )
                )
            }
        }

        // 6a. Target LUFS badge pill on the left edge
        val padH = 4.dp.toPx()
        val padV = 1.5.dp.toPx()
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
            val pillW = targetLabelResult.size.width + padH * 2
            val pillH = targetLabelResult.size.height + padV * 2
            val pillX = plot.left + 4.dp.toPx()
            val pillY = when {
                targetDb > yMax -> plot.top + 2.dp.toPx()
                targetDb < yMin -> plot.bottom - pillH - 2.dp.toPx()
                else -> (dbToY(targetDb) - pillH - 3.dp.toPx())
                    .coerceIn(plot.top + 2.dp.toPx(), plot.bottom - pillH - 2.dp.toPx())
            }
            drawChartPill(
                layoutResult = targetLabelResult,
                x = pillX,
                y = pillY,
                width = pillW,
                height = pillH,
                padH = padH,
                padV = padV,
                bgColor = pillBgColor.copy(alpha = 0.88f),
                borderColor = targetLineColor.copy(alpha = 0.45f)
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
            val pillW = intLabelResult.size.width + padH * 2
            val pillH = intLabelResult.size.height + padV * 2
            val pillX = (plot.right - pillW - 4.dp.toPx()).coerceAtLeast(plot.left)
            val pillY = (intY - pillH - 3.dp.toPx())
                .coerceIn(plot.top + 2.dp.toPx(), plot.bottom - pillH - 2.dp.toPx())
            drawChartPill(
                layoutResult = intLabelResult,
                x = pillX,
                y = pillY,
                width = pillW,
                height = pillH,
                padH = padH,
                padV = padV,
                bgColor = pillBgColor.copy(alpha = 0.88f),
                borderColor = integratedLineColor.copy(alpha = 0.45f)
            )
        }

        // 7. Crosshair overlay & top readout pill
        crosshairReading?.let { reading ->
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
            drawChartCrosshairOverlay(
                cx = timeToX(reading.timeSec),
                cy = dbToY(reading.exactLufs),
                readoutText = "$timeStr  ·  $lufsStr$rangeStr",
                plot = plot,
                crosshairColor = crosshairColor,
                pillBgColor = pillBgColor,
                textColor = colorScheme.onSurface,
                textMeasurer = textMeasurer
            )
        }
    }
}
