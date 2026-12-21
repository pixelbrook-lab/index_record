package com.melonhu.indexrecord.nas

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.OpenInBrowser
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.melonhu.indexrecord.ui.settings.SettingsDropdownRow
import com.melonhu.indexrecord.ui.settings.SettingsSliderRow
import com.melonhu.indexrecord.ui.settings.SettingsSubPageScaffold
import com.melonhu.indexrecord.ui.settings.SettingsSwitchRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class NasEditField(
    val title: String,
    val placeholder: String,
    val helper: String,
    val sensitive: Boolean = false
) {
    LAN_URL(
        title = "局域网直连地址",
        placeholder = "https://index.example.com:8888",
        helper = "家庭 Wi-Fi 下优先直连，可填同域内网直连 HTTPS 或局域网地址。"
    ),
    WAN_URL(
        title = "外网 HTTPS 域名",
        placeholder = "https://index.example.com:8888",
        helper = "离家切换流量后自动无缝切至外网加密通道，可留空。"
    ),
    BEARER_TOKEN(
        title = "同步令牌（Bearer Token）",
        placeholder = "irnas_...",
        helper = "在 NAS 网页控制中心生成，仅保存在本机应用私有目录。",
        sensitive = true
    )
}

private val RETENTION_DAY_OPTIONS = listOf(14, 30, 60, 90, 180)

@Composable
internal fun NasSettingsScreen(onBack: () -> Unit) {
    val cfg by NasSettings.config.collectAsState()
    val syncStatus by NasSyncManager.syncStatus.collectAsState()
    val dashboard by NasSyncManager.dashboardState.collectAsState()
    val relayStats by NasMediaRelayManager.stats.collectAsState()
    val review by NasSyncManager.archives.review.collectAsState()
    val library by NasSyncManager.archives.binding.state.collectAsState()
    val pending by NasSyncManager.outboxStatus.collectAsState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    var testing by remember { mutableStateOf(false) }
    var testMessage by remember { mutableStateOf<String?>(null) }
    var testSuccess by remember { mutableStateOf<Boolean?>(null) }
    var statusNotice by remember { mutableStateOf<String?>(null) }
    var editingField by remember { mutableStateOf<NasEditField?>(null) }
    var showPruneDialog by remember { mutableStateOf(false) }
    var pruning by remember { mutableStateOf(false) }
    var retryingFailed by remember { mutableStateOf(false) }

    var storageBreakdown by remember { mutableStateOf<NasLocalStorageBreakdown?>(null) }
    var showCleanDialog by remember { mutableStateOf(false) }
    var cleaningLocal by remember { mutableStateOf(false) }

    val isBusy = syncStatus.syncing || pruning || cleaningLocal || review.running

    fun refreshAll(forceRemote: Boolean) {
        // Run remote container status and local 5GB+ cache directory scan in parallel
        // so the NAS dashboard renders in ~50ms without waiting for filesystem walk.
        scope.launch {
            withContext(Dispatchers.IO) { NasSyncManager.refreshDashboardStatus(force = forceRemote) }
        }
        scope.launch {
            val scanned = withContext(Dispatchers.IO) { NasLocalStorageCleaner.scan(context) }
            storageBreakdown = scanned
        }
    }

    LaunchedEffect(cfg.enabled, cfg.lanBaseUrl, cfg.wanBaseUrl, cfg.bearerToken) {
        refreshAll(forceRemote = false)
    }

    fun triggerRetryFailedQueues() {
        if (retryingFailed) return
        retryingFailed = true
        scope.launch {
            val res = withContext(Dispatchers.IO) { NasSyncManager.retryNasFailedQueues("all") }
            retryingFailed = false
            res.fold(
                onSuccess = { r ->
                    val msg = if (r.totalRetried > 0) {
                        "已重新入队 ${r.totalRetried} 项（原图 ${r.mediaRetried} · OCR ${r.ocrRetried} · 向量 ${r.vectorRetried}）"
                    } else {
                        "当前 NAS 无失败队列项"
                    }
                    statusNotice = msg
                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                },
                onFailure = { err ->
                    statusNotice = err.message ?: "重试失败队列受阻"
                    Toast.makeText(context, statusNotice, Toast.LENGTH_SHORT).show()
                }
            )
        }
    }

    SettingsSubPageScaffold(
        title = "NAS 伴生协同",
        onBack = onBack
    ) {
        Spacer(modifier = Modifier.height(8.dp))

        NasDashboardCard(
            cfg = cfg,
            syncStatus = syncStatus,
            dashboard = dashboard,
            statusNotice = statusNotice,
            retryingFailed = retryingFailed,
            onRefresh = { refreshAll(forceRemote = true) },
            onRetryFailed = { triggerRetryFailedQueues() },
            archiveState = library,
            retryAt = pending.nextRetryAt,
            oldestWaitingAt = pending.oldestWaitingAt,
            pictureCount = relayStats.pendingCount
        )

        if (cfg.isConfigured) {
            NasArchiveReviewCard(
                state = library, review = review, busy = isBusy,
                onCheck = { NasSyncManager.checkArchiveAsync() },
                onConfirm = { NasSyncManager.confirmArchiveAsync(it) },
                onDismiss = { NasSyncManager.archives.dismiss() }
            )
        }

        if (isBusy && !review.running) {
            Spacer(modifier = Modifier.height(10.dp))
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }

        Spacer(modifier = Modifier.height(8.dp))

        SettingsSwitchRow(
            title = "启用飞牛 NAS 伴生协同",
            description = "将历史归档、原图缓存、OCR 与向量检索卸载至 NAS，节省手机空间与算力",
            checked = cfg.enabled,
            onCheckedChange = { enabled ->
                NasSettings.update { it.copy(enabled = enabled) }
                NasSyncManager.onConfigChanged()
                NasMediaRelayManager.onConfigChanged()
                if (enabled) refreshAll(forceRemote = true)
            }
        )

        Spacer(modifier = Modifier.height(12.dp))
        NasSectionTitle("连接与配对")

        if (cfg.webReaderUrl.isNotBlank()) {
            NasActionRow(
                title = "在浏览器打开 Web 阅览室",
                description = cfg.webReaderUrl,
                trailing = {
                    Icon(
                        imageVector = Icons.Outlined.OpenInBrowser,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                },
                onClick = {
                    openWebReaderInBrowser(context, cfg.webReaderUrl)
                }
            )
        }

        NasActionRow(
            title = "粘贴网页配对链接",
            description = "从 NAS 网页控制中心复制一键配对链接后点此自动填入",
            onClick = {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                val clip = clipboard?.primaryClip
                    ?.takeIf { it.itemCount > 0 }
                    ?.getItemAt(0)
                    ?.coerceToText(context)
                    ?.toString()
                    .orEmpty()
                val parsed = NasSettings.parsePairingString(clip)
                if (parsed != null) {
                    val lanErr = NasSettings.validateEndpointInput(parsed.lanBaseUrl)
                    val wanErr = NasSettings.validateEndpointInput(parsed.wanBaseUrl)
                    if (lanErr != null || wanErr != null) {
                        val msg = lanErr ?: wanErr!!
                        statusNotice = msg
                        Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                    } else {
                        NasSettings.applyPairing(parsed)
                        NasSyncManager.onConfigChanged()
                        NasMediaRelayManager.onConfigChanged()
                        testMessage = null
                        testSuccess = null
                        statusNotice = "已导入 NAS 配对信息，请点击下方「测试连接」验证"
                        Toast.makeText(context, "已导入 NAS 配对信息", Toast.LENGTH_SHORT).show()
                        refreshAll(forceRemote = true)
                    }
                } else {
                    statusNotice = "剪贴板中未检测到配对链接（请在 NAS 网页控制中心复制）"
                    Toast.makeText(context, "剪贴板中未检测到配对链接", Toast.LENGTH_SHORT).show()
                }
            }
        )

        NasActionRow(
            title = "测试连接",
            description = when {
                testing -> "正在探测局域网直连与外网通道…"
                testMessage != null -> testMessage!!
                else -> "验证 NAS 连通性、路由延迟与服务端检索能力"
            },
            descriptionColor = when {
                testing -> MaterialTheme.colorScheme.onSurfaceVariant
                testSuccess == true -> MaterialTheme.colorScheme.primary
                testSuccess == false -> MaterialTheme.colorScheme.error
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            },
            enabled = !testing,
            trailing = if (testing) {
                { CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp) }
            } else {
                null
            },
            onClick = {
                testing = true
                testMessage = null
                testSuccess = null
                scope.launch {
                    val res = withContext(Dispatchers.IO) { NasSyncManager.testConnection() }
                    testing = false
                    res.fold(
                        onSuccess = { cap ->
                            testSuccess = true
                            val routeName = if (cap.route == NasResolvedEndpoint.Route.LAN) "局域网直连" else "外网 HTTPS"
                            testMessage = "连接成功 · $routeName (${cap.latencyMs}ms) · v${cap.version} · ${cap.searchSources.size} 路检索"
                            refreshAll(forceRemote = true)
                        },
                        onFailure = { err ->
                            testSuccess = false
                            testMessage = err.message ?: "连接失败"
                        }
                    )
                }
            }
        )

        NasActionRow(
            title = "局域网直连地址",
            description = cfg.lanBaseUrl.ifBlank { "未配置（家庭 Wi-Fi 优先直连）" },
            onClick = { editingField = NasEditField.LAN_URL }
        )

        NasActionRow(
            title = "外网 HTTPS 域名",
            description = cfg.wanBaseUrl.ifBlank { "未配置（离家自动无缝切换，选填）" },
            onClick = { editingField = NasEditField.WAN_URL }
        )

        NasActionRow(
            title = "同步令牌（Bearer Token）",
            description = maskBearerToken(cfg.bearerToken),
            onClick = { editingField = NasEditField.BEARER_TOKEN }
        )

        Spacer(modifier = Modifier.height(12.dp))
        NasSectionTitle("同步与检索")

        SettingsSwitchRow(
            title = "搜索时补充 NAS 结果",
            description = "先显示本机命中，再补充资料库的正文、图片文字、语义和画面匹配。可在搜索页切换只搜本机。",
            checked = cfg.remoteSearchEnabled,
            onCheckedChange = { v -> NasSettings.update { it.copy(remoteSearchEnabled = v) } }
        )

        SettingsSwitchRow(
            title = "自动增量同步至 NAS",
            description = "分别记录正文和快照的待传进度。网络恢复或系统允许后台运行时，按下方条件继续。",
            checked = cfg.autoSyncEnabled,
            onCheckedChange = { v ->
                NasSettings.update { it.copy(autoSyncEnabled = v) }
                NasSyncManager.onConfigChanged()
            }
        )

        SettingsSwitchRow(
            title = "仅在 Wi-Fi 下自动同步",
            checked = cfg.syncWifiOnly,
            onCheckedChange = { v ->
                NasSettings.update { it.copy(syncWifiOnly = v) }
                NasSyncManager.onConfigChanged()
            }
        )

        SettingsSwitchRow(
            title = "仅在充电时自动同步",
            checked = cfg.syncChargingOnly,
            onCheckedChange = { v ->
                NasSettings.update { it.copy(syncChargingOnly = v) }
                NasSyncManager.onConfigChanged()
            }
        )

        SettingsSwitchRow(
            title = "冷数据详情远端回源",
            description = "手机瘦身清理的旧记录，从搜索点开详情时自动向 NAS 拉取全文与评论树",
            checked = cfg.detailFallbackEnabled,
            onCheckedChange = { v -> NasSettings.update { it.copy(detailFallbackEnabled = v) } }
        )

        SettingsDropdownRow(
            title = "图片加载与防 404 代理策略",
            selected = cfg.imageProxyMode,
            options = NasImageProxyMode.entries,
            label = { mode ->
                when (mode) {
                    NasImageProxyMode.OFF -> "关闭（始终直连原平台图床）"
                    NasImageProxyMode.FALLBACK_ON_404 -> "原图 404/失效时自动回源 NAS 归档（推荐）"
                    NasImageProxyMode.PREFER_NAS_THUMB -> "优先加载 NAS WebP 缩略图（极速省流）"
                }
            },
            onSelect = { mode -> NasSettings.update { it.copy(imageProxyMode = mode) } }
        )

        SettingsSwitchRow(
            title = "手机端旁路直传原图至 NAS（全平台通用）",
            description = buildString {
                append("将已加载并识别的原图补到 NAS，收到确认后移除手机暂存。不会发送登录凭据。S1 附件未加载时，可在楼层详情手动补图。")
                if (relayStats.uploadedCount > 0 || relayStats.skippedExistingCount > 0 || relayStats.pendingCount > 0) {
                    append("\n本轮已直传 ${relayStats.uploadedCount} 张")
                    if (relayStats.revivedCount > 0) append("（补齐 ${relayStats.revivedCount} 张）")
                    if (relayStats.skippedExistingCount > 0) append(" · 去重跳过 ${relayStats.skippedExistingCount} 张")
                    if (relayStats.pendingCount > 0) append(" · 待传 ${relayStats.pendingCount} 张")
                }
                if (relayStats.rejectedCount > 0) append("\n本轮 ${relayStats.rejectedCount} 张图片未被接收，已移出暂存队列")
                relayStats.lastError?.let { append("\n直传提示：$it") }
            },
            checked = cfg.mediaRelayEnabled,
            onCheckedChange = { v ->
                NasSettings.update { it.copy(mediaRelayEnabled = v) }
                NasMediaRelayManager.onConfigChanged()
            }
        )

        if (cfg.mediaRelayEnabled) {
            SettingsSwitchRow(
                title = "仅在 Wi-Fi 下旁路传图",
                description = "开启后仅在连接 Wi-Fi 时上传原图，避免消耗蜂窝流量（暂存上限 64 MB 自动淘汰）",
                checked = cfg.mediaRelayWifiOnly,
                onCheckedChange = { v ->
                    NasSettings.update { it.copy(mediaRelayWifiOnly = v) }
                    NasMediaRelayManager.onConfigChanged()
                }
            )
        }

        SettingsSliderRow(
            title = "本地冷数据瘦身保留期",
            description = "仅允许瘦身早于保留期且已确认入库 NAS 的手机本地冷记录",
            selected = closestRetentionOption(cfg.pruneRetentionDays),
            options = RETENTION_DAY_OPTIONS,
            label = { days -> "$days 天" },
            onSelect = { days -> NasSettings.update { it.copy(pruneRetentionDays = days) } }
        )

        SettingsSwitchRow(
            title = "每周自动核验并瘦身冷数据",
            description = buildString {
                append("在充电且连接 Wi-Fi 时逐条核对正文和快照，每 7 天最多自动清理一次")
                if (cfg.lastAutoPruneAt > 0L) {
                    append("（上次 ${formatShortTime(cfg.lastAutoPruneAt)}）")
                }
            },
            checked = cfg.autoPruneEnabled,
            onCheckedChange = { v ->
                NasSettings.update { it.copy(autoPruneEnabled = v) }
                if (v) NasSyncManager.maybeTriggerWeeklyAutoPruneAsync()
            }
        )

        Spacer(modifier = Modifier.height(12.dp))
        NasSectionTitle("数据维护与空间清理")

        NasActionRow(
            title = "立即补传待办",
            description = when {
                syncStatus.syncing -> syncStatus.lastBatchSummary.ifBlank { "正在分批推送未同步记录与历史快照…" }
                library.needsReview -> library.condition.message
                !dashboard.countsReliable -> "正在检查本机待办"
                dashboard.pendingLocalRecords > 0L || dashboard.pendingLocalSnapshots > 0L ->
                    "手动执行不受 Wi-Fi 和充电条件限制。待传 ${dashboard.pendingLocalRecords} 条记录、${dashboard.pendingLocalSnapshots} 份快照，点击继续上传"
                else -> "重新扫描并补传未确认的记录与快照。手动执行不受 Wi-Fi 和充电条件限制。"
            },
            enabled = cfg.isConfigured && !isBusy && (!library.needsReview || library.condition == ArchiveCondition.MIGRATING),
            onClick = {
                statusNotice = "正在核对待办，切换页面不会中断"
                NasSyncManager.triggerFullCatchupSyncAsync()
            }
        )

        NasActionRow(
            title = "重试 NAS 失败队列",
            description = when {
                retryingFailed -> "正在通知 NAS 重新调度失败的原图 / OCR / 向量任务…"
                dashboard.remoteStatus != null && dashboard.remoteStatus!!.totalFailedCount > 0 ->
                    "当前有 ${dashboard.remoteStatus!!.totalFailedCount} 项失败（原图 ${dashboard.remoteStatus!!.mediaFailed} · OCR ${dashboard.remoteStatus!!.ocrFailed} · 向量 ${dashboard.remoteStatus!!.vectorFailed}），点此一键重试"
                else -> "通知 NAS 仅重试失败的抓图 / OCR / 向量任务，不修改任何系统配置"
            },
            enabled = cfg.isConfigured && !retryingFailed && library.canWrite,
            trailing = if (retryingFailed) {
                { CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp) }
            } else {
                null
            },
            onClick = { triggerRetryFailedQueues() }
        )

        val breakdown = storageBreakdown
        NasActionRow(
            title = "清理手机本地冗余缓存与旧索引",
            description = when {
                cleaningLocal -> "正在安全释放选中的本地图缓存与旧索引…"
                breakdown == null -> "正在统计手机本地缓存与旧端侧模型占用…"
                breakdown.recommendedReclaimableBytes > 0L ->
                    "推荐可释放 ${NasLocalStorageCleaner.formatBytes(breakdown.recommendedReclaimableBytes)}（图缓存 ${NasLocalStorageCleaner.formatBytes(breakdown.imageCacheBytes)} · 旧模型 ${NasLocalStorageCleaner.formatBytes(breakdown.localModelsBytes)} · 旧向量 ${NasLocalStorageCleaner.formatBytes(breakdown.localVectorBytes)}），绝不动原始记录"
                breakdown.localFtsBytes > 0L ->
                    "图缓存与旧模型已清空；另保留本地离线文本库 ${NasLocalStorageCleaner.formatBytes(breakdown.localFtsBytes)}（点此可按需清理）"
                else -> "手机本地冗余图缓存与旧索引已处于精简状态（原始库 ${NasLocalStorageCleaner.formatBytes(breakdown.objectBoxBytes)}）"
            },
            enabled = !isBusy,
            onClick = {
                scope.launch {
                    storageBreakdown = withContext(Dispatchers.IO) { NasLocalStorageCleaner.scan(context) }
                    showCleanDialog = true
                }
            }
        )

        Spacer(modifier = Modifier.height(16.dp))

        NasDangerActionCard(
            title = "安全瘦身本地冷数据",
            description = if (pruning) {
                "正在逐批核对 NAS 上的记录正文和历史快照…"
            } else {
                "逐条核对 NAS 归档后，释放超过 ${cfg.pruneRetentionDays} 天的本地冷记录与索引；未同步记录绝不删除"
            },
            enabled = cfg.isConfigured && !isBusy && library.condition == ArchiveCondition.READY,
            onClick = { showPruneDialog = true }
        )

        Spacer(modifier = Modifier.height(24.dp))
    }

    editingField?.let { field ->
        val initialValue = when (field) {
            NasEditField.LAN_URL -> cfg.lanBaseUrl
            NasEditField.WAN_URL -> cfg.wanBaseUrl
            NasEditField.BEARER_TOKEN -> cfg.bearerToken
        }
        NasFieldEditDialog(
            field = field,
            initialValue = initialValue,
            onDismiss = { editingField = null },
            onSave = { newVal ->
                if (field == NasEditField.LAN_URL || field == NasEditField.WAN_URL) {
                    val validationErr = NasSettings.validateEndpointInput(newVal)
                    if (validationErr != null) {
                        statusNotice = validationErr
                        Toast.makeText(context, validationErr, Toast.LENGTH_LONG).show()
                        return@NasFieldEditDialog
                    }
                }
                editingField = null
                NasSettings.update { cur ->
                    when (field) {
                        NasEditField.LAN_URL -> cur.copy(lanBaseUrl = newVal)
                        NasEditField.WAN_URL -> cur.copy(wanBaseUrl = newVal)
                        NasEditField.BEARER_TOKEN -> cur.copy(bearerToken = newVal)
                    }
                }
                NasSyncManager.onConfigChanged()
                NasMediaRelayManager.onConfigChanged()
                testMessage = null
                testSuccess = null
                refreshAll(forceRemote = true)
            }
        )
    }

    if (showCleanDialog && storageBreakdown != null) {
        NasLocalCacheCleanDialog(
            breakdown = storageBreakdown!!,
            onDismiss = { showCleanDialog = false },
            onConfirm = { options ->
                showCleanDialog = false
                cleaningLocal = true
                scope.launch {
                    val outcome = withContext(Dispatchers.IO) {
                        NasLocalStorageCleaner.clean(context, options)
                    }
                    storageBreakdown = outcome.after
                    cleaningLocal = false
                    val msg = if (outcome.reclaimedBytes > 0L) {
                        "已释放 ${NasLocalStorageCleaner.formatBytes(outcome.reclaimedBytes)}（${outcome.actions.joinToString("、")}），原始记录完好无损"
                    } else {
                        "选中目录已为空，无需释放"
                    }
                    statusNotice = msg
                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                }
            }
        )
    }

    if (showPruneDialog) {
        AlertDialog(
            onDismissRequest = { showPruneDialog = false },
            icon = {
                Icon(
                    imageVector = Icons.Outlined.WarningAmber,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(36.dp)
                )
            },
            title = {
                Text(
                    text = "确认执行冷数据安全瘦身？",
                    color = MaterialTheme.colorScheme.error,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Text(
                    text = "将逐条核对超过 ${cfg.pruneRetentionDays} 天的已归档记录和关联快照。远端内容不符或核验期间本地数据发生变化时，取消本次清理。未确认上传的内容留在手机。",
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showPruneDialog = false
                        pruning = true
                        scope.launch {
                            val res = try {
                                withContext(Dispatchers.IO) { NasSyncManager.pruneColdRecords(cfg.pruneRetentionDays) }
                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                statusNotice = "清理未能完成，请重新检查本地数据和同步进度"
                                return@launch
                            } finally {
                                pruning = false
                            }
                            statusNotice = res.skippedReason ?: buildString {
                                append("安全瘦身完成：已释放 ${res.prunedCount} 条已归档冷记录")
                                if (res.prunedSnapshotCount > 0) {
                                    append("及 ${res.prunedSnapshotCount} 份快照")
                                }
                            }
                            refreshAll(forceRemote = true)
                        }
                    },
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.error
                    )
                ) {
                    Text(
                        text = "核验并瘦身",
                        fontWeight = FontWeight.SemiBold
                    )
                }
            },
            dismissButton = {
                Button(onClick = { showPruneDialog = false }) {
                    Text("取消")
                }
            }
        )
    }
}

@Composable
private fun NasDashboardCard(
    cfg: NasConfigSnapshot,
    syncStatus: NasSyncStatus,
    dashboard: NasDashboardState,
    statusNotice: String?,
    retryingFailed: Boolean,
    onRefresh: () -> Unit,
    onRetryFailed: () -> Unit,
    archiveState: NasArchiveState,
    retryAt: Long,
    oldestWaitingAt: Long,
    pictureCount: Int
) {
    val remote = dashboard.remoteStatus
    val (statusText, dotColor) = when {
        !cfg.enabled -> "未启用" to MaterialTheme.colorScheme.outline
        !cfg.isConfigured -> "待配置地址与令牌" to MaterialTheme.colorScheme.tertiary
        archiveState.needsReview -> "待核对" to MaterialTheme.colorScheme.tertiary
        syncStatus.syncing -> "同步推送中" to MaterialTheme.colorScheme.primary
        syncStatus.lastError != null -> "同步未完成" to MaterialTheme.colorScheme.error
        dashboard.loading && remote == null -> "检测中…" to MaterialTheme.colorScheme.outline
        dashboard.online && remote != null -> {
            val routeTag = if (remote.route == NasResolvedEndpoint.Route.LAN) "直连" else "外网"
            when {
                remote.shadowActive -> "显卡建库中 · ${remote.latencyMs}ms" to MaterialTheme.colorScheme.tertiary
                remote.overallStatus == "error" -> "磁盘告警 · ${remote.latencyMs}ms" to MaterialTheme.colorScheme.error
                remote.totalFailedCount > 0 -> "在线($routeTag) · ${remote.totalFailedCount} 失败" to MaterialTheme.colorScheme.tertiary
                else -> "运行正常 · $routeTag ${remote.latencyMs}ms" to MaterialTheme.colorScheme.primary
            }
        }
        dashboard.probeError != null || syncStatus.lastError != null -> "连接异常" to MaterialTheme.colorScheme.error
        else -> "已就绪" to MaterialTheme.colorScheme.primary
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "NAS 容器运行状态",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(dotColor)
                    )
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.labelMedium,
                        color = dotColor,
                        fontWeight = FontWeight.Medium
                    )
                    if (cfg.isConfigured) {
                        IconButton(
                            onClick = onRefresh,
                            enabled = !dashboard.loading,
                            modifier = Modifier.size(28.dp)
                        ) {
                            if (dashboard.loading) {
                                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                            } else {
                                Icon(
                                    imageVector = Icons.Outlined.Refresh,
                                    contentDescription = "刷新容器状态",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            val totalLocal = dashboard.localTotalRecords
            val syncedLocal = (totalLocal - dashboard.pendingLocalRecords).coerceAtLeast(0L)
            Text(
                text = buildString {
                    if (archiveState.needsReview) {
                        append(if (dashboard.countsReliable) "手机保留 $totalLocal 条记录" else "正在核对手机数据")
                        append(" · 原进度未计入当前资料库")
                    } else if (!dashboard.countsReliable) {
                        append("正在核对手机待传进度")
                    } else if (totalLocal > 0L) {
                        append("本地已同步 $syncedLocal / $totalLocal 条")
                        if (dashboard.pendingLocalRecords > 0L) {
                            append(" · 还差 ${dashboard.pendingLocalRecords} 条")
                        } else if (dashboard.pendingLocalSnapshots == 0L && syncStatus.lastError == null && !syncStatus.syncing &&
                            dashboard.online && archiveState.condition == ArchiveCondition.READY) {
                            append(if (remote?.snapshotsCount == 0) " · 正文已确认，无待传快照" else " · 正文和快照已确认")
                        }
                    } else {
                        append("已确认入库 ${syncStatus.ackedRecordCount} 条")
                    }
                    if (!archiveState.needsReview && syncStatus.lastSyncAt > 0L) {
                        append(" · ${formatShortTime(syncStatus.lastSyncAt)}")
                    }
                },
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium
            )

            if (cfg.isConfigured && !archiveState.needsReview && dashboard.countsReliable && totalLocal > 0L) {
                val ratio = (syncedLocal.toFloat() / totalLocal.toFloat()).coerceIn(0f, 1f)
                Spacer(modifier = Modifier.height(6.dp))
                LinearProgressIndicator(
                    progress = { ratio },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                        .clip(RoundedCornerShape(999.dp))
                )
            }

            if (cfg.isConfigured && !archiveState.needsReview) {
                if (dashboard.countsReliable && (dashboard.pendingLocalRecords > 0L || dashboard.pendingLocalSnapshots > 0L)) {
                    if (oldestWaitingAt > 0L) {
                        DashboardMetricRow(label = "最早待传", value = formatShortTime(oldestWaitingAt))
                    }
                    if (!syncStatus.syncing) {
                        val context = LocalContext.current
                        val wifi = NasMediaRelayManager.isWifiConnected(context)
                        val charging = context.getSystemService(android.os.BatteryManager::class.java)?.isCharging == true
                        val reason = when {
                            !cfg.autoSyncEnabled -> "自动同步已关闭，可手动补传"
                            cfg.syncWifiOnly && !wifi -> "等待连接 Wi-Fi"
                            cfg.syncChargingOnly && !charging -> "等待充电"
                            !dashboard.online -> "资料库暂未连接"
                            else -> null
                        }
                        if (reason != null) DashboardMetricRow(label = "正文与快照", value = reason)
                    }
                }
                if (dashboard.countsReliable && dashboard.pendingLocalSnapshots > 0L) {
                    DashboardMetricRow(label = "历史快照", value = "待传 ${dashboard.pendingLocalSnapshots} 份")
                }
                if (cfg.mediaRelayEnabled && pictureCount > 0) {
                    DashboardMetricRow(label = "手机暂存", value = "$pictureCount 张图片待传")
                }
                if (retryAt > System.currentTimeMillis() && !syncStatus.syncing) {
                    DashboardMetricRow(label = "下次重试", value = "预计 " + formatShortTime(retryAt))
                }
            }
            if (remote != null) {
                Spacer(modifier = Modifier.height(10.dp))
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
                Spacer(modifier = Modifier.height(8.dp))

                if (dashboard.online) remote.receipt?.let {
                    DashboardMetricRow(label = "最近一批", value = it.summary())
                }
                DashboardMetricRow(
                    label = "NAS 归档",
                    value = "${remote.recordsCount} 条 · 快照 ${remote.snapshotsCount} 份 · 运行 ${formatUptime(remote.uptimeSeconds)}"
                )
                DashboardMetricRow(
                    label = "原图归档",
                    value = buildString {
                        append("${remote.mediaDone}/${remote.mediaTotal} 张")
                        if (remote.mediaPending > 0) append(" · 待 ${remote.mediaPending}")
                        if (remote.mediaFailed > 0) append(" · 失败 ${remote.mediaFailed}")
                        if (remote.mediaBytes > 0L) append(" (${NasLocalStorageCleaner.formatBytes(remote.mediaBytes)})")
                    }
                )
                if (remote.mediaFailed > 0 && remote.mediaFailureSummary.isNotBlank()) {
                    DashboardMetricRow(label = "原图失败原因", value = remote.mediaFailureSummary)
                }
                DashboardMetricRow(
                    label = "OCR 识图",
                    value = if (remote.ocrAvailable) {
                        "已识别 ${remote.ocrDone} 张" +
                            (if (remote.ocrPending > 0) " · 待 ${remote.ocrPending}" else "") +
                            (if (remote.ocrFailed > 0) " · 失败 ${remote.ocrFailed}" else "")
                    } else {
                        "未启用"
                    }
                )
                DashboardMetricRow(
                    label = "向量引擎",
                    value = when {
                        remote.shadowActive ->
                            "影子重建 ${remote.shadowProcessed}/${remote.shadowTotal} (${remote.vectorModel.ifBlank { remote.vectorProvider }})"
                        remote.vectorProvider == "disabled" -> "未启用（仅精确与 OCR）"
                        else ->
                            "${remote.vectorModel.ifBlank { remote.vectorProvider }} · ${remote.vectorDimensions}维 · 已建 ${remote.vectorDone}" +
                                (if (remote.vectorPending > 0) " · 待 ${remote.vectorPending}" else "")
                    }
                )
                if (remote.shadowActive && remote.shadowTotal > 0) {
                    val sRatio = (remote.shadowProcessed.toFloat() / remote.shadowTotal.toFloat()).coerceIn(0f, 1f)
                    LinearProgressIndicator(
                        progress = { sRatio },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp)
                            .height(4.dp)
                            .clip(RoundedCornerShape(999.dp))
                    )
                }
                DashboardMetricRow(
                    label = "NAS 空间",
                    value = "剩 ${NasLocalStorageCleaner.formatBytes(remote.diskFreeBytes)} (${String.format(Locale.US, "%.1f", remote.diskFreePct)}%) · 归档 ${NasLocalStorageCleaner.formatBytes(remote.totalDataBytes)}"
                )
            } else {
                val activeEndpoint = cfg.lanBaseUrl.ifBlank { cfg.wanBaseUrl }
                if (activeEndpoint.isNotBlank()) {
                    Text(
                        text = "目标地址：$activeEndpoint",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }
            }

            if (!archiveState.needsReview && syncStatus.lastBatchSummary.isNotBlank()) {
                Text(
                    text = syncStatus.lastBatchSummary,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (syncStatus.syncing) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 6.dp)
                )
            }

            if (!archiveState.needsReview && !syncStatus.syncing && syncStatus.lastError.isNullOrBlank()) {
                statusNotice?.let { notice ->
                    Text(
                        text = notice,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }
            }

            val errText = if (archiveState.needsReview) dashboard.probeError else syncStatus.lastError ?: dashboard.probeError
            if (!syncStatus.syncing && !errText.isNullOrBlank()) {
                Text(
                    text = "异常提示：$errText",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }

            if (remote != null && remote.totalFailedCount > 0) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(
                        onClick = onRetryFailed,
                        enabled = !retryingFailed && archiveState.canWrite
                    ) {
                        Text(if (retryingFailed) "正在重试…" else "重试 ${remote.totalFailedCount} 项失败队列")
                    }
                }
            }
        }
    }
}

@Composable
private fun DashboardMetricRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(66.dp)
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun NasLocalCacheCleanDialog(
    breakdown: NasLocalStorageBreakdown,
    onDismiss: () -> Unit,
    onConfirm: (NasLocalCleanOptions) -> Unit
) {
    var cleanImages by remember(breakdown) { mutableStateOf(breakdown.imageCacheBytes > 0L) }
    var cleanModels by remember(breakdown) { mutableStateOf(breakdown.localModelsBytes > 0L) }
    var cleanVector by remember(breakdown) { mutableStateOf(breakdown.localVectorBytes > 0L) }
    var cleanFts by remember(breakdown) { mutableStateOf(false) }
    var cleanRelayStaging by remember(breakdown) { mutableStateOf(false) }
    var disableAutoIndex by remember { mutableStateOf(true) }

    val selectedBytes = (if (cleanImages) breakdown.imageCacheBytes else 0L) +
        (if (cleanModels) breakdown.localModelsBytes else 0L) +
        (if (cleanVector) breakdown.localVectorBytes else 0L) +
        (if (cleanFts) breakdown.localFtsBytes else 0L) +
        (if (cleanRelayStaging) breakdown.mediaRelayStagingBytes else 0L)

    val options = NasLocalCleanOptions(
        cleanImageCache = cleanImages,
        cleanLocalModels = cleanModels,
        cleanLocalVector = cleanVector,
        cleanLocalFts = cleanFts,
        disableLocalAutoIndex = disableAutoIndex,
        cleanMediaRelayStaging = cleanRelayStaging
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "清理本地冗余缓存与旧索引",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = "仅清理手机端冗余搜索缓存与旧端侧模型，原始数据库（${NasLocalStorageCleaner.formatBytes(breakdown.objectBoxBytes)}）与同步断点绝不触碰。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(4.dp))
                CleanOptionCheckboxRow(
                    title = "本地搜索图缓存 (${NasLocalStorageCleaner.formatBytes(breakdown.imageCacheBytes)})",
                    subtitle = "开启 NAS 原图归档后冗余，通常可省数 GB",
                    checked = cleanImages,
                    onCheckedChange = { cleanImages = it }
                )
                CleanOptionCheckboxRow(
                    title = "手机旧端侧向量模型 (${NasLocalStorageCleaner.formatBytes(breakdown.localModelsBytes)})",
                    subtitle = "已由 NAS 显卡向量模型接管，删后不再占空间",
                    checked = cleanModels,
                    onCheckedChange = { cleanModels = it }
                )
                CleanOptionCheckboxRow(
                    title = "手机本地向量索引 (${NasLocalStorageCleaner.formatBytes(breakdown.localVectorBytes)})",
                    subtitle = "仅端侧语义搜索使用，NAS 检索不受影响",
                    checked = cleanVector,
                    onCheckedChange = { cleanVector = it }
                )
                CleanOptionCheckboxRow(
                    title = "手机本地 FTS 文本库 (${NasLocalStorageCleaner.formatBytes(breakdown.localFtsBytes)})",
                    subtitle = "默认保留用于无网时离线精确搜；极致省空间可勾",
                    checked = cleanFts,
                    onCheckedChange = { cleanFts = it }
                )
                if (breakdown.mediaRelayStagingBytes > 0L) {
                    CleanOptionCheckboxRow(
                        title = "旁路直传待上传暂存 (${NasLocalStorageCleaner.formatBytes(breakdown.mediaRelayStagingBytes)})",
                        subtitle = "默认保留等待传往 NAS，仅在放弃待传原图时勾选",
                        checked = cleanRelayStaging,
                        onCheckedChange = { cleanRelayStaging = it }
                    )
                }
                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                CleanOptionCheckboxRow(
                    title = "同步关闭手机端侧自动图片/语义索引",
                    subtitle = "防止清理后手机后台重新下载图缓存与耗电",
                    checked = disableAutoIndex,
                    onCheckedChange = { disableAutoIndex = it }
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = options.hasAnySelection,
                onClick = { onConfirm(options) }
            ) {
                Text("释放 ${NasLocalStorageCleaner.formatBytes(selectedBytes)}", fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        }
    )
}

@Composable
private fun CleanOptionCheckboxRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .clickable(role = Role.Checkbox) { onCheckedChange(!checked) }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.Top
    ) {
        Checkbox(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.size(28.dp)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.bodyMedium)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun NasSectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
    )
}

@Composable
private fun NasActionRow(
    title: String,
    description: String,
    enabled: Boolean = true,
    descriptionColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    trailing: (@Composable () -> Unit)? = null,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .alpha(if (enabled) 1f else 0.38f)
            .padding(horizontal = 12.dp, vertical = 16.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge
            )
            Text(
                text = description,
                style = MaterialTheme.typography.bodyMedium,
                color = descriptionColor,
                modifier = Modifier.padding(top = 4.dp)
            )
        }
        if (trailing != null) {
            Spacer(modifier = Modifier.width(12.dp))
            trailing()
        }
    }
}

@Composable
private fun NasDangerActionCard(
    title: String,
    description: String,
    enabled: Boolean,
    onClick: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .alpha(if (enabled) 1f else 0.38f),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.28f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.55f))
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 16.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.error
            )
            Text(
                text = description,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.padding(top = 4.dp)
            )
        }
    }
}

@Composable
private fun NasFieldEditDialog(
    field: NasEditField,
    initialValue: String,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit
) {
    var text by remember(field, initialValue) { mutableStateOf(initialValue) }
    var visible by remember(field) { mutableStateOf(!field.sensitive) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = field.title,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = field.helper,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    placeholder = { Text(field.placeholder) },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = if (field.sensitive) {
                        {
                            IconButton(onClick = { visible = !visible }) {
                                Icon(
                                    imageVector = if (visible) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                                    contentDescription = if (visible) "隐藏令牌" else "显示令牌"
                                )
                            }
                        }
                    } else {
                        null
                    },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(text) }) {
                Text("保存")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        }
    )
}

private fun openWebReaderInBrowser(context: Context, rawUrl: String) {
    val trimmed = rawUrl.trim()
    if (!trimmed.startsWith("https://", ignoreCase = true) && !trimmed.startsWith("http://", ignoreCase = true)) {
        Toast.makeText(context, "Web 阅览室地址格式无效", Toast.LENGTH_SHORT).show()
        return
    }
    runCatching {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(trimmed)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }.onFailure {
        Toast.makeText(context, "未找到可用的浏览器应用", Toast.LENGTH_SHORT).show()
    }
}

private fun maskBearerToken(token: String): String {
    val trimmed = token.trim()
    if (trimmed.isEmpty()) return "未配置（仅存本机应用私有目录）"
    return if (trimmed.length <= 12) {
        "${trimmed.take(4)}…（已配置）"
    } else {
        "${trimmed.take(12)}…（已配置）"
    }
}

private fun formatShortTime(millis: Long): String {
    if (millis <= 0L) return ""
    return SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(millis))
}

private fun formatUptime(seconds: Long): String {
    val s = seconds.coerceAtLeast(0L)
    val days = s / 86_400L
    val hours = (s % 86_400L) / 3_600L
    val mins = (s % 3_600L) / 60L
    return when {
        days > 0L -> "${days}天${hours}时"
        hours > 0L -> "${hours}时${mins}分"
        else -> "${mins.coerceAtLeast(1L)}分钟"
    }
}

private fun closestRetentionOption(days: Int): Int =
    RETENTION_DAY_OPTIONS.minByOrNull { kotlin.math.abs(it - days) } ?: 30
