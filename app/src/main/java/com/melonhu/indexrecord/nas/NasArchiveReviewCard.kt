package com.melonhu.indexrecord.nas

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** A network route change is ordinary. Ask for consent only when a different data set may receive data. */
@Composable
internal fun NasArchiveReviewCard(
    state: NasArchiveState, review: NasArchiveReview, busy: Boolean, onCheck: () -> Unit,
    onConfirm: (NasArchiveDiff) -> Unit, onDismiss: () -> Unit
) {
    val diff = review.diff
    var askCheck by remember(state.remote?.id) { mutableStateOf(false) }
    var askApply by remember(diff) { mutableStateOf(false) }
    val blocked = state.needsReview
    val shade = when {
        blocked && state.condition != ArchiveCondition.MIGRATING -> MaterialTheme.colorScheme.errorContainer
        else -> MaterialTheme.colorScheme.surfaceVariant
    }
    val available = state.remote?.legacy == false && state.condition != ArchiveCondition.RECHECK
    val label = when {
        review.running -> "正在核对资料库"
        diff != null -> "核对结果"
        state.condition == ArchiveCondition.READY -> "资料库核对"
        else -> state.condition.message
    }
    Surface(
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        shape = MaterialTheme.shapes.medium,
        color = shade.copy(alpha = 0.52f),
        contentColor = MaterialTheme.colorScheme.onSurface
    ) {
        Column(
            Modifier.padding(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(label, style = MaterialTheme.typography.titleSmall)
            if (review.running) {
                if (review.total > 0) {
                    LinearProgressIndicator(
                        progress = { (review.done.toFloat() / review.total).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text("已核对 ${review.done} / ${review.total} 项，期间保留手机数据。", style = MaterialTheme.typography.bodySmall)
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            } else if (diff != null) {
                Text("目标库 · ${diff.target.id.take(8)}　已匹配 ${diff.validRecords} 条记录、${diff.validSnapshots} 份快照",
                    style = MaterialTheme.typography.bodyMedium)
                Text("缺少 ${diff.missingRecords} 条记录、${diff.missingSnapshots} 份快照，${diff.changedRecords} 条记录版本不同。",
                    style = MaterialTheme.typography.bodyMedium)
                if (diff.conflictingSnapshots > 0) Text(
                    "${diff.conflictingSnapshots} 份快照内容冲突，未确认为已同步。保留手机副本。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onDismiss, enabled = !busy) { Text("暂不处理") }
                    TextButton(onClick = { askApply = true }, enabled = !busy && available) {
                        Text(if (blocked) "确认使用此库" else "采用核对结果")
                    }
                }
            } else {
                val hint = when (state.condition) {
                    ArchiveCondition.CHANGED -> "上次连接 · ${state.bound?.id?.take(8)}　当前 · ${state.remote?.id?.take(8)}。确认前不会把待传内容发送到新库。"
                    ArchiveCondition.MIGRATING -> "会在满足同步条件时核对旧进度。也可现在核对，首次耗时较长。"
                    ArchiveCondition.ROLLED_BACK, ArchiveCondition.INTERRUPTED ->
                        "原有确认可能已失效。请核对缺项，未确认前保留本地数据，暂停上传和清理。"
                    ArchiveCondition.LEGACY, ArchiveCondition.LEGACY_BLOCKED ->
                        "建议先升级 NAS 到 1.4.0。身份未确认前不执行冷数据清理。"
                    ArchiveCondition.UNKNOWN, ArchiveCondition.RECHECK -> "连接成功后才会更新同步进度。"
                    ArchiveCondition.CHECKING -> "正在重建同步进度，手机上的原始记录不受影响。"
                    ArchiveCondition.READY -> "已连接 · ${state.bound?.id?.take(8)}。恢复过备份或怀疑有遗漏时，可以逐项核对正文和快照。"
                }
                Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                review.note?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                if (state.remote?.legacy != true || state.needsReview) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = { askCheck = true }, enabled = !busy) { Text("核对差异") }
                    }
                }
            }
        }
    }
    if (askCheck) AlertDialog(
        onDismissRequest = { askCheck = false },
        title = { Text("核对资料库差异？") },
        text = { Text("本次会通过当前网络把记录和快照的编号发给已配置的 NAS，逐项比对摘要。核对本身不上传正文和图片，也不删除手机数据。大库可能需要几分钟。") },
        confirmButton = { TextButton(onClick = { askCheck = false; onCheck() }) { Text("开始核对") } },
        dismissButton = { TextButton(onClick = { askCheck = false }) { Text("取消") } }
    )
    if (askApply && diff != null) AlertDialog(
        onDismissRequest = { askApply = false },
        title = { Text("确认当前资料库？") },
        text = { Text("目标标识 · ${diff.target.id.take(8)}。将重新建立手机上的确认进度。缺失和变更的记录、快照及已允许直传的暂存图片，之后会按你的设置补传到此库。不会删除任一端的原始资料。") },
        confirmButton = { TextButton(onClick = { askApply = false; onConfirm(diff) }) { Text("确认使用") } },
        dismissButton = { TextButton(onClick = { askApply = false }) { Text("取消") } }
    )
}
