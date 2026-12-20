package com.melonhu.indexrecord.share

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import java.io.File

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun XhsOptionsSheet(
    note: XhsNote,
    initial: XhsOptions,
    thumbnails: List<File?>,
    onDismiss: () -> Unit,
    onApply: (XhsOptions) -> Unit
) {
    var options by remember { mutableStateOf(initial) }
    val color = MaterialTheme.colorScheme
    val count = options.selected.size
    ModalBottomSheet(
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        onDismissRequest = onDismiss
    ) {
        Column(
            Modifier.fillMaxWidth().heightIn(max = (LocalConfiguration.current.screenHeightDp * 0.85f).dp)
                .padding(horizontal = 18.dp).navigationBarsPadding()
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween) {
                val compact = compactShareControls()
                Text(
                    if (compact) "已选 $count/${note.images.size}" else "选择图片  $count / ${note.images.size}",
                    modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium
                )
                if (note.images.isNotEmpty()) {
                    val all = count == note.images.size
                    TextButton(onClick = {
                        options = options.copy(selected = if (all) emptySet() else note.images.indices.toSet())
                    }) { Text(if (all) "取消全选" else "全选") }
                }
            }
            LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = 72.dp),
                modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(note.images.size) { index ->
                    val chosen = index in options.selected
                    val shape = RoundedCornerShape(12.dp)
                    Box(
                        Modifier.aspectRatio(1f).clip(shape).background(color.surfaceVariant)
                            .then(if (chosen) Modifier.border(2.dp, color.primary, shape) else Modifier)
                            .semantics { selected = chosen }
                            .clickable(role = Role.Checkbox, onClickLabel = if (chosen) "取消选择" else "选中图片") {
                                val selection = if (chosen) options.selected - index else options.selected + index
                                options = options.copy(selected = selection)
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        val file = thumbnails.getOrNull(index)
                        if (file != null) {
                            AsyncImage(model = file, contentDescription = "原图 ${index + 1}",
                                contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                        } else {
                            Text("未加载", style = MaterialTheme.typography.labelSmall, color = color.onSurfaceVariant)
                        }
                        Text(if (chosen) "✓ ${index + 1}" else "${index + 1}",
                            modifier = Modifier.align(Alignment.TopEnd).padding(4.dp)
                                .background(if (chosen) color.primary else color.surface, CircleShape)
                                .padding(horizontal = 7.dp, vertical = 2.dp),
                            color = if (chosen) color.onPrimary else color.onSurface,
                            style = MaterialTheme.typography.labelMedium)
                    }
                }
                if (note.text.isNotBlank()) item(span = { GridItemSpan(maxLineSpan) }) {
                    Row(Modifier.fillMaxWidth().clickable { options = options.copy(includeText = !options.includeText) },
                        verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = options.includeText, onCheckedChange = { options = options.copy(includeText = it) })
                        Text("保留笔记正文 · ${note.text.length} 字")
                    }
                }
                if (count > 0) item(span = { GridItemSpan(maxLineSpan) }) {
                    Column {
                        Text("图片质量", style = MaterialTheme.typography.titleSmall)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            XhsQuality.entries.forEach { quality ->
                                FilterChip(
                                    selected = options.quality == quality,
                                    onClick = { options = options.copy(quality = quality) },
                                    label = { Text(quality.label) }
                                )
                            }
                        }
                        Text(
                            if (options.quality == XhsQuality.ORIGINAL)
                                "保留已取得的原文件和图片元数据。HEIF 等格式会转为 JPEG。"
                            else "图片按比例压缩为 JPEG，动图保留首帧。按原顺序排版，部分选图会标注节选。",
                            style = MaterialTheme.typography.bodySmall,
                            color = color.onSurfaceVariant
                        )
                        Spacer(Modifier.height(10.dp))
                    }
                }
            }
            Button(
                onClick = { onApply(options) },
                enabled = options.validFor(note),
                modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp)
            ) { Text(if (options.validFor(note)) "更新预览" else "至少选择一张图或保留正文") }
        }
    }
}
