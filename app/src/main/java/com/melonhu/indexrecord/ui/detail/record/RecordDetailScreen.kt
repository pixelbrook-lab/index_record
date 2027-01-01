package com.melonhu.indexrecord.ui.detail.record


import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding


import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.activity.compose.LocalActivityResultRegistryOwner
import com.melonhu.indexrecord.share.AnswerShareActivity
import com.melonhu.indexrecord.share.XhsShareActivity
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable

import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.runtime.CompositionLocalProvider
import com.melonhu.indexrecord.ui.reading.LocalPassageReader
import com.melonhu.indexrecord.ui.reading.PassageAction
import com.melonhu.indexrecord.ui.reading.rememberPassageReader

import androidx.compose.ui.unit.dp
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.RecordContent
import com.melonhu.indexrecord.data.model.zhihuBody
import com.melonhu.indexrecord.ui.components.DetailTopAppBar
import com.melonhu.indexrecord.ui.components.SourceLinkAction
import com.melonhu.indexrecord.ui.detail.history.RecordHistoryAction
import com.melonhu.indexrecord.ui.components.ImageViewerDialog
import com.melonhu.indexrecord.presentation.replySectionPresentation
import com.melonhu.indexrecord.presentation.resolveRecordSourceLink
import com.melonhu.indexrecord.ui.detail.DetailLoadContent
import com.melonhu.indexrecord.ui.search.SearchBodyFrame
import com.melonhu.indexrecord.ui.reading.RecordVisit
import com.melonhu.indexrecord.ui.reading.ReadingToolbar
import com.melonhu.indexrecord.viewmodel.DetailLoadState
import androidx.compose.runtime.collectAsState
import com.melonhu.indexrecord.data.PlatformCatalog
import com.melonhu.indexrecord.ui.components.recordTypeLabel
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue


internal fun recordDetailTitle(record: RecordContent): String {
    val platform = if (record.platform == "stage1st") "S1" else PlatformCatalog.displayName(record.platform)
    val type = recordTypeLabel(record)
    return "$platform · $type"
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun RecordDetailScreen(
    record: UniversalRecord,
    onBack: () -> Unit,
    onOpenRecord: (UniversalRecord) -> Unit = {},
    listState: LazyListState = rememberLazyListState(),
    discussion: @Composable (RecordContent) -> Unit = {},
    onOpenQuestion: ((RecordContent) -> Unit)? = null
) {
    var commentSort by rememberSaveable { mutableStateOf(RecordDetailCommentSort.DEFAULT) }
    var viewerUrls by remember { mutableStateOf<List<String>>(emptyList()) }
    var viewerIndex by remember { mutableStateOf(0) }
    val viewModel = rememberRecordDetailViewModel(record)
    val data by viewModel.state.collectAsState()
    val isRetrying by viewModel.isRetrying.collectAsState()
    val detailRecord = data.snapshot.record
    val comments = data.snapshot.comments
    val showDiscussion = detailRecord.platform != "zhihu" || data.snapshot.rootRecord?.recordType !in setOf("article", "pin")
    val passage = if (data.loadState == DetailLoadState.Ready)
        rememberPassageReader(detailRecord, listState, if (showDiscussion) 2 else 1) else null

    val commentRows = rememberRecordDetailCommentRows(comments, commentSort, detailRecord)
    val replySection = replySectionPresentation(detailRecord, commentRows.size)
    val sourceLink = remember(detailRecord, data.snapshot.rootRecord, data.snapshot.related?.record) {
        resolveRecordSourceLink(detailRecord, data.snapshot.rootRecord ?: data.snapshot.related?.record)
    }
    val onImageClick: (List<String>, Int) -> Unit = { urls, index ->
        viewerUrls = urls
        viewerIndex = index
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            DetailTopAppBar(
                title = recordDetailTitle(detailRecord),
                onBack = onBack,
                actions = {
                    val host = LocalActivityResultRegistryOwner.current as? android.app.Activity
                    if (host != null && detailRecord.platform == "zhihu" && detailRecord.recordType == "answer" &&
                        detailRecord.content.isNotBlank() && detailRecord.zhihuBody().canShareAsAnswer) {
                        IconButton(onClick = { AnswerShareActivity.launch(host, detailRecord) }) {
                            Icon(Icons.Default.Share, contentDescription = "分享全文")
                        }
                    } else if (host != null && detailRecord.platform == "xiaohongshu" && detailRecord.recordType == "image_note") {
                        IconButton(onClick = { XhsShareActivity.launch(host, detailRecord) }) {
                            Icon(Icons.Default.Share, contentDescription = "分享图文")
                        }
                    } else {
                        com.melonhu.indexrecord.share.ArchiveShareAction(detailRecord)
                    }
                    if (passage != null) PassageAction(detailRecord, passage)
                    RecordHistoryAction(record)
                    SourceLinkAction(sourceLink, detailRecord.platform)
                }
            )
        }
    ) { padding ->
        val details: @Composable () -> Unit = {
            RecordVisit(detailRecord, data.snapshot.rootRecord ?: data.snapshot.related?.record,
                data.loadState == DetailLoadState.Ready)
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .onGloballyPositioned { passage?.viewport = it }
                    .padding(horizontal = 16.dp),
                state = listState
            ) {
                item {
                    val questionClick = onOpenQuestion?.takeIf {
                        detailRecord.platform == "zhihu" && detailRecord.recordType == "answer"
                    }
                    RecordDetailHeader(detailRecord, onImageClick = onImageClick,
                        onOpenQuestion = questionClick?.let { open -> { open(detailRecord) } })
                    if (data.loadState == DetailLoadState.Ready) ReadingToolbar(detailRecord)
                }
                if (showDiscussion) {
                    item(key = "discussion-nav") { discussion(detailRecord) }
                }
                item {
                    CompositionLocalProvider(LocalPassageReader provides passage) {
                        RecordDetailBody(detailRecord, onImageClick)
                    }
                }
                item { RecordDetailMetadata(data.statistics, data.hasMetadata) }
                // An absent question page already has a navigable directory above the answer.
                if (detailRecord.platform != "zhihu" || detailRecord.recordType != "answer" ||
                    data.snapshot.related?.record != null || onOpenQuestion == null
                ) {
                    item { RecordDetailRelatedRecord(data.snapshot.record, data.snapshot.related, onOpenRecord) }
                }

                item {
                    RecordDetailCommentsHeader(
                        count = commentRows.size,
                        commentSort = commentSort,
                        platform = detailRecord.platform,
                        hasNextPage = replySection.hasMore,
                        includesRemote = comments.any { it.id < 0 }
                    ) { commentSort = it }
                }
                item {
                    replySection.message?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall)
                    }
                }
                items(
                    count = commentRows.size,
                    key = { index -> commentRows[index].stableKey }
                ) { index ->
                    RecordDetailCommentItem(commentRows[index], onOpenRecord, onImageClick)
                }
                item { Spacer(modifier = Modifier.height(32.dp)) }
            }
        }
        DetailLoadContent(data.loadState, isRetrying, viewModel::retry, Modifier.padding(padding)) {
            SearchBodyFrame(detailRecord, listState, if (showDiscussion) 2 else 1, details)
        }
    }

    if (viewerUrls.isNotEmpty()) {
        ImageViewerDialog(
            urls = viewerUrls,
            initialIndex = viewerIndex,
            onDismiss = { viewerUrls = emptyList() }
        )
    }
}
