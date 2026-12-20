package com.melonhu.indexrecord.share

import android.os.Build
import android.text.format.Formatter
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.melonhu.indexrecord.ui.theme.IndexRecordTheme
import com.melonhu.indexrecord.viewmodel.SettingsViewModel

@Composable
internal fun compactShareControls(): Boolean =
    LocalConfiguration.current.screenWidthDp < 360 || LocalDensity.current.fontScale > 1.3f

/** The two independent share activities use the same appearance settings as MainActivity. */
@Composable
internal fun SharePreview(content: @Composable ColumnScope.() -> Unit) {
    val settings: SettingsViewModel = viewModel()
    val mode by settings.themeMode.collectAsState()
    val color by settings.themeColor.collectAsState()
    val dynamic by settings.monetDynamicColor.collectAsState()
    IndexRecordTheme(themeMode = mode, themeColor = color, dynamicColor = dynamic) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().safeDrawingPadding(), content = content)
        }
    }
}

@Composable
internal fun PreviewHeader(
    title: String,
    source: String,
    size: Long?,
    enabled: Boolean,
    onBack: () -> Unit,
    onSave: () -> Unit,
    onTemporary: () -> Unit,
    extraActions: @Composable ColumnScope.(dismiss: () -> Unit) -> Unit = {}
) {
    var more by remember { mutableStateOf(false) }
    val context = LocalContext.current
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 6.dp).heightIn(min = 58.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回") }
        Column(Modifier.weight(1f).padding(vertical = 4.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(
                if (size == null) "$source · 本机排版" else "离线 HTML · " + Formatter.formatShortFileSize(context, size),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Box {
            IconButton(onClick = { more = true }, enabled = enabled) {
                Icon(Icons.Default.MoreVert, "更多分享方式")
            }
            DropdownMenu(expanded = more && enabled, onDismissRequest = { more = false }) {
                DropdownMenuItem(text = { Text("保存网页到手机") }, onClick = { more = false; onSave() })
                DropdownMenuItem(text = { Text("临时分享 HTML（不保存）") }, onClick = { more = false; onTemporary() })
                extraActions { more = false }
            }
        }
    }
    HorizontalDivider()
}

@Composable
internal fun PreviewNotice(message: String, enabled: Boolean, onRetry: (() -> Unit)? = null) {
    Surface(color = MaterialTheme.colorScheme.errorContainer) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(message, Modifier.weight(1f).padding(vertical = 8.dp), style = MaterialTheme.typography.bodySmall)
            if (onRetry != null) TextButton(onClick = onRetry, enabled = enabled) {
                Text("重新加载", color = MaterialTheme.colorScheme.onErrorContainer)
            }
        }
    }
}

@Composable
internal fun PreviewActions(
    summary: String,
    busy: Boolean,
    onShare: () -> Unit,
    shareable: Boolean = true,
    title: String = "",
    onEdit: (() -> Unit)? = null
) {
    val compact = compactShareControls()
    val buttonPadding = if (compact) PaddingValues(horizontal = 12.dp, vertical = 8.dp)
        else ButtonDefaults.ContentPadding
    HorizontalDivider()
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(
            Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(Modifier.weight(1f)) {
                if (onEdit != null) {
                    OutlinedButton(onClick = onEdit, enabled = !busy, contentPadding = buttonPadding) { Text("调整图文") }
                } else {
                    Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                }
            }
            Button(onClick = onShare, enabled = shareable && !busy, contentPadding = buttonPadding) {
                if (!compact || LocalDensity.current.fontScale < 1.6f) {
                    Icon(Icons.Default.Share, null, Modifier.size(17.dp))
                    Spacer(Modifier.width(6.dp))
                }
                Text(if (busy) "准备中…" else "分享网页")
            }
        }
        if (Build.VERSION.SDK_INT >= 29) Text(
            "分享时保存至「下载/小茵分享」",
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
