package com.melonhu.indexrecord.diagnostics

/**
 * 采集漏斗的五个阶段。前两段由 hook 进程统计（它才知道「有没有命中 URL」），
 * 后三段由应用进程统计（它才知道「有没有解析成功、写了几条」）。
 */
internal enum class CaptureStage(val wireValue: String, val label: String) {
    HIT("hit", "命中"),
    ENQUEUED("enq", "入队"),
    RECEIVED("recv", "接收"),
    PARSED("parse", "解析"),
    PERSISTED("write", "入库")
}

/**
 * 一次抓取的解析结局。空结果与失败必须分开：
 * 空结果是「解析器认得这个 URL，但里面没有可存的条目」，通常意味着平台改了字段；
 * 失败是「解析过程抛错」，通常是平台改了结构。
 */
internal enum class CaptureOutcome(val wireValue: String, val label: String) {
    PERSISTED("ok", "有记录"),
    EMPTY("empty", "空结果"),
    PARTIAL("partial", "部分成功"),
    FAILED("fail", "失败"),
    IGNORED("skip", "已跳过");

    companion object {
        fun fromWire(value: String?): CaptureOutcome? =
            entries.firstOrNull { it.wireValue == value }
    }
}

/** 解析诊断的位置与原因。永远不含 payload 副本。 */
internal data class DiagnosticNote(val stage: String, val message: String)

/**
 * 一次解析事件。[sampleUrl] 在写日志时就已经脱敏，
 * 磁盘上不留原始链接，导出时也就不需要再脱敏一遍。
 */
internal data class CaptureEvent(
    val timestamp: Long,
    val hostApp: String,
    val hostVersion: String,
    val outcome: CaptureOutcome,
    val records: Int,
    val notes: List<DiagnosticNote> = emptyList(),
    val sampleUrl: String = ""
)

/**
 * hook 进程的增量计数。命中与入队的差值说明「抓到了但被过滤或写盘失败」，
 * 这段差值在应用侧完全不可见，必须由 hook 自己汇报。
 */
internal data class HookFrame(
    val timestamp: Long,
    val hostApp: String,
    val hits: Long = 0,
    val enqueued: Long = 0,
    val rejectedContentType: Long = 0,
    val rejectedEmptyBody: Long = 0,
    val enqueueFailures: Long = 0
) {
    val isEmpty: Boolean
        get() = hits == 0L && enqueued == 0L && rejectedContentType == 0L &&
            rejectedEmptyBody == 0L && enqueueFailures == 0L

    operator fun plus(other: HookFrame): HookFrame = HookFrame(
        timestamp = maxOf(timestamp, other.timestamp),
        hostApp = hostApp,
        hits = hits + other.hits,
        enqueued = enqueued + other.enqueued,
        rejectedContentType = rejectedContentType + other.rejectedContentType,
        rejectedEmptyBody = rejectedEmptyBody + other.rejectedEmptyBody,
        enqueueFailures = enqueueFailures + other.enqueueFailures
    )
}

/** 日志行。三类事件的落盘格式不同，但都以单行 JSON 保存，追加即可。 */
internal sealed class JournalEntry {
    abstract val timestamp: Long
    abstract val hostApp: String

    data class Received(
        override val timestamp: Long,
        override val hostApp: String,
        val hostVersion: String
    ) : JournalEntry()

    data class Capture(val event: CaptureEvent) : JournalEntry() {
        override val timestamp: Long get() = event.timestamp
        override val hostApp: String get() = event.hostApp
    }

    data class Frame(val frame: HookFrame) : JournalEntry() {
        override val timestamp: Long get() = frame.timestamp
        override val hostApp: String get() = frame.hostApp
    }

    /** 写入数据库的记录数，按平台汇总后单独记一行，避免每条记录写一次日志。 */
    data class Written(
        override val timestamp: Long,
        override val hostApp: String,
        val platform: String,
        val records: Int
    ) : JournalEntry()
}

/** 漏斗各阶段的累计值。所有字段都是单调累加的计数，没有比率。 */
internal data class FunnelCounts(
    val hits: Long = 0,
    val enqueued: Long = 0,
    val rejectedContentType: Long = 0,
    val rejectedEmptyBody: Long = 0,
    val enqueueFailures: Long = 0,
    val received: Long = 0,
    val persistedCaptures: Long = 0,
    val emptyCaptures: Long = 0,
    val partialCaptures: Long = 0,
    val failedCaptures: Long = 0,
    val ignoredCaptures: Long = 0,
    val parsedRecords: Long = 0,
    val writtenRecords: Long = 0
) {
    /** 命中却没入队：被内容类型过滤、空 body 或写盘失败。 */
    val lostAtHook: Long get() = (hits - enqueued).coerceAtLeast(0L)

    /** 入队却没进解析：传输失败或事件还没回传，通常说明同步链路有问题。 */
    val lostInTransit: Long get() = (enqueued - received).coerceAtLeast(0L)

    /** 接收到却没有任何结局：解析还没轮到它，属于正常积压。 */
    val backlog: Long
        get() = (received - persistedCaptures - emptyCaptures - partialCaptures -
            failedCaptures - ignoredCaptures).coerceAtLeast(0L)

    operator fun plus(other: FunnelCounts): FunnelCounts = FunnelCounts(
        hits = hits + other.hits,
        enqueued = enqueued + other.enqueued,
        rejectedContentType = rejectedContentType + other.rejectedContentType,
        rejectedEmptyBody = rejectedEmptyBody + other.rejectedEmptyBody,
        enqueueFailures = enqueueFailures + other.enqueueFailures,
        received = received + other.received,
        persistedCaptures = persistedCaptures + other.persistedCaptures,
        emptyCaptures = emptyCaptures + other.emptyCaptures,
        partialCaptures = partialCaptures + other.partialCaptures,
        failedCaptures = failedCaptures + other.failedCaptures,
        ignoredCaptures = ignoredCaptures + other.ignoredCaptures,
        parsedRecords = parsedRecords + other.parsedRecords,
        writtenRecords = writtenRecords + other.writtenRecords
    )
}

/** 同一类失败只保留一条，计数聚合，避免报告被同一错误刷满。 */
internal data class FailureSignature(val stage: String, val message: String, val count: Long)

internal data class PlatformFunnel(
    val platform: String,
    val hostApps: Set<String>,
    val counts: FunnelCounts,
    val firstSeenAt: Long,
    val lastAttemptAt: Long,
    val lastSuccessAt: Long?,
    val lastFailureAt: Long?,
    val failuresAfterLastSuccess: Long,
    val latestHostVersion: String?,
    val versionAtLastSuccess: String?,
    val failures: List<FailureSignature>
)

internal data class DayBucket(
    val date: String,
    val received: Long,
    val writtenRecords: Long,
    val failed: Long
)

internal data class FunnelSnapshot(
    val since: Long,
    val until: Long,
    val totals: FunnelCounts,
    val platforms: List<PlatformFunnel>,
    val days: List<DayBucket>,
    val journalEntries: Int
) {
    fun forPlatform(platform: String): PlatformFunnel? =
        platforms.firstOrNull { it.platform == platform }
}
