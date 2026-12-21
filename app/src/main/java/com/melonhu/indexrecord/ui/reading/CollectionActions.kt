package com.melonhu.indexrecord.ui.reading

import androidx.compose.foundation.clickable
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
    val revision by CollectionLibrary.revision.collectAsState()
    val error by CollectionLibrary.failure.collectAsState()
    val initial=remember(state.archive,record.platformId,record.content) { CollectionEntry.local(state.archive,record) }
    var current by remember(initial.key){ mutableStateOf(initial) }
    var ready by remember(initial.key){ mutableStateOf(false) }
    var edit by remember(initial.key){ mutableStateOf(false) }
    LaunchedEffect(initial.key,revision) {
        current=CollectionLibrary.read(initial.key) ?: initial
        ready=true
    }
    LaunchedEffect(initial.key,state.connected) { if(state.connected)CollectionLibrary.load(initial.key) }
    FilterChip(current.starred,onClick={CollectionLibrary.change(current,CollectionEntry.STAR)},
        enabled=ready,label={Text(stringResource(R.string.ux_star))})
    FilterChip(current.later,onClick={CollectionLibrary.change(current,CollectionEntry.LATER)},
        enabled=ready,label={Text(stringResource(R.string.ux_later))})
    FilterChip(current.tags.isNotEmpty(),onClick={edit=true},enabled=ready,label={
        Text(stringResource(R.string.ux_tags)+(if(current.tags.isNotEmpty())" · "+current.tags.size else ""))
    })
    if(current.pending.isNotEmpty()){
        Text(stringResource(R.string.ux_saved_locally),style=MaterialTheme.typography.bodySmall,
            color=MaterialTheme.colorScheme.onSurfaceVariant,modifier=Modifier.fillMaxWidth())
    } else if(error==state.archive && state.connected){
        TextButton(onClick={CollectionLibrary.onConnected()}){Text(stringResource(R.string.ux_retry))}
    }
    if(edit){
        var input by remember(initial.key){mutableStateOf(current.tags.joinToString("，"))}
        AlertDialog(
            onDismissRequest={edit=false},title={Text(stringResource(R.string.ux_tag_edit))},
            text={OutlinedTextField(value=input,onValueChange={input=it.take(1100)},minLines=2,maxLines=6,
                label={Text(stringResource(R.string.ux_tags_hint))})},
            confirmButton={TextButton(onClick={
                CollectionLibrary.change(current,CollectionEntry.TAGS,CollectionEntry.labels(input))
                edit=false
            }){Text(stringResource(R.string.ux_apply))}},
            dismissButton={TextButton(onClick={edit=false}){Text(stringResource(R.string.ux_cancel))}}
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReadingLibraryCollection(onOpen:(RecordIdentity)->Unit){
    val access by ReadingLibrary.access.collectAsState()
    val revision by CollectionLibrary.revision.collectAsState()
    val failure by CollectionLibrary.failure.collectAsState()
    var filter by rememberSaveable {mutableIntStateOf(0)}
    var tag by rememberSaveable(access.archive){mutableStateOf<String?>(null)}
    var rows by remember(access.archive){mutableStateOf<List<CollectionEntry>?>(null)}
    var reload by remember{mutableIntStateOf(0)}
    var loading by remember{mutableStateOf(false)}
    LaunchedEffect(access,revision){rows=CollectionLibrary.rows(access.archive)}
    LaunchedEffect(access,reload) {
        loading=true
        try {CollectionLibrary.refresh()} finally{loading=false}
    }
    val options=remember(rows) {rows.orEmpty().flatMap { it.tags }.distinct().sorted()}
    val selectedTag=tag?.takeIf {it in options}
    val selected=remember(rows,filter,selectedTag){
        rows.orEmpty().filter { item->when(filter){
            0->item.starred
            1->item.later
            else->item.tags.isNotEmpty() && (selectedTag==null||selectedTag in item.tags)
        }}
    }
    LazyColumn(Modifier.fillMaxSize(),contentPadding=PaddingValues(horizontal=16.dp,vertical=8.dp)){
        item {
            FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)){
                listOf(R.string.ux_star,R.string.ux_later,R.string.ux_tagged).forEachIndexed { i,title->
                    FilterChip(filter==i,onClick={filter=i},label={Text(stringResource(title))})
                }
                if(access.connected)TextButton(enabled=!loading,onClick={reload++}){Text(stringResource(R.string.ux_refresh))}
            }
            if (loading||rows==null)LinearProgressIndicator(Modifier.fillMaxWidth())
            if(!access.connected || failure==access.archive){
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
        items(selected,key={it.key.identity.platform+":"+it.key.identity.contentId}){item->
            ListItem(headlineContent={
                Text(item.title.ifBlank{item.author.ifBlank { item.key.identity.contentId }},maxLines=2,overflow=TextOverflow.Ellipsis)
            },supportingContent={
                Text(listOf(PlatformCatalog.displayName(item.key.identity.platform), item.author,
                    item.tags.joinToString(" · "),if(item.pending.isNotEmpty())stringResource(R.string.ux_pending)else "")
                    .filter { it.isNotBlank() }.joinToString(" · "),maxLines=2,overflow=TextOverflow.Ellipsis)
            },modifier=Modifier.clickable{onOpen(item.key.identity)})
            HorizontalDivider()
        }
    }
}
