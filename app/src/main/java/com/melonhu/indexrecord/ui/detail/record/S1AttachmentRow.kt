package com.melonhu.indexrecord.ui.detail.record

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.melonhu.indexrecord.R
import com.melonhu.indexrecord.data.model.RecordContent
import com.melonhu.indexrecord.nas.NasArchivedPictures
import com.melonhu.indexrecord.nas.NasMediaRelayManager
import com.melonhu.indexrecord.nas.NasSearchAccess
import com.melonhu.indexrecord.nas.NasSettings
import com.melonhu.indexrecord.nas.S1Images
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun S1AttachmentRow(record: RecordContent) {
    if (record.platform != "stage1st") return
    val cfg by NasSettings.config.collectAsState()
    if (!cfg.isConfigured || !cfg.detailFallbackEnabled) return
    val urls by produceState<List<String>>(emptyList(),record.platformId,record.content) {
        value = withContext(Dispatchers.Default) { S1Images.sources(record) }
    }
    if (urls.isEmpty()) return
    var opened by remember(record.platformId) { mutableStateOf(false) }
    TextButton(onClick={opened=true}) {
        Text(stringResource(R.string.ux_s1_status)+" · "+urls.size)
    }
    if (opened) key(record.platformId) { AttachmentDialog(urls){opened=false} }
}

@Composable
private fun AttachmentDialog(urls: List<String>, close: () -> Unit) {
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    val cfg by NasSettings.config.collectAsState()
    val stats by NasMediaRelayManager.stats.collectAsState()
    val revision by NasSearchAccess.revision.collectAsState()
    val archive=remember(revision,cfg){NasArchivedPictures.archive()}
    var version by remember{mutableIntStateOf(0)}
    var active by remember{mutableIntStateOf(-1)}
    var selected by remember{mutableStateOf<Uri?>(null)}
    var waiting by remember{mutableStateOf(false)}
    var states by remember(archive){mutableStateOf<List<String>>(emptyList())}
    var error by remember(archive){mutableIntStateOf(0)}
    val picker=rememberLauncherForActivityResult(ActivityResultContracts.GetContent()){uri->selected=uri}
    LaunchedEffect(version,archive,stats.pendingCount,stats.uploadedCount,stats.rejectedCount) {
        if(archive==null){error=R.string.ux_not_loaded;return@LaunchedEffect}
        val result=withContext(Dispatchers.IO){
            runCatching {
                val staged=NasMediaRelayManager.listStagedItems(NasMediaRelayManager.stagingDir(context))
                    .filter { it.archive==null||it.archive==archive }.mapNotNull{S1Images.key(it.url)}.toSet()
                val wifi=NasMediaRelayManager.isWifiConnected(context)
                val server=NasArchivedPictures.states(urls,archive)
                server.mapIndexed { i,status ->
                    when {
                        status=="stored" -> status
                        S1Images.key(urls[i]) in staged -> if(cfg.mediaRelayWifiOnly&&!wifi)"wifi" else "staged"
                        else -> status
                    }
                }
            }
        }
        result.onSuccess { statuses ->
            statuses.forEachIndexed { i, state -> if (state=="stored") S1Images.markStored(archive,urls[i]) }
            states=statuses
            error=0
        }.onFailure{error=R.string.ux_s1_retry}
    }

    AlertDialog(
        onDismissRequest={if(!waiting)close()},
        title={Text(stringResource(R.string.ux_s1_attach)+" · "+states.count{it=="stored"}+" / "+urls.size)},
        text={
            Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                if(error!=0) Text(stringResource(error),color=MaterialTheme.colorScheme.error)
                if(!cfg.mediaRelayEnabled)Text(stringResource(R.string.ux_enable_relay),style=MaterialTheme.typography.bodySmall)
                if(error==0 && states.isEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth())
                for((i,state) in states.withIndex()) {
                    val label=when(state){
                        "stored" -> R.string.ux_s1_done
                        "denied" -> R.string.ux_s1_denied
                        "pending" -> R.string.ux_pending
                        "retry" -> R.string.ux_s1_retry
                        "staged" -> R.string.ux_s1_wait
                        "wifi" -> R.string.ux_s1_waitwifi
                        else -> R.string.ux_s1_missing
                    }
                    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                        Text("#"+(i+1)+"  "+stringResource(label),Modifier.weight(1f),style=MaterialTheme.typography.bodyMedium)
                        if(cfg.mediaRelayEnabled && state !in listOf("stored","staged","wifi")){
                            TextButton(enabled=!waiting && error==0,onClick={active=i;picker.launch("image/*")}) {
                                Text(stringResource(R.string.ux_s1_fill))
                            }
                        }
                    }
                }
            }
        },
        dismissButton={TextButton(onClick={version++;NasMediaRelayManager.kickUpload()},enabled=!waiting){
            Text(stringResource(R.string.ux_refresh))
        }},
        confirmButton={TextButton(onClick=close,enabled=!waiting){Text(stringResource(R.string.common_close))}}
    )

    val choice=selected
    if(choice!=null && active in urls.indices && archive!=null) {
        AlertDialog(
            onDismissRequest={if(!waiting)selected=null},
            title={Text(stringResource(R.string.ux_s1_pick)+" #"+(active+1))},
            text={Column {
                AsyncImage(model=choice,contentDescription=null,modifier=Modifier.fillMaxWidth().heightIn(max=185.dp))
                Text(stringResource(R.string.ux_confirm_image),style=MaterialTheme.typography.bodyMedium)
            }},
            confirmButton={TextButton(enabled=!waiting,onClick={
                waiting=true
                scope.launch {
                    val ok=withContext(Dispatchers.IO) {
                        runCatching {
                            context.contentResolver.openInputStream(choice)?.use {
                                S1Images.stage(context,archive,urls[active],it)
                            }==true
                        }.getOrDefault(false)
                    }
                    selected=null
                    waiting=false
                    if(ok)version++ else error=R.string.ux_s1_bad
                }
            }){Text(stringResource(R.string.ux_apply))}},
            dismissButton={TextButton(enabled=!waiting,onClick={selected=null}){Text(stringResource(R.string.ux_cancel))}}
        )
    }
}
