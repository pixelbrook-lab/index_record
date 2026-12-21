package com.melonhu.indexrecord.ui.settings

import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.melonhu.indexrecord.R
import com.melonhu.indexrecord.settings.AppIconOption
import com.melonhu.indexrecord.settings.AppLanguage
import com.melonhu.indexrecord.ui.theme.ThemeColor
import com.melonhu.indexrecord.ui.theme.ThemeMode
import com.melonhu.indexrecord.ui.util.rememberAppHapticFeedback
import com.melonhu.indexrecord.viewmodel.SettingsViewModel

@Composable
internal fun AppearanceSettingsScreen(
    viewModel: SettingsViewModel,
    onBack: () -> Unit
) {
    val themeMode by viewModel.themeMode.collectAsState()
    val monetDynamicColor by viewModel.monetDynamicColor.collectAsState()
    val themeColor by viewModel.themeColor.collectAsState()
    val appIcon by viewModel.appIcon.collectAsState()
    val follow by viewModel.iconFollowsDefault.collectAsState()
    val appLanguage by viewModel.appLanguage.collectAsState()
    val collapseMultipleItems by viewModel.collapseMultipleItems.collectAsState()

    var showIconPicker by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val appHaptics = rememberAppHapticFeedback()

    SettingsSubPageScaffold(
        title = stringResource(R.string.settings_section_appearance),
        onBack = onBack
    ) {
        SettingsDropdownRow(
            title = stringResource(R.string.settings_theme),
            selected = themeMode,
            options = listOf(ThemeMode.SYSTEM, ThemeMode.LIGHT, ThemeMode.DARK),
            label = {
                when (it) {
                    ThemeMode.SYSTEM -> stringResource(R.string.settings_theme_system)
                    ThemeMode.LIGHT -> stringResource(R.string.settings_theme_light)
                    ThemeMode.DARK -> stringResource(R.string.settings_theme_dark)
                }
            },
            onSelect = viewModel::setThemeMode
        )
        SettingsSwitchRow(
            title = stringResource(R.string.settings_monet_dynamic_color),
            description = stringResource(R.string.settings_monet_dynamic_color_desc),
            checked = monetDynamicColor,
            onCheckedChange = viewModel::setMonetDynamicColor
        )
        SettingsDropdownRow(
            title = stringResource(R.string.settings_theme_color),
            selected = themeColor,
            options = ThemeColor.entries,
            enabled = !monetDynamicColor,
            label = {
                when (it) {
                    ThemeColor.INDEX_BLUE -> stringResource(R.string.settings_theme_color_index_blue)
                    ThemeColor.INDEX_GREEN -> stringResource(R.string.settings_theme_color_index_green)
                    ThemeColor.PINK -> stringResource(R.string.settings_theme_color_pink)
                    ThemeColor.BLUE -> stringResource(R.string.settings_theme_color_blue)
                    ThemeColor.PURPLE -> stringResource(R.string.settings_theme_color_purple)
                    ThemeColor.ORANGE -> stringResource(R.string.settings_theme_color_orange)
                    ThemeColor.MINT_GREEN -> stringResource(R.string.settings_theme_color_mint_green)
                    ThemeColor.CYAN -> stringResource(R.string.settings_theme_color_cyan)
                    ThemeColor.ICE_BLUE -> stringResource(R.string.settings_theme_color_ice_blue)
                }
            },
            optionLeading = { ColorSwatchCircle(it.swatchColor) },
            selectedTrailing = { ColorSwatchCircle(it.swatchColor) },
            onSelect = viewModel::setThemeColor
        )
        AppIconSettingRow(
            selected = appIcon,
            follow = follow,
            onClick = { showIconPicker = true }
        )
        SettingsDropdownRow(
            title = stringResource(R.string.settings_language),
            selected = appLanguage,
            options = listOf(
                AppLanguage.SYSTEM,
                AppLanguage.SIMPLIFIED_CHINESE,
                AppLanguage.TRADITIONAL_CHINESE,
                AppLanguage.ENGLISH
            ),
            label = {
                when (it) {
                    AppLanguage.SYSTEM -> stringResource(R.string.settings_language_system)
                    AppLanguage.SIMPLIFIED_CHINESE -> stringResource(R.string.settings_language_zh_cn)
                    AppLanguage.TRADITIONAL_CHINESE -> stringResource(R.string.settings_language_zh_tw)
                    AppLanguage.ENGLISH -> stringResource(R.string.settings_language_en)
                }
            },
            onSelect = viewModel::setAppLanguage
        )
        SettingsSwitchRow(
            title = stringResource(R.string.settings_collapse_multiple),
            checked = collapseMultipleItems,
            onCheckedChange = viewModel::setCollapseMultipleItems
        )
    }

    if (showIconPicker) {
        AppIconPickerDialog(
            selected = appIcon,
            follow = follow,
            onDismiss = { showIconPicker = false },
            onSelect = { option ->
                showIconPicker = false
                if (option != (if (follow) null else appIcon)) {
                    appHaptics.toggle(true)
                    if (viewModel.setAppIcon(option)) {
                        Toast.makeText(
                            context,
                            context.getString(R.string.settings_app_icon_applied),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        )
    }
}

@Composable
private fun AppIconSettingRow(
    selected: AppIconOption,
    follow: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.settings_app_icon),
                style = MaterialTheme.typography.bodyLarge
            )
            Text(
                text = if (follow) stringResource(R.string.ux_icon_reset) + " · " + stringResource(selected.labelRes)
                    else stringResource(selected.labelRes),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp)
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Image(
            painter = painterResource(selected.previewDrawableRes),
            contentDescription = stringResource(selected.labelRes),
            contentScale = ContentScale.Fit,
            modifier = Modifier.size(36.dp)
        )
    }
}

@Composable
private fun AppIconPickerDialog(
    selected: AppIconOption,
    follow: Boolean,
    onDismiss: () -> Unit,
    onSelect: (AppIconOption?) -> Unit
) {
    val rows = remember { AppIconOption.entries.chunked(3) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = stringResource(R.string.settings_app_icon),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold
            )
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                androidx.compose.material3.FilterChip(
                    selected = follow, onClick = { onSelect(null) },
                    label = { Text(stringResource(R.string.ux_icon_auto)) }
                )
                rows.forEach { rowItems ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        rowItems.forEach { option ->
                            val isSelected = !follow && option == selected
                            Surface(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(14.dp))
                                    .clickable(role = Role.RadioButton) { onSelect(option) },
                                shape = RoundedCornerShape(14.dp),
                                color = if (isSelected) {
                                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                                } else {
                                    MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)
                                },
                                border = if (isSelected) {
                                    BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
                                } else {
                                    null
                                }
                            ) {
                                Column(
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 10.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally
                                ) {
                                    Image(
                                        painter = painterResource(option.previewDrawableRes),
                                        contentDescription = stringResource(option.labelRes),
                                        contentScale = ContentScale.Fit,
                                        modifier = Modifier.size(54.dp)
                                    )
                                    Spacer(modifier = Modifier.height(6.dp))
                                    Text(
                                        text = stringResource(option.labelRes),
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                        color = if (isSelected) {
                                            MaterialTheme.colorScheme.onPrimaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.onSurface
                                        },
                                        textAlign = TextAlign.Center,
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
                Text(
                    text = stringResource(R.string.settings_app_icon_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_close))
            }
        }
    )
}
