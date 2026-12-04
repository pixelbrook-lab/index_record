package com.melonhu.indexrecord.diagnostics

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal data class DiagnosticsEnvironment(
    val appVersion: String = "",
    val androidRelease: String = "",
    val deviceModel: String = "",
    val generatedAt: Long = 0L
)

/**
 * 把漏斗折成一份人能读、作者能照着改的报告。
 *
 * 报告里没有原始正文、没有未脱敏链接、没有作者信息 —— 用户要把它发出去，
 * 就不该需要先逐字检查一遍。日志里的链接在写入时已经脱敏过，这里直接透传。
 */
internal object DiagnosticsReport {

    private val STAMP_FORMAT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.US)
    private val DATE_FORMAT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.US)

    fun stateLabel(health: PlatformHealth): String = when (health) {
        PlatformHealth.OK -> "正常"
        PlatformHealth.NEVER_CAPTURED -> "从未成功"
        PlatformHealth.FAILING -> "连续失败"
        PlatformHealth.EMPTY_HEAVY -> "解析为空"
        PlatformHealth.VERSION_CHANGED -> "宿主升级后待适配"
        PlatformHealth.STALE -> "长期无成功"
    }

    fun renderMarkdown(
        snapshot: FunnelSnapshot,
        health: Map<String, PlatformHealth>,
        environment: DiagnosticsEnvironment,
        thresholds: HealthThresholds = HealthThresholds(),
        zone: ZoneId = ZoneId.systemDefault()
    ): String {
        fun time(value: Long?): String =
            if (value == null || value <= 0L) "—"
            else STAMP_FORMAT.format(Instant.ofEpochMilli(value).atZone(zone))

        val totals = snapshot.totals
        val out = StringBuilder()
        out.appendLine("# 采集诊断报告")
        out.appendLine()
        out.appendLine("生成时间：${time(environment.generatedAt)}")
        if (environment.appVersion.isNotBlank() || environment.deviceModel.isNotBlank()) {
            out.appendLine(
                listOf(
                    "小茵记录 ${environment.appVersion}".trim(),
                    "Android ${environment.androidRelease}".trim(),
                    environment.deviceModel
                ).filter { it.isNotBlank() }.joinToString(" · ")
            )
        }
        out.appendLine("日志区间：${time(snapshot.since)} → ${time(snapshot.until)}（${snapshot.journalEntries} 条事件）")
        out.appendLine()

        out.appendLine("## 一、总览")
        out.appendLine()
        out.appendLine("| 阶段 | 数量 |")
        out.appendLine("|---|---|")
        out.appendLine("| 命中目标请求 | ${totals.hits} |")
        out.appendLine("| 写入采集队列 | ${totals.enqueued} |")
        out.appendLine("| 应用侧接收 | ${totals.received} |")
        out.appendLine("| 解析成功（有记录） | ${totals.persistedCaptures} |")
        out.appendLine("| 解析成功但为空 | ${totals.emptyCaptures} |")
        out.appendLine("| 解析部分成功 | ${totals.partialCaptures} |")
        out.appendLine("| 解析失败 | ${totals.failedCaptures} |")
        out.appendLine("| 按录音模式跳过 | ${totals.ignoredCaptures} |")
        out.appendLine("| 实际写入记录 | ${totals.writtenRecords} 条 |")
        out.appendLine()

        out.appendLine("## 二、损耗位置")
        out.appendLine()
        out.appendLine("| 位置 | 数量 | 常见原因 |")
        out.appendLine("|---|---|---|")
        out.appendLine("| 命中→入队 | ${totals.lostAtHook} | 内容类型不是 JSON/文本、响应体为空、写盘失败（其中 ${totals.rejectedContentType} 次内容类型不符、${totals.rejectedEmptyBody} 次空 body、${totals.enqueueFailures} 次写盘失败） |")
        out.appendLine("| 入队→接收 | ${totals.lostInTransit} | Binder/ContentProvider 传输失败，或计数帧还没回传 |")
        out.appendLine("| 接收→解析 | ${totals.backlog} | 尚未轮到解析（正常积压），也可能是解析器没有匹配到这个 URL |")
        out.appendLine()

        if (snapshot.platforms.isNotEmpty()) {
            out.appendLine("## 三、各平台状态")
            out.appendLine()
            out.appendLine("| 平台 | 状态 | 命中 | 接收 | 入库捕获 | 写入记录 | 空结果 | 失败 | 最后成功 | 最后活动 | 宿主版本 |")
            out.appendLine("|---|---|---|---|---|---|---|---|---|---|---|")
            snapshot.platforms.forEach { platform ->
                val state = health[platform.platform] ?: PlatformHealth.OK
                out.appendLine(
                    "| ${platform.platform} | ${stateLabel(state)} | ${platform.counts.hits} | " +
                        "${platform.counts.received} | ${platform.counts.persistedCaptures} | " +
                        "${platform.counts.writtenRecords} | ${platform.counts.emptyCaptures} | " +
                        "${platform.counts.failedCaptures} | ${time(platform.lastSuccessAt)} | " +
                        "${time(platform.lastAttemptAt)} | ${platform.latestHostVersion ?: "—"} |"
                )
            }
            out.appendLine()
        }

        val problems = snapshot.platforms.mapNotNull { platform ->
            val state = health[platform.platform] ?: PlatformHealth.OK
            if (state == PlatformHealth.OK && platform.failures.isEmpty()) null
            else platform to state
        }
        out.appendLine("## 四、需要处理的问题")
        out.appendLine()
        if (problems.isEmpty()) {
            out.appendLine("没有发现异常。")
            out.appendLine()
        } else {
            problems.forEach { (platform, state) ->
                out.appendLine("### ${platform.platform} — ${stateLabel(state)}")
                when (state) {
                    PlatformHealth.VERSION_CHANGED -> out.appendLine(
                        "- 最后一次成功时宿主版本是 ${platform.versionAtLastSuccess ?: "未知"}，" +
                            "现在是 ${platform.latestHostVersion ?: "未知"}。接口结构很可能随升级变了。"
                    )
                    PlatformHealth.NEVER_CAPTURED -> out.appendLine(
                        "- 有 ${platform.counts.hits} 次命中、${platform.counts.received} 次接收，但没有任何一次写入成功。" +
                            "先确认宿主是否在 LSPosed 作用域内，以及宿主包名是否被 IndexRecordModule 覆盖。"
                    )
                    PlatformHealth.STALE -> out.appendLine(
                        "- 最后一次成功在 ${time(platform.lastSuccessAt)}，之后一直有活动。"
                    )
                    PlatformHealth.EMPTY_HEAVY -> out.appendLine(
                        "- ${platform.counts.emptyCaptures} 次解析成功但一条都没取到，占 ${platform.counts.received} 次接收的多数。" +
                            "通常是字段改名或列表结构变化。"
                    )
                    PlatformHealth.FAILING -> out.appendLine(
                        "- 最近连续失败 ${platform.failuresAfterLastSuccess} 次。"
                    )
                    PlatformHealth.OK -> Unit
                }
                platform.failures.forEach { failure ->
                    out.appendLine("- `${failure.stage}` ×${failure.count}：${failure.message}")
                }
                if (platform.hostApps.isNotEmpty()) {
                    out.appendLine("- 宿主包名：${platform.hostApps.joinToString(", ")}")
                }
                out.appendLine()
            }
        }

        if (snapshot.days.isNotEmpty()) {
            out.appendLine("## 五、按天统计")
            out.appendLine()
            out.appendLine("| 日期 | 接收 | 写入记录 | 失败 |")
            out.appendLine("|---|---|---|---|")
            snapshot.days.takeLast(14).forEach { day ->
                out.appendLine("| ${day.date} | ${day.received} | ${day.writtenRecords} | ${day.failed} |")
            }
            out.appendLine()
        }

        out.appendLine("## 六、怎么读这份报告")
        out.appendLine()
        out.appendLine("- **命中→入队**：Hook 看见了目标请求，但没交出去。差值为 0 说明 Hook 侧正常；差值大说明过滤条件过严或写盘失败。")
        out.appendLine("- **入队→接收**：宿主进程已经落盘，应用进程没收到。差值大说明跨进程同步链路断了。")
        out.appendLine("- **接收→解析**：差值大可能是正常积压（多刷一会儿就消化），也可能解析器不认识这个 URL。")
        out.appendLine("- **空结果**：解析不报错但拿不到条目。单个偶发正常，成规模就是平台改字段的信号。")
        out.appendLine("- 报告里的链接只保留域名和无语义路径段，数字 ID 已替换为 `#`，不含正文与作者信息。")
        out.appendLine("- 判定阈值：连续失败 ≥ ${thresholds.minFailures} 次（${thresholds.failureWindowMs / 3_600_000} 小时内）；" +
            "空结果 ≥ ${thresholds.minEmptySamples} 次且多于成功次数；${thresholds.staleAfterMs / 86_400_000} 天无成功视为长期无成功。")
        out.appendLine()
        return out.toString()
    }

    fun renderJson(
        snapshot: FunnelSnapshot,
        health: Map<String, PlatformHealth>,
        environment: DiagnosticsEnvironment
    ): String {
        val root = JsonObject()
        root.addProperty("format", "index_record_diagnostics")
        root.addProperty("version", 1)
        root.addProperty("generatedAt", environment.generatedAt)
        root.addProperty("appVersion", environment.appVersion)
        root.addProperty("androidRelease", environment.androidRelease)
        root.addProperty("deviceModel", environment.deviceModel)
        root.add("window", JsonObject().apply {
            addProperty("since", snapshot.since)
            addProperty("until", snapshot.until)
            addProperty("entries", snapshot.journalEntries)
        })
        root.add("totals", countsJson(snapshot.totals))
        val platforms = JsonArray()
        snapshot.platforms.forEach { platform ->
            platforms.add(JsonObject().apply {
                addProperty("platform", platform.platform)
                addProperty("state", (health[platform.platform] ?: PlatformHealth.OK).name)
                addProperty("hostVersion", platform.latestHostVersion)
                addProperty("versionAtLastSuccess", platform.versionAtLastSuccess)
                addProperty("lastSuccessAt", platform.lastSuccessAt)
                addProperty("lastFailureAt", platform.lastFailureAt)
                addProperty("lastAttemptAt", platform.lastAttemptAt)
                add("hostApps", JsonArray().apply { platform.hostApps.forEach(::add) })
                add("counts", countsJson(platform.counts))
                add("failures", JsonArray().apply {
                    platform.failures.forEach { failure ->
                        add(JsonObject().apply {
                            addProperty("stage", failure.stage)
                            addProperty("message", failure.message)
                            addProperty("count", failure.count)
                        })
                    }
                })
            })
        }
        root.add("platforms", platforms)
        root.add("days", JsonArray().apply {
            snapshot.days.forEach { day ->
                add(JsonObject().apply {
                    addProperty("date", day.date)
                    addProperty("received", day.received)
                    addProperty("writtenRecords", day.writtenRecords)
                    addProperty("failed", day.failed)
                })
            }
        })
        return root.toString()
    }

    private fun countsJson(counts: FunnelCounts): JsonObject = JsonObject().apply {
        addProperty("hits", counts.hits)
        addProperty("enqueued", counts.enqueued)
        addProperty("rejectedContentType", counts.rejectedContentType)
        addProperty("rejectedEmptyBody", counts.rejectedEmptyBody)
        addProperty("enqueueFailures", counts.enqueueFailures)
        addProperty("received", counts.received)
        addProperty("persistedCaptures", counts.persistedCaptures)
        addProperty("emptyCaptures", counts.emptyCaptures)
        addProperty("partialCaptures", counts.partialCaptures)
        addProperty("failedCaptures", counts.failedCaptures)
        addProperty("ignoredCaptures", counts.ignoredCaptures)
        addProperty("parsedRecords", counts.parsedRecords)
        addProperty("writtenRecords", counts.writtenRecords)
        addProperty("lostAtHook", counts.lostAtHook)
        addProperty("lostInTransit", counts.lostInTransit)
        addProperty("backlog", counts.backlog)
    }

    /** 打包成可直接发出的 zip：报告两份格式 + 原始日志尾部。 */
    fun writeBundle(
        target: File,
        markdown: String,
        json: String,
        journalTail: List<String>
    ) {
        target.parentFile?.mkdirs()
        try {
            ZipOutputStream(FileOutputStream(target).buffered()).use { zip ->
                zip.putNextEntry(ZipEntry("report.md"))
                zip.write(markdown.toByteArray(StandardCharsets.UTF_8))
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("report.json"))
                zip.write(json.toByteArray(StandardCharsets.UTF_8))
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("capture_journal.jsonl"))
                zip.write(journalTail.joinToString("\n", postfix = "\n").toByteArray(StandardCharsets.UTF_8))
                zip.closeEntry()
            }
        } catch (error: IOException) {
            throw IOException("无法写入诊断包", error)
        }
    }

    fun bundleFileName(timestamp: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        "index_record_diagnostics_" +
            DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.US)
                .format(Instant.ofEpochMilli(timestamp).atZone(zone)) + ".zip"

    fun dateLabel(timestamp: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        DATE_FORMAT.format(Instant.ofEpochMilli(timestamp).atZone(zone))
}
