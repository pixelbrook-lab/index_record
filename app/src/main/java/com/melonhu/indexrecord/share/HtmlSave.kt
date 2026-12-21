package com.melonhu.indexrecord.share

import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.OutputStream

internal enum class HtmlSaveResult { SAVED, WRITE_FAILED, PICKER_FAILED, MISSING_SOURCE }

/** Register once per activity. Never substitute a regenerated preview for the selected document. */
internal fun ComponentActivity.registerHtmlSave(
    busy: (Boolean) -> Unit,
    report: (HtmlSaveResult) -> Unit
): (File) -> Unit {
    val request = HtmlSaveRequest(busy, report)
    val picker = registerForActivityResult(ActivityResultContracts.CreateDocument("text/html")) { uri ->
        lifecycleScope.launch {
            request.finish(uri?.let { target -> { contentResolver.openOutputStream(target) } })
        }
    }
    return { file -> request.start(file) { picker.launch(it) } }
}

internal class HtmlSaveRequest(
    private val busy: (Boolean) -> Unit,
    private val report: (HtmlSaveResult) -> Unit
) {
    private var pending: File? = null

    fun start(file: File, pick: (String) -> Unit) {
        if (pending != null) return
        pending = file
        busy(true)
        try {
            pick(file.name)
        } catch (error: Exception) {
            clear()
            if (error is CancellationException) throw error
            report(HtmlSaveResult.PICKER_FAILED)
        }
    }

    suspend fun finish(open: (() -> OutputStream?)?) {
        try {
            if (open == null) return
            val file = pending ?: return report(HtmlSaveResult.MISSING_SOURCE)
            withContext(Dispatchers.IO) {
                file.inputStream().use { source ->
                    val size = file.length()
                    checkNotNull(open()).use { dest ->
                        check(source.copyTo(dest) == size && file.length() == size)
                    }
                }
            }
            report(HtmlSaveResult.SAVED)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            report(HtmlSaveResult.WRITE_FAILED)
        } finally {
            clear()
        }
    }

    private fun clear() {
        pending = null
        busy(false)
    }
}
