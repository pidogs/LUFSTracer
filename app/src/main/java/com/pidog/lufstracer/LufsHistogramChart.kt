package com.pidog.lufstracer

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle as ComposeTextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.ceil
import kotlin.math.floor

@Composable
fun ShortTermHistogramCard(
    metrics: LufsMetrics,
    state: ChartViewState,
    onExpandFullscreen: () -> Unit,
    modifier: Modifier = Modifier
) {
    val data = remember(metrics) { LufsHistogramData.fromMetrics(metrics) } ?: return

    ChartCardScaffold(
        title = "Short-Term Histogram",
        subtitle = ".1 dB buckets · 3 s sliding window",
        fullscreenContentDescription = "Fullscreen histogram",
        state = state,
        onExpandFullscreen = onExpandFullscreen,
        modifier = modifier
    ) {
        LufsHistogramCanvas(
            data = data,
            state = state,
            isFullscreen = false,
            modifier = Modifier
                .fillMaxWidth()
                .height(270.dp)
        )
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
internal fun LufsHistogramCanvas(
    data: LufsHistogramData,
    state: ChartViewState,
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

    val yAxisWidthPx = with(density) { 40.dp.toPx() }
    val rightPadPx = with(density) { 10.dp.toPx() }
    val topPadPx = with(density) { 26.dp.toPx() }
    val bottomPadPx = with(density) { 26.dp.toPx() }

    val visibleRange = state.visibleRange(data.minDb, data.maxDb)
    val viewMinDb = visibleRange.start
    val viewMaxDb = visibleRange.end
    val visibleSpanDb = visibleRange.span

    val maxDbTicks = if (isFullscreen) 10 else 6
    val dbAxisTicks = remember(viewMinDb, viewMaxDb, maxDbTicks) {
        computeDbTicks(viewMinDb, viewMaxDb, maxDbTicks)
    }

    val crosshairReading = remember(data, state.selectedValue) {
        state.selectedValue?.let { data.inspectAtDb(it) }
    }

    val gestureModifier = Modifier.chartViewportGestures(
        gestureKey = data,
        state = state,
        minValue = data.minDb,
        maxValue = data.maxDb,
        maxZoom = data.maxZoom,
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

        val maxPercent = data.yBounds.maxPercent.coerceAtLeast(0.1)

        fun percentToY(percent: Double): Float {
            val norm = (percent / maxPercent).coerceIn(0.0, 1.0).toFloat()
            return plot.bottom - norm * plot.height
        }

        fun dbToX(db: Double): Float {
            val norm = ((db - viewMinDb) / visibleSpanDb).toFloat()
            return plot.left + norm * plot.width
        }

        // 1. Horizontal Y-axis gridlines & % labels
        for (tickPercent in data.yBounds.ticks) {
            val y = percentToY(tickPercent)
            drawLine(
                color = gridColor,
                start = Offset(plot.left, y),
                end = Offset(plot.right, y),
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
                    x = (plot.left - labelResult.size.width - 6.dp.toPx()).coerceAtLeast(0f),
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
                x = (plot.left - unitLabel.size.width - 6.dp.toPx()).coerceAtLeast(0f),
                y = (plot.top - unitLabel.size.height - 6.dp.toPx()).coerceAtLeast(0f)
            )
        )

        // 2. Vertical X-axis gridlines & adaptive LUFS labels
        var lastLabelRight = Float.NEGATIVE_INFINITY
        for (tickDb in dbAxisTicks.ticks) {
            val x = dbToX(tickDb)
            if (x < plot.left - 1f || x > plot.right + 1f) continue

            drawLine(
                color = gridColor,
                start = Offset(x, plot.top),
                end = Offset(x, plot.bottom),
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
                .coerceIn(plot.left, (plot.right - labelResult.size.width).coerceAtLeast(plot.left))
            if (labelX >= lastLabelRight + 6.dp.toPx()) {
                drawText(
                    textLayoutResult = labelResult,
                    topLeft = Offset(x = labelX, y = plot.bottom + 5.dp.toPx())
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
                x = (plot.left - xUnitLabel.size.width - 6.dp.toPx()).coerceAtLeast(0f),
                y = (plot.bottom + 5.dp.toPx()).coerceAtMost(size.height - xUnitLabel.size.height)
            )
        )

        // 3. Plot area border axes
        drawPlotBorderAxes(plot, axisLabelColor)

        // 4. Histogram bars (clipped strictly to plot area)
        val selectedBucketStartDb = crosshairReading?.bucket?.rangeStartDb
        val bucketWidthPx = (0.1 / visibleSpanDb * plot.width).toFloat()
        val gapPx = if (bucketWidthPx > 3.dp.toPx()) 0.5.dp.toPx() else 0f

        val firstVisibleIdx = floor((viewMinDb - data.minDb) * 10.0).toInt().coerceIn(0, data.buckets.lastIndex)
        val lastVisibleIdx = ceil((viewMaxDb - data.minDb) * 10.0).toInt().coerceIn(0, data.buckets.lastIndex)

        clipRect(left = plot.left, top = plot.top, right = plot.right, bottom = plot.bottom) {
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
                    val barH = (plot.bottom - topY).coerceAtLeast(2.dp.toPx())
                    drawRect(
                        color = if (isSelected) selectedBarColor else barColor,
                        topLeft = Offset(barX, plot.bottom - barH),
                        size = Size(barW, barH)
                    )
                } else {
                    val zeroH = 2.dp.toPx()
                    drawRect(
                        color = if (isSelected) selectedBarColor.copy(alpha = 0.65f) else zeroBarColor,
                        topLeft = Offset(barX, plot.bottom - zeroH),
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
                targetD < viewMinDb -> plot.left + 4.dp.toPx()
                targetD > viewMaxDb -> (plot.right - pillW - 4.dp.toPx()).coerceAtLeast(plot.left)
                else -> (dbToX(targetD) - pillW / 2f)
                    .coerceIn(plot.left + 2.dp.toPx(), (plot.right - pillW - 2.dp.toPx()).coerceAtLeast(plot.left))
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
                .coerceIn(plot.left + 2.dp.toPx(), (plot.right - pillW - 2.dp.toPx()).coerceAtLeast(plot.left))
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
                .coerceIn(plot.left + 2.dp.toPx(), (plot.right - pillW - 2.dp.toPx()).coerceAtLeast(plot.left))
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
                    plot.top + 2.dp.toPx()
                } else {
                    rowYStarts[assignedRow - 1] + s.pillH + pillGapV
                }
                rowYStarts.add(yStart)
            }
            rowIntervals[assignedRow].add(left to right)
            pillYs[i] = rowYStarts[assignedRow]
        }

        // Draw dashed vertical lines first (behind pills)
        clipRect(left = plot.left, top = plot.top, right = plot.right, bottom = plot.bottom) {
            for (i in specs.indices) {
                val s = specs[i]
                val lx = s.lineX ?: continue
                val lineTop = (pillYs[i] + s.pillH).coerceIn(plot.top, plot.bottom)
                drawLine(
                    color = s.color,
                    start = Offset(lx, lineTop),
                    end = Offset(lx, plot.bottom),
                    strokeWidth = 1.25.dp.toPx(),
                    pathEffect = PathEffect.dashPathEffect(s.dashIntervals)
                )
            }
        }

        // Draw reference pills on top of lines
        for (i in specs.indices) {
            val s = specs[i]
            val py = pillYs[i].coerceIn(
                plot.top + 2.dp.toPx(),
                (plot.bottom - s.pillH - 2.dp.toPx()).coerceAtLeast(plot.top)
            )
            drawChartPill(
                layoutResult = s.layoutResult,
                x = s.pillX,
                y = py,
                width = s.pillW,
                height = s.pillH,
                padH = pillPadH,
                padV = pillPadV,
                bgColor = pillBgColor.copy(alpha = 0.90f),
                borderColor = s.color.copy(alpha = 0.45f)
            )
        }

        // 6. Crosshair overlay & top readout pill
        crosshairReading?.let { reading ->
            val centerDb = (reading.bucket.rangeStartDb + 0.5) / 10.0
            val dbStr = "${"%.1f".format(reading.lufsDb)} LUFS"
            val durStr = formatHistogramDuration(reading.durationSeconds)
            val pctStr = "${"%.1f".format(reading.percentage)}%"
            drawChartCrosshairOverlay(
                cx = dbToX(centerDb),
                cy = percentToY(reading.percentage),
                readoutText = "$dbStr  ·  $durStr ($pctStr)",
                plot = plot,
                crosshairColor = crosshairColor,
                pillBgColor = pillBgColor,
                textColor = colorScheme.onSurface,
                textMeasurer = textMeasurer
            )
        }
    }
}
