package com.melonhu.indexrecord.ui.stats

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import com.melonhu.indexrecord.R
import com.melonhu.indexrecord.logic.BarData
import com.melonhu.indexrecord.logic.StatsChartMetric
import kotlin.math.roundToInt

private val LABEL_AREA_HEIGHT = 25.dp
private val BAR_TOP_PADDING = 8.dp
private val MIN_BAR_WIDTH = 3.dp
private val MAX_BAR_WIDTH = 22.dp

internal class BarChartTooltipPositionProvider(
    private val selectedIndex: Int,
    private val barCount: Int,
    private val barHeightRatio: Float,
    private val labelAreaHeightPx: Int,
    private val topBarPaddingPx: Int,
    private val minBarWidthPx: Float,
    private val maxBarWidthPx: Float,
    private val gapPx: Int,
    private val marginPx: Int
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize
    ): IntOffset {
        if (barCount <= 0) return anchorBounds.topLeft
        val safeIdx = selectedIndex.coerceIn(0, barCount - 1)
        val slotW = anchorBounds.width.toFloat() / barCount.toFloat()
        val barHalfW = ((slotW * 0.65f).coerceIn(minBarWidthPx, maxBarWidthPx) / 2f).roundToInt()
        val anchorCenterX = anchorBounds.left + ((safeIdx + 0.5f) * slotW).roundToInt()

        val barsBottom = anchorBounds.bottom - labelAreaHeightPx
        val maxBarH = (barsBottom - anchorBounds.top - topBarPaddingPx).coerceAtLeast(0)
        val barTopY = barsBottom - (barHeightRatio.coerceIn(0f, 1f) * maxBarH).roundToInt()

        val rightX = anchorCenterX + barHalfW + gapPx
        val leftX = anchorCenterX - barHalfW - gapPx - popupContentSize.width
        val spaceRight = (windowSize.width - marginPx) - rightX
        val spaceLeft = (anchorCenterX - barHalfW - gapPx) - marginPx
        val rawX = when {
            popupContentSize.width <= spaceRight -> rightX
            popupContentSize.width <= spaceLeft -> leftX
            spaceRight >= spaceLeft -> rightX
            else -> leftX
        }
        val maxX = (windowSize.width - popupContentSize.width - marginPx).coerceAtLeast(marginPx)
        val x = rawX.coerceIn(marginPx, maxX)

        val maxY = (windowSize.height - popupContentSize.height - marginPx).coerceAtLeast(marginPx)
        val preferredY = barTopY - popupContentSize.height / 2
        val y = preferredY.coerceIn(marginPx, maxY)

        return IntOffset(x, y)
    }
}

@Composable
internal fun StackedBarChart(
    bars: List<BarData>,
    maxValue: Long,
    metric: StatsChartMetric,
    selectedIndex: Int?,
    onSelectIndex: (Int?) -> Unit,
    showLabelIndices: Set<Int>,
    chartHeight: Dp = 175.dp
) {
    if (bars.isEmpty()) return

    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer()
    val labelTextStyle = MaterialTheme.typography.labelSmall
    val outlineColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
    val labelColor = MaterialTheme.colorScheme.outline
    val activeLabelColor = MaterialTheme.colorScheme.primary
    val selectionBgColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
    val axisPointerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
    val axisPointerEffect = remember { PathEffect.dashPathEffect(floatArrayOf(6f, 6f), 0f) }
    val emptyBarColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f)

    val n = bars.size
    val safeMax = if (maxValue <= 0L) 1L else maxValue

    val currentSelectedIndex by rememberUpdatedState(selectedIndex)
    val currentOnSelectIndex by rememberUpdatedState(onSelectIndex)

    val labelAreaHeightPx = with(density) { LABEL_AREA_HEIGHT.roundToPx() }
    val topBarPaddingPx = with(density) { BAR_TOP_PADDING.roundToPx() }
    val minBarWidthPx = with(density) { MIN_BAR_WIDTH.toPx() }
    val maxBarWidthPx = with(density) { MAX_BAR_WIDTH.toPx() }
    val gapPx = with(density) { 8.dp.roundToPx() }
    val marginPx = with(density) { 12.dp.roundToPx() }

    Box(modifier = Modifier.fillMaxWidth()) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(chartHeight)
                .pointerInput(bars) {
                    detectTapGestures { offset ->
                        val slotW = size.width / n.toFloat()
                        val tappedIdx = (offset.x / slotW).toInt().coerceIn(0, n - 1)
                        if (currentSelectedIndex == tappedIdx) {
                            currentOnSelectIndex(null)
                        } else {
                            currentOnSelectIndex(tappedIdx)
                        }
                    }
                }
                .pointerInput(bars) {
                    detectHorizontalDragGestures(
                        onDragStart = { offset ->
                            val slotW = size.width / n.toFloat()
                            val tappedIdx = (offset.x / slotW).toInt().coerceIn(0, n - 1)
                            currentOnSelectIndex(tappedIdx)
                        },
                        onHorizontalDrag = { change, _ ->
                            val slotW = size.width / n.toFloat()
                            val tappedIdx = (change.position.x / slotW).toInt().coerceIn(0, n - 1)
                            currentOnSelectIndex(tappedIdx)
                        }
                    )
                }
        ) {
            val canvasW = size.width
            val canvasH = size.height
            val labelAreaHeight = LABEL_AREA_HEIGHT.toPx()
            val barsH = canvasH - labelAreaHeight

            val slotW = canvasW / n.toFloat()
            val barW = (slotW * 0.65f).coerceIn(MIN_BAR_WIDTH.toPx(), MAX_BAR_WIDTH.toPx())

            // 1. 绘制水平刻度参考线
            val midY = barsH / 2f
            drawLine(
                color = outlineColor,
                start = Offset(0f, 0f),
                end = Offset(canvasW, 0f),
                strokeWidth = 1f
            )
            drawLine(
                color = outlineColor.copy(alpha = 0.25f),
                start = Offset(0f, midY),
                end = Offset(canvasW, midY),
                strokeWidth = 1f
            )
            drawLine(
                color = outlineColor,
                start = Offset(0f, barsH - 1f),
                end = Offset(canvasW, barsH - 1f),
                strokeWidth = 1.5f
            )

            // 2. 绘制每个柱体和选中高亮
            for (i in 0 until n) {
                val bar = bars[i]
                val centerX = (i + 0.5f) * slotW
                val x = centerX - barW / 2f
                val isSelected = selectedIndex == i

                if (isSelected) {
                    drawRoundRect(
                        color = selectionBgColor,
                        topLeft = Offset(i * slotW, 0f),
                        size = Size(slotW, barsH),
                        cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx())
                    )
                    drawLine(
                        color = axisPointerColor,
                        start = Offset(centerX, 0f),
                        end = Offset(centerX, barsH),
                        strokeWidth = 1.dp.toPx(),
                        pathEffect = axisPointerEffect
                    )
                }

                val value = bar.metricValue(metric)
                if (value <= 0L) {
                    drawRoundRect(
                        color = emptyBarColor,
                        topLeft = Offset(x, barsH - 3.dp.toPx()),
                        size = Size(barW, 3.dp.toPx()),
                        cornerRadius = CornerRadius(1.5.dp.toPx(), 1.5.dp.toPx())
                    )
                } else {
                    val maxBarH = (barsH - BAR_TOP_PADDING.toPx()).coerceAtLeast(0f)
                    val totalH = ((value.toFloat() / safeMax.toFloat()) * maxBarH)
                        .coerceAtLeast(4.dp.toPx())

                    val barPath = Path().apply {
                        addRoundRect(
                            androidx.compose.ui.geometry.RoundRect(
                                left = x,
                                top = barsH - totalH,
                                right = x + barW,
                                bottom = barsH,
                                topLeftCornerRadius = CornerRadius(3.5.dp.toPx(), 3.5.dp.toPx()),
                                topRightCornerRadius = CornerRadius(3.5.dp.toPx(), 3.5.dp.toPx()),
                                bottomLeftCornerRadius = CornerRadius.Zero,
                                bottomRightCornerRadius = CornerRadius.Zero
                            )
                        )
                    }

                    clipPath(barPath) {
                        var currentBottom = barsH
                        if (metric == StatsChartMetric.RECORD_COUNT) {
                            val sortedApps = bar.appCounts.entries.sortedByDescending { it.value }
                            for ((pkg, count) in sortedApps) {
                                val segmentH = (count.toFloat() / bar.totalCount.toFloat()) * totalH
                                val topY = currentBottom - segmentH
                                drawRect(
                                    color = colorFromPackage(pkg),
                                    topLeft = Offset(x, topY),
                                    size = Size(barW, segmentH)
                                )
                                currentBottom = topY
                            }
                        } else if (bar.totalWords > 0L) {
                            // For AVG_WORDS_PER_ITEM, each app's contribution to W/N is w_a/N, so shares match w_a/W.
                            val sortedApps = bar.appWords.entries.sortedByDescending { it.value }
                            for ((pkg, words) in sortedApps) {
                                val segmentH = (words.toFloat() / bar.totalWords.toFloat()) * totalH
                                val topY = currentBottom - segmentH
                                drawRect(
                                    color = colorFromPackage(pkg),
                                    topLeft = Offset(x, topY),
                                    size = Size(barW, segmentH)
                                )
                                currentBottom = topY
                            }
                        }
                    }
                }
            }

            // 3. 绘制完美对齐的 X 轴文本
            for (i in showLabelIndices) {
                if (i !in 0 until n) continue
                val bar = bars[i]
                val isSelected = selectedIndex == i
                val textLayoutResult = textMeasurer.measure(
                    text = bar.label,
                    style = labelTextStyle.copy(
                        color = if (isSelected) activeLabelColor else labelColor,
                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal
                    )
                )
                val textW = textLayoutResult.size.width
                val centerX = (i + 0.5f) * slotW
                val textX = (centerX - textW / 2f).coerceIn(0f, (canvasW - textW).coerceAtLeast(0f))
                val textY = barsH + 6.dp.toPx()

                drawText(
                    textLayoutResult = textLayoutResult,
                    topLeft = Offset(textX, textY)
                )
            }
        }

        if (selectedIndex != null && selectedIndex in bars.indices) {
            val selectedBar = bars[selectedIndex]
            val ratio = (selectedBar.metricValue(metric).toFloat() / safeMax.toFloat()).coerceIn(0f, 1f)
            val positionProvider = remember(
                selectedIndex,
                n,
                ratio,
                labelAreaHeightPx,
                topBarPaddingPx,
                minBarWidthPx,
                maxBarWidthPx,
                gapPx,
                marginPx
            ) {
                BarChartTooltipPositionProvider(
                    selectedIndex = selectedIndex,
                    barCount = n,
                    barHeightRatio = ratio,
                    labelAreaHeightPx = labelAreaHeightPx,
                    topBarPaddingPx = topBarPaddingPx,
                    minBarWidthPx = minBarWidthPx,
                    maxBarWidthPx = maxBarWidthPx,
                    gapPx = gapPx,
                    marginPx = marginPx
                )
            }
            Popup(
                popupPositionProvider = positionProvider,
                properties = PopupProperties(
                    focusable = false,
                    dismissOnBackPress = false,
                    dismissOnClickOutside = false,
                    clippingEnabled = true
                )
            ) {
                BarDetailTooltip(
                    bar = selectedBar,
                    metric = metric,
                    onDismiss = { currentOnSelectIndex(null) }
                )
            }
        }
    }
}

// -------------------- 柱状图悬浮详情弹窗 --------------------

@Composable
private fun BarDetailTooltip(
    bar: BarData,
    metric: StatsChartMetric,
    onDismiss: () -> Unit
) {
    val headerText = when (metric) {
        StatsChartMetric.RECORD_COUNT -> {
            stringResource(R.string.stats_chart_bar_total_format, bar.fullLabel, bar.totalCount)
        }
        StatsChartMetric.WORD_COUNT -> {
            stringResource(R.string.stats_chart_bar_total_words_format, bar.fullLabel, formatNumber(bar.totalWords))
        }
        StatsChartMetric.AVG_WORDS_PER_ITEM -> {
            stringResource(
                R.string.stats_chart_bar_avg_words_format,
                bar.fullLabel,
                formatNumber(bar.averageWords),
                bar.totalCount
            )
        }
    }
    Surface(
        modifier = Modifier
            .widthIn(min = 148.dp, max = 232.dp)
            .clickable(interactionSource = null, indication = null, onClick = onDismiss),
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.96f),
        shadowElevation = 6.dp,
        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
    ) {
        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
            Text(
                text = headerText,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )

            if (bar.totalCount == 0) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.stats_chart_no_record_period),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.outline
                )
            } else {
                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 6.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                )
                val items = remember(bar, metric) {
                    val pkgs = bar.appCounts.keys + bar.appWords.keys
                    pkgs.map { pkg ->
                        AppChartSummary(
                            pkg = pkg,
                            count = bar.appCounts[pkg] ?: 0,
                            words = bar.appWords[pkg] ?: 0L
                        )
                    }.sortedWith(
                        compareByDescending<AppChartSummary> { it.metricValue(metric) }
                            .thenByDescending { it.count }
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (item in items) {
                        val detailText = when (metric) {
                            StatsChartMetric.RECORD_COUNT -> {
                                val pct = if (bar.totalCount > 0) (item.count * 100 / bar.totalCount) else 0
                                stringResource(R.string.stats_chart_count_format, appLabel(item.pkg), item.count, pct)
                            }
                            StatsChartMetric.WORD_COUNT -> {
                                val pct = if (bar.totalWords > 0L) (item.words * 100L / bar.totalWords) else 0L
                                stringResource(
                                    R.string.stats_chart_words_format,
                                    appLabel(item.pkg),
                                    formatNumber(item.words),
                                    pct
                                )
                            }
                            StatsChartMetric.AVG_WORDS_PER_ITEM -> {
                                stringResource(
                                    R.string.stats_chart_avg_words_format,
                                    appLabel(item.pkg),
                                    formatNumber(item.averageWords),
                                    item.count
                                )
                            }
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Canvas(modifier = Modifier.size(7.dp)) {
                                drawCircle(color = colorFromPackage(item.pkg))
                            }
                            Text(
                                text = detailText,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    }
}

// -------------------- App 图例组件 --------------------

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ChartAppLegend(bars: List<BarData>, metric: StatsChartMetric) {
    val presentApps = remember(bars, metric) {
        aggregateChartAppSummaries(bars, metric)
    }

    if (presentApps.isNotEmpty()) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            for (item in presentApps) {
                val valueText = when (metric) {
                    StatsChartMetric.RECORD_COUNT -> item.count.toString()
                    StatsChartMetric.WORD_COUNT -> formatCompactNumber(item.words)
                    StatsChartMetric.AVG_WORDS_PER_ITEM -> formatCompactNumber(item.averageWords)
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Canvas(modifier = Modifier.size(8.dp)) {
                        drawCircle(color = colorFromPackage(item.pkg))
                    }
                    Text(
                        text = "${appLabel(item.pkg)} $valueText",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.outline
                    )
                }
            }
        }
    }
}
