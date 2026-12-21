package com.melonhu.indexrecord.share

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.verticalScroll
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.lifecycleScope
import com.melonhu.indexrecord.R
import com.melonhu.indexrecord.data.model.RecordContent
import com.melonhu.indexrecord.data.model.zhihuBody
import com.melonhu.indexrecord.nas.NasArchivedPictures
import com.melonhu.indexrecord.nas.NasSettings
import com.melonhu.indexrecord.nas.NasSearchAccess
import kotlinx.coroutines.*

class AnswerShareActivity:ComponentActivity(){
    private var result by mutableStateOf<AnswerFiles.Ready?>(null)
    private var original by mutableStateOf<AnswerClip?>(null)
    private var editor by mutableStateOf<AnswerEditor?>(null)
    private var generating by mutableStateOf(false)
    private var status by mutableStateOf("")
    private var failure by mutableStateOf(false)
    private var busy by mutableStateOf(false)
    private var generation:Job?=null
    // Never substitute a freshly regenerated full answer for the excerpt the user chose to save.
    private var pendingSave: java.io.File? = null
    private val saveFile = registerForActivityResult(ActivityResultContracts.CreateDocument("text/html")) { uri ->
        val source = pendingSave
        pendingSave = null
        if (source == null || uri == null) {
            if (uri != null) tip(getString(R.string.answer_save_failed))
            busy = false
        } else lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    checkNotNull(contentResolver.openOutputStream(uri)).use { dest ->
                        source.inputStream().use { check(it.copyTo(dest) == source.length()) }
                    }
                }
                tip(getString(R.string.answer_saved))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                tip(getString(R.string.answer_save_failed))
            } finally {
                busy = false
            }
        }
    }

    private fun save() {
        if (busy || generating || failure) return
        val file = result?.file ?: return
        busy = true
        pendingSave = file
        try {
            saveFile.launch(file.name)
        } catch (_: Exception) {
            pendingSave = null
            busy = false
            tip(getString(R.string.answer_picker_failed))
        }
    }

    override fun onCreate(savedInstanceState:Bundle?){
        super.onCreate(savedInstanceState)
        val caller=callingPackage
        if(caller!="com.zhihu.android" && caller!=packageName){
            finish()
            return
        }
        enableEdgeToEdge()
        setContent { Preview() }
        generate(true)
    }

    private fun generate(pictures: Boolean, clip: AnswerClip? = null, useNas: Boolean = false) {
        if (busy) return
        val previous = result
        if (useNas && (previous == null || previous.counts.missing <= 0 || !NasArchivedPictures.available())) {
            tip(getString(R.string.answer_nas_unavailable))
            return
        }
        generation?.cancel()
        failure = false
        generating = true
        status = getString(if (previous != null && clip === previous.clip) R.string.ux_share_retrying else R.string.answer_preparing)
        val fromPage = callingPackage == "com.zhihu.android"
        generation = lifecycleScope.launch {
            val owner = currentCoroutineContext()[Job]
            try {
                val article = clip ?: original ?: run {
                    val bytes = requireNotNull(intent.getByteArrayExtra("answer_clip"))
                    withContext(Dispatchers.Default) { AnswerClip.parse(bytes, fromPage) }
                }
                if (original == null) original = article
                val prepared = AnswerFiles.prepare(applicationContext, article, pictures, previous, useNas) { message ->
                    runOnUiThread {
                        if (owner?.isActive == true) {
                            status = if (message.startsWith("整理配图")) {
                                getString(R.string.answer_images_progress, message.substringAfter("整理配图").trim())
                            } else getString(R.string.answer_preparing)
                        }
                    }
                }
                ensureActive()
                result = prepared
                if (useNas && prepared.counts.missing >= (previous?.counts?.missing ?: 0)) {
                    tip(getString(R.string.answer_nas_unfilled))
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (ex: Exception) {
                failure = true
                status = getString(if (previous == null) R.string.answer_prepare_failed else R.string.answer_previous_kept)
                android.util.Log.w("IRAnswerShare", "Preview failed: " + ex.javaClass.simpleName)
            } finally {
                if (owner?.isActive == true) generating = false
            }
        }
    }

    private fun tip(message:String){Toast.makeText(this,message,Toast.LENGTH_SHORT).show()}

    private fun share(fmt:String, asFile:Boolean=true){
        val ready=result?:return
        if (busy || generating || failure || !ready.clip.supports(fmt)) return
        busy=true
        lifecycleScope.launch{
            try{
                val file=if(fmt=="html")ready.file else AnswerFiles.alternate(applicationContext,ready,fmt)
                SharedDocument.send(this@AnswerShareActivity, file, fmt, asFile, getString(R.string.answer_share))
            }catch(cancel:CancellationException){throw cancel}
            catch(e:Exception){
                android.util.Log.w("IRAnswerShare","Share failed: "+e.javaClass.simpleName)
                tip(getString(if (asFile) R.string.answer_send_failed else R.string.answer_temp_failed))
            }
            finally{busy=false}
        }
    }

    @Composable
    private fun Preview() {
        val data = result
        val full = original
        val locked = busy || generating
        SharePreview {
            PreviewHeader(
                title = stringResource(R.string.answer_preview), source = stringResource(R.string.answer_platform),
                size = data?.file?.length(), enabled = data != null && !locked && !failure, onBack = ::finish,
                onSave = ::save, onTemporary = { share("html", false) }
            ) { dismiss ->
                if (data != null && !data.clip.isBook) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.answer_send_pdf)) },
                        onClick = { dismiss(); share("pdf") })
                    DropdownMenuItem(text = { Text(stringResource(R.string.answer_send_md)) },
                        onClick = { dismiss(); share("md") })
                }
            }
            if (data == null || full == null) {
                Column(
                    Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(26.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    if (!failure) CircularProgressIndicator()
                    Text(status)
                    if (failure) TextButton(onClick = { generate(true) }) { Text(stringResource(R.string.ux_retry)) }
                    if (!failure && full?.photos?.isNotEmpty() == true) {
                        TextButton(onClick = { generate(false) }) { Text(stringResource(R.string.answer_text_only)) }
                    }
                }
            } else {
                val clip = data.clip
                val missing = data.counts.missing
                val warnings = listOfNotNull(
                    if (clip.hasUnknownBody) stringResource(R.string.ux_share_unknown) else null,
                    if (data.counts.overLimit > 0) stringResource(R.string.answer_over_limit, AnswerClip.MAX_PHOTOS,
                        data.counts.overLimit) else null,
                    if (missing > 0) stringResource(R.string.answer_missing, missing) else null,
                    if (data.counts.mathFallbacks > 0) stringResource(R.string.answer_math, data.counts.mathFallbacks) else null
                )
                if (warnings.isNotEmpty()) PreviewNotice(warnings.joinToString(" · "), enabled = !locked)
                if (generating) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(status, Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.labelMedium)
                }
                if (missing > 0) {
                    val config by NasSettings.config.collectAsState()
                    val revision by NasSearchAccess.revision.collectAsState()
                    val available = remember(config, revision) { NasArchivedPictures.available() }
                    LazyRow(contentPadding = PaddingValues(horizontal = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        item {
                            TextButton(enabled = !locked, onClick = { generate(true, clip) }) {
                                Text(stringResource(R.string.ux_share_retry))
                            }
                        }
                        if (available) item {
                            TextButton(enabled = !locked, onClick = { generate(true, clip, useNas = true) }) {
                                Text(stringResource(R.string.ux_share_nas))
                            }
                        }
                    }
                }
                key(data.file.path) {
                    OfflineArticle(data.file, Modifier.weight(1f).fillMaxWidth(), OfflineSource.ZHIHU)
                }
                LazyRow(contentPadding = PaddingValues(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (clip.isBook || clip.isSelection) item {
                        TextButton(enabled = !locked, onClick = { generate(true, full) }) {
                            Text(stringResource(R.string.answer_restore_original))
                        }
                    }
                    if (!clip.isBook) item {
                        OutlinedButton(enabled = !locked, onClick = { editor = AnswerEditor.PARTS }) {
                            Text(stringResource(R.string.ux_share_part))
                        }
                    }
                    if (!clip.isSelection && full.answerId != null) item {
                        OutlinedButton(enabled = !locked, onClick = { editor = AnswerEditor.BOOK }) {
                            Text(stringResource(R.string.ux_share_book))
                        }
                    }
                }
                val summary = when {
                    clip.isBook -> stringResource(R.string.answer_book_summary, clip.chapters.size)
                    clip.isSelection -> stringResource(R.string.answer_part_summary, clip.selected.size)
                    else -> stringResource(R.string.answer_without_comments)
                }
                PreviewActions(
                    summary = stringResource(R.string.answer_summary, clip.characters,
                        clip.photos.size - missing - data.counts.overLimit, summary),
                    busy = locked, shareable = !failure, title = clip.title, onShare = { share("html") }
                )
                if (failure) {
                    AlertDialog(onDismissRequest = { failure = false }, text = { Text(status) },
                        confirmButton = {
                            TextButton(onClick = { failure = false }) { Text(stringResource(R.string.ux_share_check)) }
                        })
                }
                editor?.let { mode ->
                    AnswerPicker(mode, full, data, onDismiss = { editor = null }) { edited ->
                        editor = null
                        generate(true, edited)
                    }
                }
            }
        }
    }

    companion object {
        fun launch(host:Activity,record:RecordContent){
            if(record.platform!="zhihu"||record.recordType!="answer")return
            if (!record.zhihuBody().canShareAsAnswer || record.content.isBlank()) {
                Toast.makeText(host, R.string.answer_incomplete, Toast.LENGTH_LONG).show()
                return
            }
            (host as? androidx.lifecycle.LifecycleOwner)?.lifecycleScope?.launch {
                try{
                    val payload=withContext(Dispatchers.Default){AnswerClip.compress(AnswerClip.bodyFromRecord(record))}
                    host.startActivityForResult(Intent(host,AnswerShareActivity::class.java).putExtra("answer_clip",payload),0x45A3)
                } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { Toast.makeText(host, R.string.answer_prepare_failed, Toast.LENGTH_LONG).show() }
            }
        }
    }
}
