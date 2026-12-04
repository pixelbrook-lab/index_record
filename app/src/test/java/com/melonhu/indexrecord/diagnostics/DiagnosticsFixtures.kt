package com.melonhu.indexrecord.diagnostics

import java.time.ZoneId

/** 诊断测试的公共夹具：所有时间都锚在同一个常量上，断言就不会随机器时钟漂移。 */
internal object DiagnosticsFixtures {

    // 2025-11-13 10:13:20 +08:00，刻意避开本地午夜，免得按天分桶的断言在边界上抖动。
    const val BASE_TIME = 1_763_000_000_000L
    const val MINUTE = 60_000L
    const val HOUR = 60 * MINUTE
    const val DAY = 24 * HOUR

    val ZONE: ZoneId = ZoneId.of("Asia/Shanghai")

    const val ZHIHU = "com.zhihu.android"
    const val ZHIHU_PLUS = "com.github.zly2006.zhplus"
    const val DOUBAN = "com.douban.frodo"

    fun received(
        timestamp: Long = BASE_TIME,
        hostApp: String = ZHIHU,
        hostVersion: String = "10.5.2"
    ): JournalEntry = JournalEntry.Received(timestamp, hostApp, hostVersion)

    fun frame(
        timestamp: Long = BASE_TIME,
        hostApp: String = ZHIHU,
        hits: Long = 10,
        enqueued: Long = 9,
        rejectedContentType: Long = 1,
        rejectedEmptyBody: Long = 0,
        enqueueFailures: Long = 0
    ): JournalEntry = JournalEntry.Frame(
        HookFrame(
            timestamp = timestamp,
            hostApp = hostApp,
            hits = hits,
            enqueued = enqueued,
            rejectedContentType = rejectedContentType,
            rejectedEmptyBody = rejectedEmptyBody,
            enqueueFailures = enqueueFailures
        )
    )

    fun capture(
        timestamp: Long = BASE_TIME,
        hostApp: String = ZHIHU,
        hostVersion: String = "10.5.2",
        outcome: CaptureOutcome = CaptureOutcome.PERSISTED,
        records: Int = 3,
        notes: List<DiagnosticNote> = emptyList(),
        sampleUrl: String = "https://www.zhihu.com/question/123456/answer/987654321?utm_source=feed"
    ): JournalEntry = JournalEntry.Capture(
        CaptureEvent(
            timestamp = timestamp,
            hostApp = hostApp,
            hostVersion = hostVersion,
            outcome = outcome,
            records = records,
            notes = notes,
            sampleUrl = sampleUrl
        )
    )

    fun written(
        timestamp: Long = BASE_TIME,
        platform: String = "zhihu",
        records: Int = 3
    ): JournalEntry = JournalEntry.Written(timestamp, "", platform, records)

    fun aggregate(entries: List<JournalEntry>): FunnelSnapshot =
        FunnelAggregator(
            platformResolver = { hostApp ->
                when (hostApp) {
                    ZHIHU, ZHIHU_PLUS -> "zhihu"
                    DOUBAN -> "douban"
                    else -> hostApp
                }
            },
            zone = ZONE
        ).aggregate(entries)
}
