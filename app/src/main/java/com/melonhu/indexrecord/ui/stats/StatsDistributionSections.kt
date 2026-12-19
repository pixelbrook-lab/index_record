package com.melonhu.indexrecord.ui.stats

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Timeline
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.melonhu.indexrecord.R
import com.melonhu.indexrecord.logic.BarData
import com.melonhu.indexrecord.logic.DistributionRange
import com.melonhu.indexrecord.logic.StatsChartMetric

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DistributionChartSection(
    selectedRange: DistributionRange,
    onRangeSelected: (DistributionRange) -> Unit,
    bars: List<BarData>,
    metric: StatsChartMetric,
    dismissTooltip: Boolean = false
) {
    var selectedBarIndex by remember(bars, selectedRange, metric) {
        mutableStateOf<Int?>(null)
    }
    LaunchedEffect(dismissTooltip) {
        if (dismissTooltip && selectedBarIndex != null) {
            selectedBarIndex = null
        }
    }

    val showLabelIndices = remember(bars, selectedRange) {
        distributionLabelIndices(bars, selectedRange)
    }
    val maxValue = remember(bars, metric) {
        bars.maxOfOrNull { it.metricValue(metric) } ?: 0L
    }
    val summaryText = when (metric) {
        StatsChartMetric.RECORD_COUNT -> {
            stringResource(R.string.stats_distribution_total, bars.sumOf { it.totalCount })
        }
        StatsChartMetric.WORD_COUNT -> {
            stringResource(
                R.string.stats_distribution_total_words,
                formatCompactNumber(bars.sumOf { it.totalWords })
            )
        }
        StatsChartMetric.AVG_WORDS_PER_ITEM -> {
            val totalCount = bars.sumOf { it.totalCount.toLong() }
            val totalWords = bars.sumOf { it.totalWords }
            val avg = if (totalCount > 0L) Math.round(totalWords.toDouble() / totalCount.toDouble()) else 0L
            stringResource(R.string.stats_distribution_avg_words, formatNumber(avg))
        }
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Timeline,
                        contentDescription = stringResource(R.string.stats_distribution_records_content_desc),
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = stringResource(R.string.stats_distribution_records),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                }

                Text(
                    text = summaryText,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.outline
                )
            }

            Spacer(modifier = Modifier.height(12.dp))

            // 范围选择 FilterChips (近一周、近一月、近12周、近一年、全部)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                DistributionRange.entries.forEach { range ->
                    val rangeLabel = when (range) {
                        DistributionRange.LAST_7_DAYS -> stringResource(R.string.stats_range_week)
                        DistributionRange.LAST_30_DAYS -> stringResource(R.string.stats_range_month)
                        DistributionRange.LAST_12_WEEKS -> stringResource(R.string.stats_range_12_weeks)
                        DistributionRange.FULL_YEAR -> stringResource(R.string.stats_range_year)
                        DistributionRange.ALL_TIME -> stringResource(R.string.stats_range_all)
                    }
                    FilterChip(
                        selected = selectedRange == range,
                        onClick = {
                            if (selectedRange != range) {
                                onRangeSelected(range)
                            }
                        },
                        label = { Text(rangeLabel, style = MaterialTheme.typography.labelSmall) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                            selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    )
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            if (bars.isEmpty()) {
                Text(
                    stringResource(R.string.common_no_data),
                    color = MaterialTheme.colorScheme.outline,
                    modifier = Modifier.padding(vertical = 24.dp)
                )
            } else {
                StackedBarChart(
                    bars = bars,
                    maxValue = maxValue,
                    metric = metric,
                    selectedIndex = selectedBarIndex,
                    onSelectIndex = { selectedBarIndex = it },
                    showLabelIndices = showLabelIndices,
                    chartHeight = 175.dp
                )

                Spacer(modifier = Modifier.height(12.dp))

                // App 图例
                ChartAppLegend(bars = bars, metric = metric)
            }
        }
    }
}

// -------------------- 3. 时段分布 (0-24点) --------------------

@Composable
internal fun HourlyDistributionSection(
    bars: List<BarData>,
    metric: StatsChartMetric,
    dismissTooltip: Boolean = false
) {
    val peakIdx = remember(bars, metric) {
        peakBarIndex(bars, metric)
    }
    var selectedHourIndex by remember(bars, metric) {
        mutableStateOf<Int?>(null)
    }
    LaunchedEffect(dismissTooltip) {
        if (dismissTooltip && selectedHourIndex != null) {
            selectedHourIndex = null
        }
    }

    val showLabelIndices = remember(bars) {
        setOf(0, 3, 6, 9, 12, 15, 18, 21, 23).filter { it in bars.indices }.toSet()
    }
    val maxValue = remember(bars, metric) {
        bars.maxOfOrNull { it.metricValue(metric) } ?: 0L
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Schedule,
                        contentDescription = stringResource(R.string.stats_distribution_time_content_desc),
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = stringResource(R.string.stats_distribution_time),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            val peakHourText = if (peakIdx != null) {
                val peakValue = bars[peakIdx].metricValue(metric)
                when (metric) {
                    StatsChartMetric.RECORD_COUNT -> stringResource(
                        R.string.stats_peak_hour_format,
                        peakIdx,
                        peakIdx,
                        peakValue.toInt()
                    )
                    StatsChartMetric.WORD_COUNT -> stringResource(
                        R.string.stats_peak_hour_words_format,
                        peakIdx,
                        peakIdx,
                        formatCompactNumber(peakValue)
                    )
                    StatsChartMetric.AVG_WORDS_PER_ITEM -> stringResource(
                        R.string.stats_peak_hour_avg_words_format,
                        peakIdx,
                        peakIdx,
                        formatNumber(peakValue)
                    )
                }
            } else {
                stringResource(R.string.stats_peak_hour_none)
            }
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f)
            ) {
                Text(
                    text = peakHourText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                )
            }

            Spacer(modifier = Modifier.height(16.dp))

            if (bars.isEmpty()) {
                Text(stringResource(R.string.common_no_data), color = MaterialTheme.colorScheme.outline)
            } else {
                StackedBarChart(
                    bars = bars,
                    maxValue = maxValue,
                    metric = metric,
                    selectedIndex = selectedHourIndex,
                    onSelectIndex = { selectedHourIndex = it },
                    showLabelIndices = showLabelIndices,
                    chartHeight = 175.dp
                )

                Spacer(modifier = Modifier.height(12.dp))

                ChartAppLegend(bars = bars, metric = metric)
            }
        }
    }
}
