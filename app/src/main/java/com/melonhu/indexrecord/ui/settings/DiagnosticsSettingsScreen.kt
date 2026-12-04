package com.melonhu.indexrecord.ui.settings

import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.melonhu.indexrecord.R
import com.melonhu.indexrecord.data.PlatformCatalog
import com.melonhu.indexrecord.diagnostics.FunnelSnapshot
import com.melonhu.indexrecord.diagnostics.PlatformHealth
import com.melonhu.indexrecord.diagnostics.PlatformFunnel
import com.melonhu.indexrecord.logic.DiagnosticsRecorder
import com.melonhu.indexrecord.viewmodel.DiagnosticsExport
import com.melonhu.indexrecord.viewmodel.DiagnosticsViewModel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val ROW_TIME_FORMAT = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())

@Composable
internal fun DiagnosticsSettingsScreen(
    onBack: () -> Unit,
    viewModel: DiagnosticsViewModel = viewModel()
) {
    val state by viewModel.state.collectAsState()
    val context = LocalContext.current

    LaunchedEffect(Unit) {
        viewModel.refresh()
    }

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri != null) viewModel.exportBundle(uri)
    }

    SettingsSubPageScaffold(
        title = stringResource(R.string.settings_section_diagnostics),
        onBack = onBack
    ) {
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.diagnostics_intro),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 12.dp)
        )

        Spacer(modifier = Modifier.height(12.dp))
        val snapshot = state.snapshot
        if (snapshot == null) {
            Text(
                text = stringResource(R.string.data_overview_loading),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
            )
        } else {
            FunnelCard(snapshot = snapshot)
        }

        Spacer(modifier = Modifier.height(16.dp))
        SectionTitle(stringResource(R.string.diagnostics_platforms_title))
        if (snapshot == null || snapshot.platforms.isEmpty()) {
            Text(
                text = stringResource(R.string.diagnostics_platforms_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
            )
        } else {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
            ) {
                Column(modifier = Modifier.padding(vertical = 4.dp)) {
                    snapshot.platforms.forEachIndexed { index, platform ->
                        if (index > 0) {
                            HorizontalDivider(
                                modifier = Modifier.padding(horizontal = 14.dp),
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
                            )
                        }
                        PlatformRow(
                            platform = platform,
                            health = state.health[platform.platform] ?: PlatformHealth.OK
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))
        SettingsSwitchRow(
            title = stringResource(R.string.diagnostics_enabled_title),
            description = stringResource(R.string.diagnostics_enabled_desc),
            checked = state.enabled,
            onCheckedChange = viewModel::setEnabled
        )

        SettingsActionRow(
            title = stringResource(R.string.diagnostics_export_title),
            description = stringResource(R.string.diagnostics_export_desc),
            onClick = { exportLauncher.launch(DiagnosticsRecorder.defaultBundleName()) }
        )

        SettingsActionRow(
            title = stringResource(R.string.diagnostics_clear_title),
            description = stringResource(R.string.diagnostics_clear_desc),
            onClick = viewModel::clearJournal
        )

        if (snapshot != null) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = stringResource(
                    R.string.diagnostics_journal_size,
                    Formatter.formatShortFileSize(context, state.journalBytes)
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 12.dp)
            )
        }
        Spacer(modifier = Modifier.height(24.dp))
    }

    when (val message = state.exportMessage) {
        null -> Unit
        DiagnosticsExport.Done -> AlertDialog(
            onDismissRequest = viewModel::dismissExportMessage,
            title = { Text(stringResource(R.string.diagnostics_exported)) },
            text = { Text(stringResource(R.string.diagnostics_export_desc)) },
            confirmButton = {
                TextButton(onClick = viewModel::dismissExportMessage) {
                    Text(stringResource(R.string.common_confirm))
                }
            }
        )
        is DiagnosticsExport.Failed -> AlertDialog(
            onDismissRequest = viewModel::dismissExportMessage,
            title = { Text(stringResource(R.string.data_operation_failed_title)) },
            text = { Text(stringResource(R.string.diagnostics_export_failed, message.message)) },
            confirmButton = {
                TextButton(onClick = viewModel::dismissExportMessage) {
                    Text(stringResource(R.string.common_confirm))
                }
            }
        )
    }
}

@Composable
private fun FunnelCard(snapshot: FunnelSnapshot) {
    val totals = snapshot.totals
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = stringResource(R.string.diagnostics_funnel_title),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.height(8.dp))
            FunnelLine(totals.hits, stringResource(R.string.diagnostics_stage_hit))
            FunnelLine(totals.enqueued, stringResource(R.string.diagnostics_stage_enqueued))
            FunnelLine(totals.received, stringResource(R.string.diagnostics_stage_received))
            FunnelLine(
                totals.persistedCaptures + totals.partialCaptures,
                stringResource(R.string.diagnostics_stage_parsed)
            )
            FunnelLine(totals.writtenRecords, stringResource(R.string.diagnostics_stage_written))
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = stringResource(
                    R.string.diagnostics_loss_hint,
                    totals.lostAtHook,
                    totals.lostInTransit,
                    totals.backlog
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun FunnelLine(value: Long, label: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
        Text(
            text = value.toString(),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold
        )
    }
}

@Composable
private fun PlatformRow(platform: PlatformFunnel, health: PlatformHealth) {
    val dotColor = healthColor(health)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(dotColor)
        )
        Spacer(modifier = Modifier.size(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = PlatformCatalog.displayName(platform.platform),
                style = MaterialTheme.typography.bodyLarge
            )
            Text(
                text = healthLabel(health),
                style = MaterialTheme.typography.bodySmall,
                color = dotColor
            )
            Text(
                text = stringResource(
                    R.string.diagnostics_last_success,
                    platform.lastSuccessAt?.let { ROW_TIME_FORMAT.format(Date(it)) } ?: "—"
                ) + " · " + stringResource(
                    R.string.diagnostics_host_version,
                    platform.latestHostVersion?.takeIf { it.isNotBlank() } ?: "—"
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Text(
            text = "${platform.counts.writtenRecords}",
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold
        )
    }
}

@Composable
private fun healthLabel(health: PlatformHealth): String = stringResource(
    when (health) {
        PlatformHealth.OK -> R.string.diagnostics_state_ok
        PlatformHealth.NEVER_CAPTURED -> R.string.diagnostics_state_never
        PlatformHealth.FAILING -> R.string.diagnostics_state_failing
        PlatformHealth.EMPTY_HEAVY -> R.string.diagnostics_state_empty
        PlatformHealth.VERSION_CHANGED -> R.string.diagnostics_state_version
        PlatformHealth.STALE -> R.string.diagnostics_state_stale
    }
)

@Composable
private fun healthColor(health: PlatformHealth): Color = when (health) {
    PlatformHealth.OK -> MaterialTheme.colorScheme.primary
    PlatformHealth.FAILING -> MaterialTheme.colorScheme.error
    else -> MaterialTheme.colorScheme.tertiary
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
    )
}

@Composable
private fun SettingsActionRow(title: String, description: String, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 14.dp)
    ) {
        Text(text = title, style = MaterialTheme.typography.bodyLarge)
        Text(
            text = description,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp)
        )
    }
}
