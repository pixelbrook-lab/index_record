package com.melonhu.indexrecord.ui.settings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.HourglassEmpty
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.melonhu.indexrecord.R
import com.melonhu.indexrecord.data.PlatformCatalog
import com.melonhu.indexrecord.ui.util.rememberAppHapticFeedback
import com.melonhu.indexrecord.viewmodel.LsposedStatus

@Composable
fun LsposedStatusCard(
    status: LsposedStatus,
    rootModeEnabled: Boolean,
    isCheckingRoot: Boolean,
    onRootModeChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    var expanded by remember { mutableStateOf(false) }
    val appHaptics = rememberAppHapticFeedback()
    val isActive = status is LsposedStatus.Active

    val containerColor = when (status) {
        is LsposedStatus.Active -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
        is LsposedStatus.Inactive -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.4f)
        is LsposedStatus.Checking -> MaterialTheme.colorScheme.surfaceVariant
    }

    val arrowRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        label = "arrowRotation"
    )

    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = containerColor),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = isActive, role = Role.Button) { expanded = !expanded }
                    .padding(horizontal = 16.dp, vertical = 10.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = when (status) {
                            is LsposedStatus.Active -> Icons.Default.CheckCircle
                            is LsposedStatus.Inactive -> Icons.Default.Cancel
                            is LsposedStatus.Checking -> Icons.Default.HourglassEmpty
                        },
                        contentDescription = null,
                        tint = when (status) {
                            is LsposedStatus.Active -> MaterialTheme.colorScheme.primary
                            is LsposedStatus.Inactive -> MaterialTheme.colorScheme.error
                            is LsposedStatus.Checking -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.size(24.dp)
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Column {
                        val title = when (status) {
                            is LsposedStatus.Active -> stringResource(R.string.lsposed_active, status.frameworkName)
                            is LsposedStatus.Inactive -> stringResource(R.string.lsposed_inactive)
                            is LsposedStatus.Checking -> stringResource(R.string.lsposed_checking)
                        }
                        Text(
                            text = title,
                            style = MaterialTheme.typography.titleMedium
                        )
                        val subtitle = when (status) {
                            is LsposedStatus.Active -> {
                                val versionStr = status.frameworkVersion?.let { " ($it)" } ?: ""
                                stringResource(R.string.lsposed_active_scopes, status.activeScopes.size, versionStr)
                            }
                            is LsposedStatus.Inactive -> stringResource(R.string.lsposed_inactive_tip)
                            is LsposedStatus.Checking -> stringResource(R.string.lsposed_connecting)
                        }
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 1.dp)
                        )
                    }
                }

                if (isActive) {
                    Icon(
                        imageVector = Icons.Default.ExpandMore,
                        contentDescription = if (expanded) stringResource(R.string.lsposed_collapse_scopes) else stringResource(R.string.lsposed_expand_scopes),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.rotate(arrowRotation)
                    )
                }
            }

            if (isActive) {
                val activeScopes = (status as LsposedStatus.Active).activeScopes.toSet()
                // 支持的预设包列表 + 任何用户勾选了但不在默认列表中的额外包
                val allDisplayPackages = (PlatformCatalog.hostPackages + activeScopes).distinct()

                AnimatedVisibility(
                    visible = expanded,
                    enter = expandVertically() + fadeIn(),
                    exit = shrinkVertically() + fadeOut()
                ) {
                    Column(
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 10.dp)
                    ) {
                        HorizontalDivider(
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f),
                            modifier = Modifier.padding(bottom = 12.dp)
                        )
                        allDisplayPackages.forEach { pkg ->
                            val isChecked = activeScopes.contains(pkg)
                            val appName = PlatformCatalog.packageLabel(pkg) ?: pkg
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp)
                            ) {
                                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                                    Text(
                                        text = appName,
                                        style = MaterialTheme.typography.bodyMedium
                                    )
                                    Text(
                                        text = pkg,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = if (isChecked) {
                                        MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                                    } else {
                                        MaterialTheme.colorScheme.surfaceVariant
                                    }
                                ) {
                                    Text(
                                        text = if (isChecked) stringResource(R.string.lsposed_status_activated) else stringResource(R.string.lsposed_status_unactivated),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (isChecked) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.outline
                                        },
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            HorizontalDivider(
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f),
                modifier = Modifier.padding(horizontal = 16.dp)
            )

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier
                    .fillMaxWidth()
                    .toggleable(
                        value = rootModeEnabled,
                        enabled = !isCheckingRoot,
                        role = Role.Switch,
                        onValueChange = { newValue ->
                            appHaptics.toggle(newValue)
                            onRootModeChange(newValue)
                        }
                    )
                    .padding(horizontal = 16.dp, vertical = 10.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 12.dp)
                ) {
                    Icon(
                        imageVector = when {
                            isCheckingRoot -> Icons.Default.HourglassEmpty
                            rootModeEnabled -> Icons.Default.CheckCircle
                            else -> Icons.Default.Bolt
                        },
                        contentDescription = null,
                        tint = when {
                            isCheckingRoot -> MaterialTheme.colorScheme.onSurfaceVariant
                            rootModeEnabled -> MaterialTheme.colorScheme.primary
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.size(24.dp)
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Column {
                        Text(
                            text = stringResource(R.string.settings_root_mode),
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            text = stringResource(R.string.settings_root_mode_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 1.dp)
                        )
                    }
                }
                Switch(
                    checked = rootModeEnabled,
                    onCheckedChange = null,
                    enabled = !isCheckingRoot
                )
            }
        }
    }
}
