package com.melonhu.indexrecord.ui.settings

import android.text.format.Formatter
import android.widget.Toast
import com.melonhu.indexrecord.ArchiveCapacity
import com.melonhu.indexrecord.ObjectBox
import com.melonhu.indexrecord.logic.AutoBackupRunner
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.melonhu.indexrecord.R
import com.melonhu.indexrecord.logic.BackupErrorReason
import com.melonhu.indexrecord.viewmodel.BackupProgress
import com.melonhu.indexrecord.viewmodel.DataBackupError
import com.melonhu.indexrecord.viewmodel.DataBackupOperationState
import com.melonhu.indexrecord.viewmodel.DataBackupViewModel
import com.melonhu.indexrecord.viewmodel.ExportKind
import com.melonhu.indexrecord.viewmodel.ImportStage

private val ZIP_MIME_TYPES = arrayOf(
    "application/zip",
    "application/x-zip-compressed",
    "application/octet-stream"
)

@Composable
internal fun DataSettingsScreen(
    onBack: () -> Unit,
    viewModel: DataBackupViewModel = viewModel()
) {
    val overview by viewModel.overview.collectAsState()
    val includeRawData by viewModel.includeRawData.collectAsState()
    val autoBackupEnabled by viewModel.autoBackupEnabled.collectAsState()
    val operationState by viewModel.operationState.collectAsState()
    val context = LocalContext.current
    val isBusy = operationState.isBusy
    val isActionLocked = isBusy || operationState is DataBackupOperationState.ReadyToSave
    var showClearConfirmDialog by remember { mutableStateOf(false) }
    var showClearFailedConfirmDialog by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        viewModel.refreshOverview()
    }

    var backupTree by remember { mutableStateOf(AutoBackupRunner.tree(context)) }
    fun useTree(uri: android.net.Uri?) {
        runCatching { AutoBackupRunner.setTree(context, uri) }
            .onSuccess { backupTree = uri }
            .onFailure { Toast.makeText(context, R.string.data_folder_failed, Toast.LENGTH_LONG).show() }
    }
    val chooseTree = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) {
        if (it != null) useTree(it)
    }

    val saveZipLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri != null) {
            viewModel.saveStagedToUri(uri)
        }
    }

    val readyState = operationState as? DataBackupOperationState.ReadyToSave
    LaunchedEffect(readyState?.staged?.file, readyState?.autoLaunch) {
        if (readyState != null && readyState.autoLaunch) {
            viewModel.markSavePickerLaunched()
            saveZipLauncher.launch(readyState.staged.suggestedFileName)
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.importFromUri(uri)
        }
    }

    SettingsSubPageScaffold(
        title = stringResource(R.string.settings_section_data),
        onBack = onBack
    ) {
        Spacer(modifier = Modifier.height(8.dp))
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = stringResource(R.string.data_overview_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.height(6.dp))
                val summary = overview
                if (summary == null) {
                    Text(
                        text = stringResource(R.string.data_overview_loading),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    Text(
                        text = stringResource(
                            R.string.data_overview_counts,
                            summary.recordCount,
                            summary.snapshotCount
                        ),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    summary.fileBytes?.let { bytes ->
                        val limit = ObjectBox.limitKiB
                        Text(
                            text = stringResource(R.string.data_file_capacity, bytes / 1048576L, limit / 1048576L),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                        if (ArchiveCapacity.nearingLimit(bytes, limit)) {
                            Text(
                                text = stringResource(R.string.data_file_capacity_warning),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.padding(top = 4.dp)
                            )
                        }
                    }
                    if (summary.rawDataCount > 0L) {
                        Text(
                            text = stringResource(R.string.data_overview_pending_raw, summary.rawDataCount),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    }
                }
            }
        }

        if (isBusy) {
            Spacer(modifier = Modifier.height(12.dp))
            when (val active = operationState) {
                is DataBackupOperationState.Preparing -> CountProgressIndicator(active.progress)
                is DataBackupOperationState.Saving -> ByteProgressIndicator(
                    copiedBytes = active.copiedBytes,
                    totalBytes = active.totalBytes,
                    labelRes = R.string.data_export_saving_progress
                )
                is DataBackupOperationState.Importing -> when (active.stage) {
                    ImportStage.COPYING -> ByteProgressIndicator(
                        copiedBytes = active.copiedBytes,
                        totalBytes = active.totalBytes,
                        labelRes = R.string.data_import_reading_progress
                    )
                    ImportStage.IMPORTING -> CountProgressIndicator(active.progress)
                }
                else -> {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        DataActionRow(
            title = stringResource(R.string.data_export_title),
            description = exportRowDescription(
                state = operationState,
                kind = ExportKind.DATABASE,
                preparingRes = R.string.data_exporting,
                idleRes = R.string.data_export_desc
            ),
            enabled = !isActionLocked,
            onClick = viewModel::startDatabaseExport
        )

        DataActionRow(
            title = stringResource(R.string.data_export_markdown_title),
            description = exportRowDescription(
                state = operationState,
                kind = ExportKind.MARKDOWN,
                preparingRes = R.string.data_exporting_markdown,
                idleRes = R.string.data_export_markdown_desc
            ),
            enabled = !isActionLocked,
            onClick = viewModel::startMarkdownExport
        )

        DataActionRow(
            title = stringResource(R.string.data_export_delta_title),
            description = exportRowDescription(
                state = operationState,
                kind = ExportKind.DELTA_ARCHIVE,
                preparingRes = R.string.data_exporting_archive,
                idleRes = R.string.data_export_delta_desc
            ),
            enabled = !isActionLocked,
            onClick = viewModel::startDeltaArchiveExport
        )

        DataActionRow(
            title = stringResource(R.string.data_import_title),
            description = if (operationState is DataBackupOperationState.Importing) {
                stringResource(R.string.data_importing)
            } else {
                stringResource(R.string.data_import_desc)
            },
            enabled = !isActionLocked,
            onClick = { importLauncher.launch(ZIP_MIME_TYPES) }
        )

        SettingsSwitchRow(
            title = stringResource(R.string.data_include_raw_title),
            description = stringResource(R.string.data_include_raw_desc),
            checked = includeRawData,
            onCheckedChange = {
                if (!isActionLocked) viewModel.setIncludeRawData(it)
            }
        )

        SettingsSwitchRow(
            title = stringResource(R.string.data_auto_backup_title),
            description = stringResource(R.string.data_auto_backup_desc),
            checked = autoBackupEnabled,
            onCheckedChange = viewModel::setAutoBackupEnabled
        )

        val folderName = backupTree?.let { tree ->
            if (tree.authority == "com.pixelbrook.indexrecord.drop.documents") {
                "小茵阅览室 · NAS"
            } else {
                runCatching { android.provider.DocumentsContract.getTreeDocumentId(tree) }
                    .getOrNull() ?: tree.authority
            }
        }
        DataActionRow(
            title = stringResource(R.string.data_auto_folder),
            description = (folderName ?: stringResource(R.string.data_auto_default)) +
                if (AutoBackupRunner.failed(context)) " · " + stringResource(R.string.data_folder_failed) else "",
            enabled = !isActionLocked,
            onClick = { chooseTree.launch(backupTree) }
        )
        if (backupTree != null) {
            TextButton(enabled = !isActionLocked, onClick = { useTree(null) }) {
                Text(stringResource(R.string.data_auto_reset))
            }
        }

        val failedRawCount = overview?.rawDataCount ?: 0L
        DataActionRow(
            title = stringResource(R.string.data_clear_failed_title),
            description = if (failedRawCount > 0L) {
                stringResource(R.string.data_clear_failed_desc, failedRawCount)
            } else {
                stringResource(R.string.data_clear_failed_empty)
            },
            enabled = !isActionLocked && failedRawCount > 0L,
            onClick = { showClearFailedConfirmDialog = true }
        )

        Spacer(modifier = Modifier.height(24.dp))
        DangerWarningActionCard(
            title = stringResource(R.string.data_clear_title),
            description = if (operationState is DataBackupOperationState.Clearing) {
                stringResource(R.string.data_clearing)
            } else {
                stringResource(R.string.data_clear_desc)
            },
            enabled = !isActionLocked,
            onClick = { showClearConfirmDialog = true }
        )
        Spacer(modifier = Modifier.height(24.dp))
    }

    if (showClearFailedConfirmDialog) {
        val failedRawCount = overview?.rawDataCount ?: 0L
        AlertDialog(
            onDismissRequest = { showClearFailedConfirmDialog = false },
            title = { Text(stringResource(R.string.data_clear_failed_confirm_title)) },
            text = {
                Text(
                    text = stringResource(R.string.data_clear_failed_confirm_message, failedRawCount),
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearFailedConfirmDialog = false
                        viewModel.clearFailedRawData()
                    }
                ) {
                    Text(stringResource(R.string.common_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearFailedConfirmDialog = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }

    if (showClearConfirmDialog) {
        val summary = overview
        AlertDialog(
            onDismissRequest = { showClearConfirmDialog = false },
            icon = {
                Icon(
                    imageVector = Icons.Outlined.WarningAmber,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(36.dp)
                )
            },
            title = {
                Text(
                    text = stringResource(R.string.data_clear_confirm_title),
                    color = MaterialTheme.colorScheme.error,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Text(
                    text = (if (summary != null) {
                        stringResource(
                            R.string.data_clear_confirm_message,
                            summary.recordCount,
                            summary.snapshotCount
                        )
                    } else {
                        stringResource(R.string.data_clear_confirm_message_generic)
                    }) + "\n\n" + stringResource(R.string.focus_clear_notice),
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearConfirmDialog = false
                        viewModel.clearDatabase()
                    },
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.error
                    )
                ) {
                    Text(
                        text = stringResource(R.string.data_clear_confirm_action),
                        fontWeight = FontWeight.SemiBold
                    )
                }
            },
            dismissButton = {
                Button(onClick = { showClearConfirmDialog = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }

    when (val state = operationState) {
        is DataBackupOperationState.ExportSuccess -> {
            AlertDialog(
                onDismissRequest = viewModel::dismissResult,
                title = { Text(stringResource(R.string.data_export_success_title)) },
                text = {
                    Text(
                        stringResource(
                            R.string.data_export_success_message,
                            state.result.recordCount,
                            state.result.snapshotCount,
                            state.result.rawDataCount
                        )
                    )
                },
                confirmButton = {
                    TextButton(onClick = viewModel::dismissResult) {
                        Text(stringResource(R.string.common_confirm))
                    }
                }
            )
        }
        is DataBackupOperationState.ImportSuccess -> {
            val baseMessage = stringResource(
                R.string.data_import_success_message,
                state.result.recordsInserted,
                state.result.recordsMerged,
                state.result.recordsSkipped,
                state.result.snapshotsInserted,
                state.result.snapshotsSkipped
            )
            val rawSummary = if (state.result.rawDataInserted > 0 || state.result.rawDataSkipped > 0) {
                stringResource(
                    R.string.data_import_raw_summary,
                    state.result.rawDataInserted,
                    state.result.rawDataSkipped
                )
            } else {
                ""
            }
            AlertDialog(
                onDismissRequest = viewModel::dismissResult,
                title = { Text(stringResource(R.string.data_import_success_title)) },
                text = { Text(baseMessage + rawSummary) },
                confirmButton = {
                    TextButton(onClick = viewModel::dismissResult) {
                        Text(stringResource(R.string.common_confirm))
                    }
                }
            )
        }
        is DataBackupOperationState.MarkdownExported -> {
            AlertDialog(
                onDismissRequest = viewModel::dismissResult,
                title = { Text(stringResource(R.string.data_export_markdown_success_title)) },
                text = {
                    Text(
                        stringResource(
                            R.string.data_export_markdown_success_message,
                            state.result.written,
                            state.result.totalRecords,
                            state.result.failed
                        )
                    )
                },
                confirmButton = {
                    TextButton(onClick = viewModel::dismissResult) {
                        Text(stringResource(R.string.common_confirm))
                    }
                }
            )
        }
        is DataBackupOperationState.ArchiveExported -> {
            AlertDialog(
                onDismissRequest = viewModel::dismissResult,
                title = { Text(stringResource(if (state.result.incremental) R.string.data_export_delta_success_title else R.string.data_baseline_success)) },
                text = {
                    Text(
                        stringResource(
                            if (state.result.incremental) R.string.data_export_delta_success_message else R.string.data_baseline_summary,
                            state.result.recordsWritten,
                            state.result.snapshotsWritten,
                            state.result.recordsSkipped
                        )
                    )
                },
                confirmButton = {
                    TextButton(onClick = viewModel::dismissResult) {
                        Text(stringResource(R.string.common_confirm))
                    }
                }
            )
        }
        is DataBackupOperationState.FailedRawCleared -> {
            AlertDialog(
                onDismissRequest = viewModel::dismissResult,
                title = { Text(stringResource(R.string.data_clear_failed_success_title)) },
                text = {
                    Text(stringResource(R.string.data_clear_failed_success_message, state.count))
                },
                confirmButton = {
                    TextButton(onClick = viewModel::dismissResult) {
                        Text(stringResource(R.string.common_confirm))
                    }
                }
            )
        }
        is DataBackupOperationState.ClearSuccess -> {
            AlertDialog(
                onDismissRequest = viewModel::dismissResult,
                title = { Text(stringResource(R.string.data_clear_success_title)) },
                text = {
                    Text(
                        stringResource(
                            R.string.data_clear_success_message,
                            state.result.recordCount,
                            state.result.snapshotCount,
                            state.result.rawDataCount
                        )
                    )
                },
                confirmButton = {
                    TextButton(onClick = viewModel::dismissResult) {
                        Text(stringResource(R.string.common_confirm))
                    }
                }
            )
        }
        is DataBackupOperationState.ReadyToSave -> {
            if (!state.autoLaunch) {
                AlertDialog(
                    onDismissRequest = {},
                    title = { Text(stringResource(if (state.staged.kind == ExportKind.DELTA_ARCHIVE) R.string.data_export_choose_location else R.string.data_export_ready_title)) },
                    text = {
                        Text(
                            if (state.staged.kind == ExportKind.DELTA_ARCHIVE) stringResource(R.string.data_export_delta_desc) else stringResource(
                                R.string.data_export_ready_message,
                                state.staged.suggestedFileName,
                                Formatter.formatShortFileSize(context, state.staged.sizeBytes)
                            )
                        )
                    },
                    confirmButton = {
                        TextButton(onClick = { saveZipLauncher.launch(state.staged.suggestedFileName) }) {
                            Text(stringResource(R.string.data_export_choose_location))
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = viewModel::discardStaged) {
                            Text(stringResource(R.string.data_export_discard))
                        }
                    }
                )
            }
        }
        is DataBackupOperationState.Error -> {
            val errorText = when (val err = state.error) {
                is DataBackupError.Backup -> when (err.reason) {
                    BackupErrorReason.INVALID_ARCHIVE -> stringResource(R.string.data_error_invalid_archive)
                    BackupErrorReason.UNSUPPORTED_VERSION -> stringResource(R.string.data_error_unsupported_version)
                    BackupErrorReason.CORRUPT_DATA -> stringResource(R.string.data_error_corrupt_data)
                }
                is DataBackupError.Io -> stringResource(R.string.data_error_io, err.message)
            }
            AlertDialog(
                onDismissRequest = viewModel::dismissResult,
                title = { Text(stringResource(R.string.data_operation_failed_title)) },
                text = { Text(errorText) },
                confirmButton = {
                    TextButton(onClick = viewModel::dismissResult) {
                        Text(stringResource(R.string.common_confirm))
                    }
                }
            )
        }
        else -> Unit
    }
}

@Composable
private fun CountProgressIndicator(progress: BackupProgress?) {
    if (progress != null && progress.total > 0) {
        val fraction = (progress.processed.toFloat() / progress.total.toFloat()).coerceIn(0f, 1f)
        val percent = (fraction * 100).toInt()
        LinearProgressIndicator(
            progress = { fraction },
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = "${progress.processed} / ${progress.total} ($percent%)",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    } else {
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
    }
}

@Composable
private fun ByteProgressIndicator(
    copiedBytes: Long,
    totalBytes: Long,
    labelRes: Int
) {
    val context = LocalContext.current
    if (totalBytes > 0L) {
        val fraction = (copiedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
        val percent = (fraction * 100).toInt()
        LinearProgressIndicator(
            progress = { fraction },
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = stringResource(
                labelRes,
                Formatter.formatShortFileSize(context, copiedBytes),
                Formatter.formatShortFileSize(context, totalBytes),
                percent
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    } else {
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
    }
}

@Composable
private fun exportRowDescription(
    state: DataBackupOperationState,
    kind: ExportKind,
    preparingRes: Int,
    idleRes: Int
): String = when {
    state is DataBackupOperationState.Preparing && state.kind == kind -> stringResource(preparingRes)
    state is DataBackupOperationState.Saving && state.kind == kind -> stringResource(R.string.data_export_saving_file)
    else -> stringResource(idleRes)
}

@Composable
private fun DataActionRow(
    title: String,
    description: String,
    enabled: Boolean,
    onClick: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .alpha(if (enabled) 1f else 0.38f)
            .padding(horizontal = 12.dp, vertical = 16.dp)
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodyLarge
        )
        Text(
            text = description,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp)
        )
    }
}

@Composable
private fun DangerWarningActionCard(
    title: String,
    description: String,
    enabled: Boolean,
    onClick: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .alpha(if (enabled) 1f else 0.38f),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.28f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.55f))
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 16.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.error
            )
            Text(
                text = description,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.padding(top = 4.dp)
            )
        }
    }
}
