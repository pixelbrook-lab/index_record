package com.melonhu.indexrecord.ui.settings

import android.text.format.Formatter
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.melonhu.indexrecord.R
import com.melonhu.indexrecord.nas.NasSettings
import com.melonhu.indexrecord.settings.ImageAutoIndexMode
import com.melonhu.indexrecord.settings.SearchSettingsDefaults
import com.melonhu.indexrecord.settings.SemanticAutoIndexMode
import com.melonhu.indexrecord.settings.SemanticBackendDisplay
import com.melonhu.indexrecord.settings.SemanticBackendMode
import com.melonhu.indexrecord.viewmodel.SettingsViewModel

@Composable
internal fun LocalIndexProgressSwitch() {
    val nas by NasSettings.config.collectAsState()
    if (!nas.usesRemoteSearch) return
    val show by NasSettings.showLocalIndex.collectAsState()
    SettingsSwitchRow(
        title = stringResource(R.string.local_index_with_nas),
        description = stringResource(R.string.local_index_with_nas_desc),
        checked = show,
        onCheckedChange = NasSettings::setShowLocalIndex
    )
}

@Composable
internal fun SearchSettingsScreen(
    viewModel: SettingsViewModel,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val autoIndexMode by viewModel.semanticAutoIndexMode.collectAsState()
    val imageAutoIndexMode by viewModel.imageAutoIndexMode.collectAsState()
    val semanticBackendMode by viewModel.semanticBackendMode.collectAsState()
    val resolvedAutoBackend by viewModel.resolvedAutoBackend.collectAsState()
    val searchIndexingState by viewModel.searchIndexingState.collectAsState()
    val resolvedAutoDisplayBackend = SemanticBackendDisplay.resolveAutoDisplayBackend(
        selectedMode = semanticBackendMode,
        activeBackend = searchIndexingState.activeBackend,
        lastResolvedAutoBackend = resolvedAutoBackend,
        isModelReady = searchIndexingState.isModelReady
    )
    val imageCacheLimitBytes by viewModel.imageCacheLimitBytes.collectAsState()
    val rememberSearchFilters by viewModel.rememberSearchFilters.collectAsState()
    val searchResultLimit by viewModel.searchResultLimit.collectAsState()

    SettingsSubPageScaffold(
        title = stringResource(R.string.settings_section_search),
        onBack = onBack
    ) {
        LocalIndexProgressSwitch()

        SettingsDropdownRow(
            title = stringResource(R.string.settings_search_auto_index),
            selected = autoIndexMode,
            options = listOf(
                SemanticAutoIndexMode.OFF,
                SemanticAutoIndexMode.ON,
                SemanticAutoIndexMode.CHARGING_ONLY,
                SemanticAutoIndexMode.SCREEN_OFF_ONLY,
                SemanticAutoIndexMode.SCREEN_OFF_AND_CHARGING
            ),
            label = {
                when (it) {
                    SemanticAutoIndexMode.OFF -> stringResource(R.string.settings_search_auto_index_off)
                    SemanticAutoIndexMode.ON -> stringResource(R.string.settings_search_auto_index_on)
                    SemanticAutoIndexMode.CHARGING_ONLY -> stringResource(R.string.settings_search_auto_index_charging_only)
                    SemanticAutoIndexMode.SCREEN_OFF_ONLY -> stringResource(R.string.settings_search_auto_index_screen_off_only)
                    SemanticAutoIndexMode.SCREEN_OFF_AND_CHARGING -> stringResource(R.string.settings_search_auto_index_screen_off_charging)
                }
            },
            onSelect = viewModel::setSemanticAutoIndexMode
        )

        SettingsDropdownRow(
            title = stringResource(R.string.settings_search_image_auto_index),
            selected = imageAutoIndexMode,
            options = listOf(
                ImageAutoIndexMode.OFF,
                ImageAutoIndexMode.ON,
                ImageAutoIndexMode.WIFI_ONLY,
                ImageAutoIndexMode.SCREEN_OFF_WIFI_ONLY
            ),
            label = {
                when (it) {
                    ImageAutoIndexMode.OFF -> stringResource(R.string.settings_search_image_auto_index_off)
                    ImageAutoIndexMode.ON -> stringResource(R.string.settings_search_image_auto_index_on)
                    ImageAutoIndexMode.WIFI_ONLY -> stringResource(R.string.settings_search_image_auto_index_wifi_only)
                    ImageAutoIndexMode.SCREEN_OFF_WIFI_ONLY -> stringResource(R.string.settings_search_image_auto_index_screen_off_wifi)
                }
            },
            onSelect = viewModel::setImageAutoIndexMode
        )

        SettingsDropdownRow(
            title = stringResource(R.string.settings_search_backend),
            selected = semanticBackendMode,
            options = listOf(
                SemanticBackendMode.AUTO,
                SemanticBackendMode.CPU_ONLY
            ),
            label = {
                when (it) {
                    SemanticBackendMode.AUTO -> if (resolvedAutoDisplayBackend != null) {
                        stringResource(
                            R.string.settings_search_backend_auto_with_backend,
                            resolvedAutoDisplayBackend
                        )
                    } else {
                        stringResource(R.string.settings_search_backend_auto)
                    }
                    SemanticBackendMode.CPU_ONLY -> stringResource(R.string.settings_search_backend_cpu_only)
                }
            },
            onSelect = viewModel::setSemanticBackendMode
        )

        SettingsSliderRow(
            title = stringResource(R.string.settings_search_image_cache_limit),
            selected = imageCacheLimitBytes,
            options = SearchSettingsDefaults.IMAGE_CACHE_LIMIT_OPTIONS,
            label = { bytes ->
                if (bytes <= SearchSettingsDefaults.IMAGE_CACHE_UNLIMITED_BYTES) {
                    stringResource(R.string.settings_search_image_cache_unlimited)
                } else {
                    Formatter.formatShortFileSize(context, bytes)
                }
            },
            onSelect = viewModel::setImageCacheLimitBytes
        )

        SettingsSwitchRow(
            title = stringResource(R.string.settings_search_remember_filters),
            description = stringResource(R.string.settings_search_remember_filters_desc),
            checked = rememberSearchFilters,
            onCheckedChange = viewModel::setRememberSearchFilters
        )

        SettingsSliderRow(
            title = stringResource(R.string.settings_search_result_limit),
            selected = searchResultLimit,
            options = SearchSettingsDefaults.SEARCH_RESULT_LIMIT_OPTIONS,
            label = { count -> stringResource(R.string.settings_search_result_limit_value, count) },
            onSelect = viewModel::setSearchResultLimit
        )

        Spacer(modifier = Modifier.height(16.dp))
    }
}
