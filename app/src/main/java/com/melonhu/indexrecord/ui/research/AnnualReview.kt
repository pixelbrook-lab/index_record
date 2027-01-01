package com.melonhu.indexrecord.ui.research

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.google.gson.JsonObject
import com.melonhu.indexrecord.data.PlatformCatalog
import java.time.LocalDate
import java.time.ZoneOffset

private val metrics = mapOf("activeOpens" to "主动打开", "captures" to "收录次数", "records" to "去重条目")

private fun stats(data: JsonObject) = "活跃 ${data.num("activeDays")} 天 · " +
    "主动打开 ${data.num("topics")} 个主题，共 ${data.num("activeOpens")} 次\n" +
    "收录 ${data.num("captures")} 次 · 去重 ${data.num("records")} 条"

@Composable
private fun Interest(row: JsonObject, onOpen: OpenSource) {
    val ref = ResearchJson.source(row)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Caption("${ref.days} 天 · 打开 ${ref.opens} 次")
        SourceRow(ref, onOpen)
    }
}

@Composable
internal fun AnnualTab(session: ResearchSession, onOpen: OpenSource) {
    val today = remember { LocalDate.now(ZoneOffset.ofHours(8)) }
    var year by rememberSaveable { mutableIntStateOf(if (today.monthValue == 1) today.year-1 else today.year) }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically) {
            TextButton(enabled = year > 1970, onClick = { year-- }) { Text("上一年") }
            Text("$year 年", style = MaterialTheme.typography.titleMedium)
            TextButton(enabled = year < today.year, onClick = { year++ }) { Text("下一年") }
        }
        LoadLibrary(session, "annual", mapOf("year" to "$year")) { data ->
            val totals = data.getAsJsonObject("totals")
            val months = data.rows("months")
            val revisit = data.rows("revisited")
            var metric by rememberSaveable(year) {
                mutableStateOf(if (totals.num("activeOpens") > 0) "activeOpens" else "captures")
            }
            val peak = months.maxByOrNull { it.num(metric) }
            val max = peak?.num(metric)?.coerceAtLeast(1) ?: 1
            var selected by rememberSaveable(year, metric) { mutableIntStateOf(peak?.num("month") ?: 1) }
            val current = months.find { it.num("month") == selected }
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                item {
                    Text(stats(totals), style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(8.dp))
                    Caption("按北京时间计算。收录包括自动采集的评论，主动打开只统计设备上报的访问事件。全年和各月分别去重。")
                }
                if (totals.num("captures")==0 && totals.num("activeOpens")==0) {
                    item { Text("本年暂无快照或主动打开记录。") }
                    return@LazyColumn
                }
                item {
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        metrics.forEach { (key, label) ->
                            FilterChip(selected = metric == key, onClick = { metric = key }, label = { Text(label) })
                        }
                    }
                    months.chunked(6).forEach { line ->
                        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            line.forEach { month ->
                                val n = month.num("month")
                                val value = month.num(metric)
                                val highlight = n == selected
                                Surface(
                                    onClick = { selected = n }, shape = MaterialTheme.shapes.small,
                                    color = if (highlight) MaterialTheme.colorScheme.secondaryContainer
                                        else MaterialTheme.colorScheme.surfaceContainerLow,
                                    modifier = Modifier.weight(1f).semantics {
                                        contentDescription = "$n 月，${metrics[metric]} $value"
                                    }
                                ) {
                                    Column(Modifier.padding(vertical=6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                        Box(Modifier.height(60.dp), contentAlignment = Alignment.BottomCenter) {
                                            if (value > 0) Surface(Modifier.width(12.dp)
                                                .height((value.toFloat() * 60 / max).coerceAtLeast(3f).dp),
                                                shape = MaterialTheme.shapes.extraSmall, color = MaterialTheme.colorScheme.primary
                                            ) {}
                                        }
                                        Text("${n}月", style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                            }
                        }
                    }
                }
                if (current != null) {
                    val highlights = current.rows("highlights")
                    item {
                        Text("${selected} 月", style = MaterialTheme.typography.titleMedium)
                        Text(stats(current))
                        if (highlights.isEmpty()) Caption("本月暂无可定位的主动打开记录。")
                    }
                    items(highlights) { Interest(it, onOpen) }
                }
                item {
                    HorizontalDivider()
                    Text("跨天复访", Modifier.padding(top=12.dp), style = MaterialTheme.typography.titleMedium)
                    Caption(if (revisit.isEmpty()) "还没有跨天打开的讨论。" else "至少在两天主动打开，按天数和次数排列。")
                }
                items(revisit) { Interest(it, onOpen) }
                item { Text("平台分布", style = MaterialTheme.typography.titleMedium) }
                items(data.rows("platforms")) { row ->
                    Column {
                        Text(PlatformCatalog.displayName(row.str("platform")))
                        Caption("主动打开 ${row.num("activeOpens")} 次 · 收录 ${row.num("captures")} 次 · 去重 ${row.num("records")} 条")
                    }
                }
            }
        }
    }
}
