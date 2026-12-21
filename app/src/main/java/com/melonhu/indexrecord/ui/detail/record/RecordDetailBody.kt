package com.melonhu.indexrecord.ui.detail.record

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import com.melonhu.indexrecord.nas.S1Images
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.melonhu.indexrecord.data.model.RecordContent
import com.melonhu.indexrecord.presentation.recordBodyPresentation
import com.melonhu.indexrecord.ui.search.SearchableRecordText
import com.melonhu.indexrecord.presentation.displayPublishTime
import com.melonhu.indexrecord.ui.components.CoverImage

@Composable
internal fun RecordDetailBody(record: RecordContent, onImageClick: (List<String>, Int) -> Unit) {
    val presentation = recordBodyPresentation(record)
    if (presentation.content.isNotBlank()) {
        if (record.platform == "stage1st") {
            val stored = S1Images.available.collectAsState().value
            val matches = remember(record.content,stored) { stored.second.filter { record.content.contains(it) } }
            key(record.platformId,stored.first,matches) {
                SearchableRecordText(record, presentation, onImageClick)
            }
        } else {
            SearchableRecordText(record, presentation, onImageClick)
        }
    }
    if (presentation.fullWidthImages) {
        RecordFullWidthImages(presentation.images, onImageClick)
    } else {
        RecordAttachments(presentation.images, onImageClick)
    }
    Spacer(modifier = Modifier.height(8.dp))

    Text(
        text = displayPublishTime(record.publishTime),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.outline
    )
    Spacer(modifier = Modifier.height(16.dp))
}

@Composable
internal fun RecordFullWidthImages(images: List<String>, onImageClick: ((List<String>, Int) -> Unit)?) {
    if (images.isEmpty()) return
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        images.forEachIndexed { index, url ->
            val base = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
            AsyncImage(
                model = url,
                contentDescription = null,
                contentScale = ContentScale.FillWidth,
                modifier = if (onImageClick == null) base else base.clickable { onImageClick(images, index) }
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RecordAttachments(images: List<String>, onImageClick: ((List<String>, Int) -> Unit)?) {
    if (images.isEmpty()) return
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        images.forEachIndexed { index, url ->
            val thumbnail = Modifier.size(88.dp)
            CoverImage(url, if (onImageClick == null) thumbnail else thumbnail.clickable { onImageClick(images, index) })
        }
    }
}
