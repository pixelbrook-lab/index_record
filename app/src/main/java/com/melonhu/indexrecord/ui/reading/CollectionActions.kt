package com.melonhu.indexrecord.ui.reading

import androidx.compose.foundation.clickable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.melonhu.indexrecord.R
import com.melonhu.indexrecord.data.PlatformCatalog
import com.melonhu.indexrecord.data.model.RecordContent
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.reading.*

@Composable
internal fun ReadingActions(record:RecordContent) {
    val state by ReadingLibrary.access.collectAsState()
    if(state.archive.isBlank() || record.platformId.isBlank()) return
    val revision by CollectionLibrary.revision.collectAsState()
    val saveFailure by CollectionLibrary.saveFailure.collectAsState()
    val initial=remember(state.archive,record.platformId,record.content) { CollectionEntry.local(state.archive,record) }
    var current by remember(initial.key){ mutableStateOf(initial) }
    var ready by remember(initial.key){ mutableStateOf(false) }
    var edit by remember(initial.key){ mutableStateOf<CollectionEntry?>(null) }
    var refreshFailed by remember(initial.key){ mutableStateOf(false) }
    var localFailed by remember(initial.key){ mutableStateOf(false) }
    var reload by remember(initial.key){ mutableIntStateOf(0) }
    LaunchedEffect(initial.key,revision,reload) {
        val before=revision
        val loaded=runCatching { CollectionLibrary.read(initial.key) }
        if(!CollectionLibrary.editing(initial.key) && CollectionLibrary.revision.value==before) {
            localFailed=loaded.isFailure
            if(loaded.isSuccess) current=loaded.getOrNull() ?: initial
            ready=loaded.isSuccess
        }
    }
    LaunchedEffect(initial.key,state.connected,reload) {
        refreshFailed=state.connected && !CollectionLibrary.load(initial.key)
    }
    FilterChip(current.starred,onClick={
        val visible=current
        current=visible.copy(starred=!visible.starred)
        CollectionLibrary.change(visible,CollectionEntry.STAR,selected=!visible.starred)
    },
        enabled=ready,label={Text(stringResource(R.string.ux_star))})
    FilterChip(current.later,onClick={
        val visible=current
        current=visible.copy(later=!visible.later)
        CollectionLibrary.change(visible,CollectionEntry.LATER,selected=!visible.later)
    },
        enabled=ready,label={Text(stringResource(R.string.ux_later))})
    FilterChip(current.tags.isNotEmpty(),onClick={edit=current},enabled=ready,label={
        Text(stringResource(R.string.ux_tags)+(if(current.tags.isNotEmpty())" · "+current.tags.size else ""))
    })
    if(current.tags.size>32){
        Text("合并后超过 32 个标签，请删减后再同步。",style=MaterialTheme.typography.bodySmall,
            color=MaterialTheme.colorScheme.error)
    } else if(saveFailure==initial.key || localFailed){
        Text(stringResource(R.string.ux_fail),style=MaterialTheme.typography.bodySmall,
            color=MaterialTheme.colorScheme.error)
    } else if(current.pending.isNotEmpty()){
        Text(stringResource(R.string.ux_saved_locally),style=MaterialTheme.typography.bodySmall,
            color=MaterialTheme.colorScheme.onSurfaceVariant,modifier=Modifier.fillMaxWidth())
    }
    if(refreshFailed || localFailed) {
        TextButton(onClick={reload++}){Text(stringResource(R.string.ux_retry))}
    }
    edit?.let { original ->
        var input by remember(initial.key){mutableStateOf(original.tags.joinToString("\n"))}
        val labels=remember(input) { CollectionEntry.labels(input,original.tags) }
        val invalid=labels.size>32 || labels.any { it.codePointCount(0,it.length)>32 }
        AlertDialog(
            onDismissRequest={edit=null},title={Text(stringResource(R.string.ux_tag_edit))},
            text={OutlinedTextField(value=input,onValueChange={input=it},minLines=2,maxLines=6,isError=invalid,
                supportingText={if(invalid)Text("最多 32 个标签，每个标签最多 32 个字。")},
                label={Text(stringResource(R.string.ux_tags_hint))})},
            confirmButton={TextButton(enabled=!invalid,onClick={
                if(labels!=original.tags)CollectionLibrary.change(original,CollectionEntry.TAGS,labels)
                edit=null
            }){Text(stringResource(R.string.ux_apply))}},
            dismissButton={TextButton(onClick={edit=null}){Text(stringResource(R.string.ux_cancel))}}
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReadingLibraryCollection(onOpen:(RecordIdentity)->Unit){
    val access by ReadingLibrary.access.collectAsState()
    if(access.archive.isEmpty())return
    val revision by CollectionLibrary.revision.collectAsState()
    val saveFailure by CollectionLibrary.saveFailure.collectAsState()
    var filter by rememberSaveable {mutableIntStateOf(0)}
    var tag by rememberSaveable(access.archive){mutableStateOf<String?>(null)}
    var rows by remember(access.archive){mutableStateOf<List<CollectionEntry>?>(null)}
    var reload by remember{mutableIntStateOf(0)}
    var loading by remember{mutableStateOf(false)}
    var beforePairing by rememberSaveable(access.archive){mutableStateOf(false)}
    var preview by remember(access.archive){mutableStateOf<ShelfKey?>(null)}
    var removing by remember(access.archive){mutableStateOf<CollectionEntry?>(null)}
    var failure by remember(access.archive){mutableStateOf(false)}
    var localFailed by remember(access.archive){mutableStateOf(false)}
    LaunchedEffect(access,revision,reload){
        val result=runCatching { CollectionLibrary.rows(access.archive) }
        localFailed=result.isFailure
        if(result.isSuccess)rows=result.getOrNull()
    }
    LaunchedEffect(access,reload) {
        loading=true
        try {failure=access.connected && !CollectionLibrary.refresh()} finally{loading=false}
    }
    val deviceCount=rows.orEmpty().count { it.key.archive==DEVICE_SHELF }
    val canSwitch=access.archive!=DEVICE_SHELF && deviceCount>0
    val device=canSwitch && beforePairing
    val section=if(device) DEVICE_SHELF else access.archive
    val scoped=remember(rows,section){rows.orEmpty().filter { it.key.archive==section }}
    val options=remember(scoped) {scoped.flatMap { it.tags }.distinct().sorted()}
    val selectedTag=tag?.takeIf {it in options}
    val selected=remember(scoped,filter,selectedTag){
        scoped.filter { item->when(filter){
            0->item.starred
            1->item.later
            else->item.tags.isNotEmpty() && (selectedTag==null||selectedTag in item.tags)
        }}
    }
    LazyColumn(Modifier.fillMaxSize(),contentPadding=PaddingValues(horizontal=16.dp,vertical=8.dp)){
        item {
            FlowRow(horizontalArrangement=Arrangement.spacedBy(5.dp)){
                listOf(R.string.ux_star,R.string.ux_later,R.string.ux_tagged).forEachIndexed { i,title->
                    FilterChip(filter==i,onClick={filter=i},label={Text(stringResource(title))})
                }
                if((access.connected && !device)||localFailed)IconButton(enabled=!loading,onClick={reload++}){
                    Icon(Icons.Outlined.Refresh, contentDescription=stringResource(
                        if(failure || localFailed)R.string.ux_retry else R.string.ux_refresh))
                }
                if(canSwitch)FilterChip(device,onClick={beforePairing=!device;tag=null},label={Text("配对前 · $deviceCount")})
            }
            if ((loading && !device)||(rows==null && !localFailed))LinearProgressIndicator(Modifier.fillMaxWidth())
            if(localFailed || saveFailure?.archive==section){
                Text(stringResource(R.string.ux_fail),style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.error)
            }else if(device){
                Text("这些收藏仅保存在本机，不会同步到当前资料库。",style=MaterialTheme.typography.bodySmall)
            }else if(!access.connected || failure){
                Text(stringResource(R.string.ux_offline),style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if(filter==2 && options.isNotEmpty()){
                FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)){
                    options.forEach { value->
                        FilterChip(selectedTag==value,onClick={tag=value.takeUnless {it==selectedTag}},label={Text(value)})
                    }
                }
            }
        }
        if(!loading && rows!=null && selected.isEmpty())item{
            Text(stringResource(R.string.ux_collection_empty),Modifier.padding(vertical=30.dp),color=MaterialTheme.colorScheme.onSurfaceVariant)
        }
        items(selected,key={it.key.toString()}){item->
            ListItem(headlineContent={
                Text(item.title.ifBlank{item.author.ifBlank { item.key.identity.contentId }},maxLines=2,overflow=TextOverflow.Ellipsis)
            },supportingContent={
                Text(listOf(PlatformCatalog.displayName(item.key.identity.platform), item.author,
                    item.tags.joinToString(" · "),if(item.pending.isNotEmpty())stringResource(R.string.ux_pending)else "")
                    .filter { it.isNotBlank() }.joinToString(" · "),maxLines=2,overflow=TextOverflow.Ellipsis)
            },trailingContent=if(device){{ TextButton(onClick={removing=item}){Text("移除")} }} else null,
                modifier=Modifier.clickable{if(device)preview=item.key else onOpen(item.key.identity)})
            HorizontalDivider()
        }
    }
    preview?.let { OfflineReader(it,deviceCollection=true){preview=null} }
    removing?.let { item ->
        AlertDialog(onDismissRequest={removing=null},title={Text("移除配对前的收藏？")},
            text={Text("将移除这条记录在本机的星标、稍后读和标签。原记录、离线副本和当前资料库不受影响。")},
            confirmButton={TextButton(onClick={CollectionLibrary.removeDeviceEntry(item.key);removing=null}){Text("移除")}},
            dismissButton={TextButton(onClick={removing=null}){Text(stringResource(R.string.ux_cancel))}})
    }
}
