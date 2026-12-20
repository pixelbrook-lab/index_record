package com.melonhu.indexrecord.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import com.melonhu.indexrecord.R
import com.melonhu.indexrecord.logic.StatsChartMetric
import com.melonhu.indexrecord.logic.StatsWeekStart
import com.melonhu.indexrecord.viewmodel.SettingsViewModel

@Composable
internal fun StatsSettingsScreen(
    viewModel: SettingsViewModel,
    onBack: () -> Unit
) {
    val includeRepliesAndCommentsInStats by viewModel.includeRepliesAndCommentsInStats.collectAsState()
    val statsChartMetric by viewModel.statsChartMetric.collectAsState()
    val statsWeekStart by viewModel.statsWeekStart.collectAsState()

    SettingsSubPageScaffold(
        title = stringResource(R.string.settings_section_stats),
        onBack = onBack
    ) {
        SettingsSwitchRow(
            title = stringResource(R.string.settings_include_replies_stats),
            description = stringResource(R.string.settings_include_replies_stats_desc),
            checked = includeRepliesAndCommentsInStats,
            onCheckedChange = viewModel::setIncludeRepliesAndCommentsInStats
        )
        SettingsDropdownRow(
            title = stringResource(R.string.settings_stats_chart_metric),
            selected = statsChartMetric,
            options = StatsChartMetric.entries,
            label = {
                when (it) {
                    StatsChartMetric.RECORD_COUNT -> stringResource(R.string.settings_stats_metric_count)
                    StatsChartMetric.WORD_COUNT -> stringResource(R.string.settings_stats_metric_words)
                    StatsChartMetric.AVG_WORDS_PER_ITEM -> stringResource(R.string.settings_stats_metric_avg_words)
                }
            },
            onSelect = viewModel::setStatsChartMetric
        )
        SettingsDropdownRow(
            title = stringResource(R.string.settings_stats_week_start),
            selected = statsWeekStart,
            options = StatsWeekStart.entries,
            label = {
                when (it) {
                    StatsWeekStart.SUNDAY -> stringResource(R.string.settings_stats_week_start_sunday)
                    StatsWeekStart.MONDAY -> stringResource(R.string.settings_stats_week_start_monday)
                }
            },
            onSelect = viewModel::setStatsWeekStart
        )
    }
}
