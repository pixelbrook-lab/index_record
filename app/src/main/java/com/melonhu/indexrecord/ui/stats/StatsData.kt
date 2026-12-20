package com.melonhu.indexrecord.ui.stats


import com.melonhu.indexrecord.logic.BarData
import com.melonhu.indexrecord.logic.DistributionRange
import com.melonhu.indexrecord.logic.StatsChartMetric
import com.melonhu.indexrecord.presentation.formatCompactNumber as formatCompactNumberPresentation
import java.util.Locale

internal data class AppChartSummary(
    val pkg: String,
    val count: Int,
    val words: Long
) {
    val averageWords: Long
        get() = if (count > 0) Math.round(words.toDouble() / count.toDouble()) else 0L

    fun metricValue(metric: StatsChartMetric): Long = when (metric) {
        StatsChartMetric.RECORD_COUNT -> count.toLong()
        StatsChartMetric.WORD_COUNT -> words
        StatsChartMetric.AVG_WORDS_PER_ITEM -> averageWords
    }
}

internal fun formatNumber(num: Long): String {
    return String.format(Locale.getDefault(), "%,d", num)
}

internal fun formatCompactNumber(num: Long): String {
    return formatCompactNumberPresentation(num)
}

internal fun distributionLabelIndices(
    bars: List<BarData>,
    selectedRange: DistributionRange
): Set<Int> {
    val n = bars.size
    return when (selectedRange) {
        DistributionRange.LAST_7_DAYS -> {
            bars.indices.toSet()
        }
        DistributionRange.LAST_30_DAYS -> {
            // 30天均匀显示 5 个核心锚点日期: 第1天、第8天、第15天、第22天、第30天 (今天)
            setOf(0, 7, 14, 21, n - 1).filter { it in 0 until n }.toSet()
        }
        DistributionRange.LAST_12_WEEKS -> {
            setOf(0, 3, 6, 9, n - 1).filter { it in 0 until n }.toSet()
        }
        DistributionRange.FULL_YEAR -> {
            bars.indices.toSet()
        }
        DistributionRange.ALL_TIME -> {
            if (n <= 12) {
                bars.indices.toSet()
            } else {
                val step = maxOf(1, n / 5)
                (0 until n step step).toMutableSet().apply { add(n - 1) }
            }
        }
    }
}

internal fun peakBarIndex(bars: List<BarData>, metric: StatsChartMetric): Int? {
    var bestIdx: Int? = null
    var bestValue = 0L
    for (i in bars.indices) {
        val value = bars[i].metricValue(metric)
        if (value > bestValue) {
            bestValue = value
            bestIdx = i
        }
    }
    return bestIdx
}

internal fun aggregateChartAppSummaries(
    bars: List<BarData>,
    metric: StatsChartMetric
): List<AppChartSummary> {
    val counts = HashMap<String, Int>()
    val words = HashMap<String, Long>()
    for (b in bars) {
        for ((pkg, count) in b.appCounts) {
            counts[pkg] = (counts[pkg] ?: 0) + count
        }
        for ((pkg, w) in b.appWords) {
            words[pkg] = (words[pkg] ?: 0L) + w
        }
    }
    val allPkgs = counts.keys + words.keys
    return allPkgs
        .map { pkg -> AppChartSummary(pkg = pkg, count = counts[pkg] ?: 0, words = words[pkg] ?: 0L) }
        .sortedWith(compareByDescending<AppChartSummary> { it.metricValue(metric) }.thenByDescending { it.count })
}
