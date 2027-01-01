package com.melonhu.indexrecord.viewmodel

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.melonhu.indexrecord.BuildConfig
import com.melonhu.indexrecord.ObjectBox
import com.melonhu.indexrecord.logic.AutoBackupRunner
import com.melonhu.indexrecord.logic.BackupErrorReason
import com.melonhu.indexrecord.logic.BackupException
import com.melonhu.indexrecord.logic.DataProcessor
import com.melonhu.indexrecord.logic.DatabaseBackupManager
import com.melonhu.indexrecord.logic.DatabaseClearResult
import com.melonhu.indexrecord.logic.DatabaseExportResult
import com.melonhu.indexrecord.logic.DatabaseImportResult
import com.melonhu.indexrecord.logic.DatabaseOverview
import com.melonhu.indexrecord.logic.RecordExportManager
import com.melonhu.indexrecord.logic.export.ArchiveExportResult
import com.melonhu.indexrecord.logic.export.MarkdownZipExportResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal sealed interface DataBackupError {
    data class Backup(val reason: BackupErrorReason) : DataBackupError
    data class Io(val message: String) : DataBackupError
}

internal data class BackupProgress(val processed: Int, val total: Int)

internal enum class ExportKind {
    DATABASE,
    MARKDOWN,
    DELTA_ARCHIVE
}

internal sealed interface StagedExportPayload {
    data class Database(val result: DatabaseExportResult) : StagedExportPayload
    data class Markdown(val result: MarkdownZipExportResult) : StagedExportPayload
    data class Archive(val includeRaw: Boolean) : StagedExportPayload
}

internal data class StagedExport(
    val kind: ExportKind,
    val suggestedFileName: String,
    val file: File,
    val sizeBytes: Long,
    val payload: StagedExportPayload
)

internal enum class ImportStage {
    COPYING,
    IMPORTING
}

internal sealed interface DataBackupOperationState {
    object Idle : DataBackupOperationState
    data class Preparing(val kind: ExportKind, val progress: BackupProgress? = null) : DataBackupOperationState
    data class ReadyToSave(val staged: StagedExport, val autoLaunch: Boolean = true) : DataBackupOperationState
    data class Saving(
        val kind: ExportKind,
        val copiedBytes: Long = 0L,
        val totalBytes: Long = 0L
    ) : DataBackupOperationState
    data class Importing(
        val stage: ImportStage = ImportStage.COPYING,
        val progress: BackupProgress? = null,
        val copiedBytes: Long = 0L,
        val totalBytes: Long = 0L
    ) : DataBackupOperationState
    object Clearing : DataBackupOperationState
    data class ExportSuccess(val result: DatabaseExportResult) : DataBackupOperationState
    data class ImportSuccess(val result: DatabaseImportResult) : DataBackupOperationState
    data class ClearSuccess(val result: DatabaseClearResult) : DataBackupOperationState
    data class FailedRawCleared(val count: Long) : DataBackupOperationState
    data class MarkdownExported(val result: MarkdownZipExportResult) : DataBackupOperationState
    data class ArchiveExported(val result: ArchiveExportResult) : DataBackupOperationState
    data class Error(val error: DataBackupError) : DataBackupErrorStateMarker, DataBackupOperationState

    val isBusy: Boolean
        get() = this is Preparing || this is Saving || this is Importing || this is Clearing
}

private interface DataBackupErrorStateMarker

internal class DataBackupViewModel(application: Application) : AndroidViewModel(application) {
    private val manager = DatabaseBackupManager()
    private val exportManager = RecordExportManager(application)

    private val _overview = MutableStateFlow<DatabaseOverview?>(null)
    val overview: StateFlow<DatabaseOverview?> = _overview.asStateFlow()

    private val _includeRawData = MutableStateFlow(false)
    val includeRawData: StateFlow<Boolean> = _includeRawData.asStateFlow()

    private val _autoBackupEnabled = MutableStateFlow(false)
    val autoBackupEnabled: StateFlow<Boolean> = _autoBackupEnabled.asStateFlow()

    private val _operationState = MutableStateFlow<DataBackupOperationState>(DataBackupOperationState.Idle)
    val operationState: StateFlow<DataBackupOperationState> = _operationState.asStateFlow()

    init {
        _autoBackupEnabled.value = AutoBackupRunner.isEnabled(application)
        refreshOverview()
    }

    fun setAutoBackupEnabled(enabled: Boolean) {
        AutoBackupRunner.setEnabled(getApplication(), enabled)
        _autoBackupEnabled.value = enabled
    }

    /** 全量和 Markdown 先打包，增量先选择位置再按目的地打包。 */
    fun startDatabaseExport() {
        val includeRaw = _includeRawData.value
        startStagedExport(
            kind = ExportKind.DATABASE,
            fileNamePrefix = "index_record_backup"
        ) { stream, onProgress ->
            val result = manager.exportZip(
                outputStream = stream,
                includeRawData = includeRaw,
                appVersionName = BuildConfig.VERSION_NAME,
                appVersionCode = BuildConfig.VERSION_CODE,
                onProgress = onProgress
            )
            StagedExportPayload.Database(result)
        }
    }

    fun startMarkdownExport() {
        startStagedExport(
            kind = ExportKind.MARKDOWN,
            fileNamePrefix = "index_record_markdown"
        ) { stream, onProgress ->
            val result = exportManager.exportMarkdownZip(stream, onProgress = onProgress)
            StagedExportPayload.Markdown(result)
        }
    }

    fun startDeltaArchiveExport() {
        if (_operationState.value.isBusy || _operationState.value is DataBackupOperationState.ReadyToSave) return
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        _operationState.value = DataBackupOperationState.ReadyToSave(
            StagedExport(
                ExportKind.DELTA_ARCHIVE, "index_record_backup_$stamp.zip",
                File(stagingDir(), "delta_${System.nanoTime()}.zip"), 0L,
                StagedExportPayload.Archive(_includeRawData.value)
            )
        )
    }

    fun markSavePickerLaunched() {
        val current = _operationState.value
        if (current is DataBackupOperationState.ReadyToSave && current.autoLaunch) {
            _operationState.value = current.copy(autoLaunch = false)
        }
    }

    fun saveStagedToUri(uri: Uri) {
        val ready = _operationState.value as? DataBackupOperationState.ReadyToSave ?: return
        val staged = ready.staged
        _operationState.value = DataBackupOperationState.Saving(staged.kind, 0L, staged.sizeBytes)
        viewModelScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                try {
                    runCatching {
                        val resolver = getApplication<Application>().contentResolver
                        fun publish(file: File) {
                            val total = file.length()
                            val output = resolver.openOutputStream(uri, "wt")
                                ?: throw IOException("Unable to open target file")
                            output.use { dest ->
                                file.inputStream().use { src ->
                                    copyStreamWithProgress(src, dest, total) { copied, expected ->
                                        _operationState.value = DataBackupOperationState.Saving(staged.kind, copied, expected)
                                    }
                                }
                            }
                        }
                        when (val payload = staged.payload) {
                            is StagedExportPayload.Archive -> {
                                val reporter = throttledProgress { DataBackupOperationState.Preparing(staged.kind, it) }
                                val result = exportManager.exportManual(uri, staged.file, payload.includeRaw, reporter, ::publish)
                                DataBackupOperationState.ArchiveExported(result)
                            }
                            is StagedExportPayload.Database -> {
                                publish(staged.file)
                                DataBackupOperationState.ExportSuccess(payload.result)
                            }
                            is StagedExportPayload.Markdown -> {
                                publish(staged.file)
                                DataBackupOperationState.MarkdownExported(payload.result)
                            }
                        }
                    }
                } finally {
                    runCatching { staged.file.delete() }
                }
            }
            outcome.fold(
                onSuccess = { state ->
                    _operationState.value = state
                    refreshOverview()
                },
                onFailure = { error ->
                    _operationState.value = DataBackupOperationState.Error(mapError(error))
                }
            )
        }
    }

    fun discardStaged() {
        val ready = _operationState.value as? DataBackupOperationState.ReadyToSave ?: return
        _operationState.value = DataBackupOperationState.Idle
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { ready.staged.file.delete() }
        }
    }

    private fun startStagedExport(
        kind: ExportKind,
        fileNamePrefix: String,
        build: (java.io.OutputStream, (Int, Int) -> Unit) -> StagedExportPayload
    ) {
        val current = _operationState.value
        if (current.isBusy) return
        if (current is DataBackupOperationState.ReadyToSave) {
            runCatching { current.staged.file.delete() }
        }

        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val suggestedName = "${fileNamePrefix}_$stamp.zip"
        _operationState.value = DataBackupOperationState.Preparing(kind)
        val reporter = throttledProgress { DataBackupOperationState.Preparing(kind, it) }

        viewModelScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                val dir = stagingDir()
                cleanupDirectory(dir)
                val tempFile = File(dir, "staged_${System.nanoTime()}.zip")
                runCatching {
                    tempFile.outputStream().use { stream ->
                        val payload = build(stream, reporter)
                        stream.flush()
                        StagedExport(
                            kind = kind,
                            suggestedFileName = suggestedName,
                            file = tempFile,
                            sizeBytes = tempFile.length(),
                            payload = payload
                        )
                    }
                }.onFailure {
                    runCatching { tempFile.delete() }
                }
            }
            outcome.fold(
                onSuccess = { staged ->
                    _operationState.value = DataBackupOperationState.ReadyToSave(staged, autoLaunch = true)
                },
                onFailure = { error ->
                    _operationState.value = DataBackupOperationState.Error(mapError(error))
                }
            )
        }
    }

    private fun copyStreamWithProgress(
        source: InputStream,
        dest: OutputStream,
        totalBytes: Long,
        onProgress: (Long, Long) -> Unit
    ) {
        val buffer = ByteArray(COPY_BUFFER_BYTES)
        var copied = 0L
        var lastEmitAt = 0L
        var lastEmitBytes = -1L
        while (true) {
            val read = source.read(buffer)
            if (read < 0) break
            dest.write(buffer, 0, read)
            copied += read
            val now = System.currentTimeMillis()
            val isEnd = totalBytes > 0L && copied >= totalBytes
            if (isEnd || copied - lastEmitBytes >= COPY_PROGRESS_STEP || now - lastEmitAt >= 120L) {
                lastEmitAt = now
                lastEmitBytes = copied
                onProgress(copied, totalBytes)
            }
        }
        if (totalBytes > 0 && copied != totalBytes) throw IOException("Incomplete archive write")
        dest.flush()
        onProgress(copied, if (totalBytes > 0L) maxOf(totalBytes, copied) else copied)
    }

    private fun queryFileSize(uri: Uri): Long {
        val resolver = getApplication<Application>().contentResolver
        return runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use 0L
                val index = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (index >= 0 && !cursor.isNull(index)) cursor.getLong(index).coerceAtLeast(0L) else 0L
            } ?: 0L
        }.getOrDefault(0L)
    }

    private fun stagingDir(): File =
        File(getApplication<Application>().cacheDir, STAGING_DIR_NAME).apply { mkdirs() }

    private fun cleanupDirectory(dir: File) {
        dir.listFiles()?.forEach { file ->
            runCatching { file.delete() }
        }
    }

    fun setIncludeRawData(enabled: Boolean) {
        _includeRawData.value = enabled
    }

    fun refreshOverview() {
        viewModelScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                runCatching { manager.overview() }.getOrNull()?.copy(
                    fileBytes = runCatching { ObjectBox.store.sizeOnDisk() }.getOrNull()
                )
            }
            if (loaded != null) {
                _overview.value = loaded
            }
        }
    }

    private fun throttledProgress(
        buildState: (BackupProgress) -> DataBackupOperationState
    ): (Int, Int) -> Unit {
        var lastEmitAt = 0L
        var lastEmitCount = -1
        return { processed, total ->
            val now = System.currentTimeMillis()
            val isEdge = processed == 0 || (total > 0 && processed >= total)
            if (isEdge || processed - lastEmitCount >= 100 || now - lastEmitAt >= 120L) {
                lastEmitAt = now
                lastEmitCount = processed
                _operationState.value = buildState(BackupProgress(processed, total))
            }
        }
    }

    fun importFromUri(uri: Uri) {
        if (_operationState.value.isBusy) return
        val totalBytes = queryFileSize(uri)
        _operationState.value = DataBackupOperationState.Importing(
            stage = ImportStage.COPYING,
            copiedBytes = 0L,
            totalBytes = totalBytes
        )
        val reporter = throttledProgress {
            DataBackupOperationState.Importing(stage = ImportStage.IMPORTING, progress = it)
        }
        viewModelScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                val dir = stagingDir()
                cleanupDirectory(dir)
                val tempFile = File(dir, "import_${System.nanoTime()}.zip")
                try {
                    runCatching {
                        val resolver = getApplication<Application>().contentResolver
                        val input = resolver.openInputStream(uri)
                            ?: throw IOException("Unable to open selected file")
                        input.use { src ->
                            tempFile.outputStream().use { dest ->
                                copyStreamWithProgress(src, dest, totalBytes) { copied, total ->
                                    _operationState.value = DataBackupOperationState.Importing(
                                        stage = ImportStage.COPYING,
                                        copiedBytes = copied,
                                        totalBytes = total
                                    )
                                }
                            }
                        }
                        manager.importZipFile(tempFile, onProgress = reporter)
                    }
                } finally {
                    runCatching { tempFile.delete() }
                }
            }
            outcome.fold(
                onSuccess = { result ->
                    _operationState.value = DataBackupOperationState.ImportSuccess(result)
                    refreshOverview()
                },
                onFailure = { error ->
                    _operationState.value = DataBackupOperationState.Error(mapError(error))
                }
            )
        }
    }

    fun clearFailedRawData() {
        if (_operationState.value.isBusy) return
        _operationState.value = DataBackupOperationState.Clearing
        viewModelScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching { DataProcessor.clearFailedRawData() }
            }
            outcome.fold(
                onSuccess = { count ->
                    _operationState.value = DataBackupOperationState.FailedRawCleared(count)
                    refreshOverview()
                },
                onFailure = { error ->
                    _operationState.value = DataBackupOperationState.Error(mapError(error))
                }
            )
        }
    }

    fun clearDatabase() {
        if (_operationState.value.isBusy) return
        _operationState.value = DataBackupOperationState.Clearing
        viewModelScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching { manager.clearDatabase() }
            }
            outcome.fold(
                onSuccess = { result ->
                    _operationState.value = DataBackupOperationState.ClearSuccess(result)
                    refreshOverview()
                },
                onFailure = { error ->
                    _operationState.value = DataBackupOperationState.Error(mapError(error))
                }
            )
        }
    }

    fun dismissResult() {
        val current = _operationState.value
        if (!current.isBusy && current !is DataBackupOperationState.ReadyToSave) {
            _operationState.value = DataBackupOperationState.Idle
        }
    }

    override fun onCleared() {
        super.onCleared()
        val ready = _operationState.value as? DataBackupOperationState.ReadyToSave
        if (ready != null) {
            runCatching { ready.staged.file.delete() }
        }
    }

    private fun mapError(error: Throwable): DataBackupError = when (error) {
        is BackupException -> DataBackupError.Backup(error.reason)
        else -> DataBackupError.Io(error.message ?: error.javaClass.simpleName)
    }

    private companion object {
        const val STAGING_DIR_NAME = "export_staging"
        const val COPY_BUFFER_BYTES = 256 * 1024
        const val COPY_PROGRESS_STEP = 512 * 1024L
    }
}
