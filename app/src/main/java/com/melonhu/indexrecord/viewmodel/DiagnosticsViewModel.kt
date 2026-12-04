package com.melonhu.indexrecord.viewmodel

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.melonhu.indexrecord.diagnostics.FunnelSnapshot
import com.melonhu.indexrecord.diagnostics.PlatformHealth
import com.melonhu.indexrecord.logic.DiagnosticsRecorder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

internal data class DiagnosticsUiState(
    val snapshot: FunnelSnapshot? = null,
    val health: Map<String, PlatformHealth> = emptyMap(),
    val journalBytes: Long = 0L,
    val enabled: Boolean = true,
    val loading: Boolean = false,
    val exportMessage: DiagnosticsExport? = null
)

internal sealed interface DiagnosticsExport {
    object Done : DiagnosticsExport
    data class Failed(val message: String) : DiagnosticsExport
}

internal class DiagnosticsViewModel(application: Application) : AndroidViewModel(application) {

    private val _state = MutableStateFlow(DiagnosticsUiState())
    val state: StateFlow<DiagnosticsUiState> = _state.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        val app = getApplication<Application>()
        _state.value = _state.value.copy(loading = true)
        viewModelScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                runCatching {
                    val snapshot = DiagnosticsRecorder.snapshot(app)
                    Loaded(
                        snapshot = snapshot,
                        health = DiagnosticsRecorder.healthMap(snapshot),
                        journalBytes = DiagnosticsRecorder.journalSizeBytes(app),
                        enabled = DiagnosticsRecorder.isEnabled(app)
                    )
                }
            }
            _state.value = loaded.fold(
                onSuccess = { value ->
                    DiagnosticsUiState(
                        snapshot = value.snapshot,
                        health = value.health,
                        journalBytes = value.journalBytes,
                        enabled = value.enabled
                    )
                },
                onFailure = { _state.value.copy(loading = false) }
            )
        }
    }

    fun setEnabled(enabled: Boolean) {
        val app = getApplication<Application>()
        DiagnosticsRecorder.setEnabled(app, enabled)
        _state.value = _state.value.copy(enabled = enabled)
    }

    fun clearJournal() {
        val app = getApplication<Application>()
        viewModelScope.launch {
            withContext(Dispatchers.IO) { runCatching { DiagnosticsRecorder.clear(app) } }
            refresh()
        }
    }

    fun exportBundle(uri: Uri) {
        val app = getApplication<Application>()
        val snapshot = _state.value.snapshot
        if (snapshot == null) return
        val health = _state.value.health
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val output = app.contentResolver.openOutputStream(uri)
                        ?: throw IOException("Unable to open target file")
                    output.use { stream ->
                        DiagnosticsRecorder.writeBundle(app, stream, snapshot, health)
                    }
                }
            }
            _state.value = _state.value.copy(
                exportMessage = result.fold(
                    onSuccess = { DiagnosticsExport.Done },
                    onFailure = { DiagnosticsExport.Failed(it.message ?: it.javaClass.simpleName) }
                )
            )
        }
    }

    fun dismissExportMessage() {
        _state.value = _state.value.copy(exportMessage = null)
    }

    private data class Loaded(
        val snapshot: FunnelSnapshot,
        val health: Map<String, PlatformHealth>,
        val journalBytes: Long,
        val enabled: Boolean
    )
}
