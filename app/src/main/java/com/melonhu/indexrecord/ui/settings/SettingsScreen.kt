package com.melonhu.indexrecord.ui.settings

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.CloudSync
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.melonhu.indexrecord.R
import com.melonhu.indexrecord.ui.components.MainTopAppBar
import com.melonhu.indexrecord.ui.components.SyncPullRefreshContainer
import com.melonhu.indexrecord.update.UpdateSettingsScreen
import com.melonhu.indexrecord.viewmodel.SettingsViewModel

private enum class SettingsSubPage(
    @StringRes val titleRes: Int,
    @StringRes val subtitleRes: Int,
    val icon: ImageVector
) {
    APPEARANCE(
        titleRes = R.string.settings_section_appearance,
        subtitleRes = R.string.settings_section_appearance_desc,
        icon = Icons.Outlined.Palette
    ),
    STATS(
        titleRes = R.string.settings_section_stats,
        subtitleRes = R.string.settings_section_stats_desc,
        icon = Icons.Default.BarChart
    ),
    RECORD(
        titleRes = R.string.settings_section_record,
        subtitleRes = R.string.settings_section_record_desc,
        icon = Icons.Outlined.Tune
    ),
    SEARCH(
        titleRes = R.string.settings_section_search,
        subtitleRes = R.string.settings_section_search_desc,
        icon = Icons.Outlined.Search
    ),
    DATA(
        titleRes = R.string.settings_section_data,
        subtitleRes = R.string.settings_section_data_desc,
        icon = Icons.Outlined.Storage
    ),
    NAS_SYNC(
        titleRes = R.string.settings_section_nas,
        subtitleRes = R.string.settings_section_nas_desc,
        icon = Icons.Outlined.CloudSync
    ),
    DIAGNOSTICS(
        titleRes = R.string.settings_section_diagnostics,
        subtitleRes = R.string.settings_section_diagnostics_desc,
        icon = Icons.Outlined.BugReport
    ),
    UPDATE(
        titleRes = R.string.settings_section_update,
        subtitleRes = R.string.settings_section_update_desc,
        icon = Icons.Outlined.SystemUpdate
    ),
    ABOUT(
        titleRes = R.string.settings_section_about,
        subtitleRes = R.string.settings_section_about_desc,
        icon = Icons.Outlined.Info
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(viewModel: SettingsViewModel = viewModel()) {
    val lsposedStatus by viewModel.lsposedStatus.collectAsState()
    val syncProgress by viewModel.syncProgress.collectAsState()
    val nasConfig by com.melonhu.indexrecord.nas.NasSettings.config.collectAsState()
    val nasSyncStatus by com.melonhu.indexrecord.nas.NasSyncManager.syncStatus.collectAsState()
    val nasDashboard by com.melonhu.indexrecord.nas.NasSyncManager.dashboardState.collectAsState()
    val rootModeEnabled by viewModel.rootModeEnabled.collectAsState()
    val isCheckingRoot by viewModel.isCheckingRoot.collectAsState()
    val rootModeDenied by viewModel.rootModeDenied.collectAsState()
    val subPageStates = rememberSaveableStateHolder()
    var selectedSubPage by rememberSaveable { mutableStateOf<SettingsSubPage?>(null) }
    var lastSubPage by remember { mutableStateOf<SettingsSubPage?>(null) }

    LaunchedEffect(nasConfig.enabled, nasConfig.isConfigured) {
        if (nasConfig.isConfigured) {
            com.melonhu.indexrecord.nas.NasSyncManager.refreshDashboardStatusAsync(force = false)
        }
    }

    LaunchedEffect(selectedSubPage) {
        if (selectedSubPage != null) {
            lastSubPage = selectedSubPage
        }
    }

    BackHandler(enabled = selectedSubPage != null) {
        selectedSubPage = null
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            topBar = {
                MainTopAppBar(title = stringResource(R.string.settings_title))
            }
        ) { padding ->
            SyncPullRefreshContainer(
                rawPendingCount = 0L,
                syncProgress = syncProgress,
                onRefresh = { viewModel.refreshData() },
                modifier = Modifier.padding(padding),
                showSyncStatusBanner = false,
                showResultHint = false
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp)
                ) {
                    Spacer(modifier = Modifier.height(8.dp))
                    LsposedStatusCard(
                        status = lsposedStatus,
                        rootModeEnabled = rootModeEnabled,
                        isCheckingRoot = isCheckingRoot,
                        onRootModeChange = viewModel::setRootModeEnabled
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    SettingsSubPage.entries.forEach { subPage ->
                        val defaultSubtitle = stringResource(subPage.subtitleRes)
                        val effectiveSubtitle = if (subPage == SettingsSubPage.NAS_SYNC) {
                            com.melonhu.indexrecord.nas.NasSyncManager.formatPrimarySettingsSubtitle(
                                cfg = nasConfig,
                                sync = nasSyncStatus,
                                dashboard = nasDashboard,
                                defaultDesc = defaultSubtitle
                            )
                        } else {
                            defaultSubtitle
                        }
                        SettingsCategoryRow(
                            title = stringResource(subPage.titleRes),
                            subtitle = effectiveSubtitle,
                            icon = subPage.icon,
                            onClick = { selectedSubPage = subPage }
                        )
                    }
                    Spacer(modifier = Modifier.height(16.dp))
                }
            }
        }

        AnimatedVisibility(
            visible = selectedSubPage != null,
            enter = slideInHorizontally(
                animationSpec = tween(300, easing = FastOutSlowInEasing),
                initialOffsetX = { it }
            ) + fadeIn(animationSpec = tween(300)),
            exit = slideOutHorizontally(
                animationSpec = tween(300, easing = FastOutSlowInEasing),
                targetOffsetX = { it }
            ) + fadeOut(animationSpec = tween(300))
        ) {
            val activeSubPage = selectedSubPage ?: lastSubPage
            if (activeSubPage != null) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                    shadowElevation = 8.dp
                ) {
                    val onBack = { selectedSubPage = null }
                    subPageStates.SaveableStateProvider(activeSubPage.name) {
                        when (activeSubPage) {
                            SettingsSubPage.APPEARANCE -> AppearanceSettingsScreen(viewModel, onBack)
                            SettingsSubPage.STATS -> StatsSettingsScreen(viewModel, onBack)
                            SettingsSubPage.RECORD -> RecordSettingsScreen(viewModel, onBack)
                            SettingsSubPage.SEARCH -> SearchSettingsScreen(viewModel, onBack)
                            SettingsSubPage.DATA -> DataSettingsScreen(onBack = onBack)
                            SettingsSubPage.NAS_SYNC -> com.melonhu.indexrecord.nas.NasSettingsScreen(onBack = onBack)
                            SettingsSubPage.DIAGNOSTICS -> DiagnosticsSettingsScreen(onBack = onBack)
                            SettingsSubPage.UPDATE -> UpdateSettingsScreen(onBack = onBack)
                            SettingsSubPage.ABOUT -> AboutSettingsScreen(onBack = onBack)
                        }
                    }
                }
            }
        }
    }

    if (rootModeDenied) {
        AlertDialog(
            onDismissRequest = viewModel::dismissRootModeDenied,
            title = { Text(stringResource(R.string.settings_root_mode_denied_title)) },
            text = { Text(stringResource(R.string.settings_root_mode_denied_message)) },
            confirmButton = {
                TextButton(onClick = viewModel::dismissRootModeDenied) {
                    Text(stringResource(R.string.common_confirm))
                }
            }
        )
    }
}

@Composable
private fun SettingsCategoryRow(
    title: String,
    subtitle: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(24.dp)
        )
        Spacer(modifier = Modifier.width(16.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp)
            )
        }
        Icon(
            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
