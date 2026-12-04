package com.melonhu.indexrecord.diagnostics

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * 把日志行折成漏斗。纯函数式聚合：同样的输入永远得到同样的输出，
 * 所以可以直接拿手工构造的日志来断言每个数字。
 *
 * 平台归并交给 [platformResolver]：诊断内核不认识 PlatformCatalog，
 * 否则它就无法在没有 Android 资源的环境里被测试和复用。
 */
internal class FunnelAggregator(
    private val platformResolver: (String) -> String = { it },
    private val zone: ZoneId = ZoneId.systemDefault(),
    private val maxFailuresPerPlatform: Int = 5
) {
    private val dayFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.US)
    private val digitRun = Regex("\\d{4,}")
    private val whitespace = Regex("\\s+")

    fun aggregate(entries: List<JournalEntry>): FunnelSnapshot {
        if (entries.isEmpty()) {
            return FunnelSnapshot(0L, 0L, FunnelCounts(), emptyList(), emptyList(), 0)
        }
        val ordered = entries.sortedBy { it.timestamp }
        val accumulators = LinkedHashMap<String, Accumulator>()
        val days = LinkedHashMap<String, DayAccumulator>()
        var since = Long.MAX_VALUE
        var until = 0L

        for (entry in ordered) {
            since = minOf(since, entry.timestamp)
            until = maxOf(until, entry.timestamp)
            val platform = platformOf(entry)
            if (platform.isBlank()) continue
            val accumulator = accumulators.getOrPut(platform) { Accumulator(platform, entry.timestamp) }
            accumulator.accept(entry)
            dayAccumulator(days, entry.timestamp).accept(entry)
        }

        val platforms = accumulators.values
            .map { it.snapshot(maxFailuresPerPlatform) }
            .sortedWith(
                compareByDescending<PlatformFunnel> { it.counts.received + it.counts.hits }
                    .thenBy { it.platform }
            )
        val totals = platforms.fold(FunnelCounts()) { sum, item -> sum + item.counts }
        return FunnelSnapshot(
            since = if (since == Long.MAX_VALUE) 0L else since,
            until = until,
            totals = totals,
            platforms = platforms,
            days = days.entries
                .sortedBy { it.key }
                .map { (date, bucket) ->
                    DayBucket(
                        date = date,
                        received = bucket.received,
                        writtenRecords = bucket.written,
                        failed = bucket.failed
                    )
                },
            journalEntries = ordered.size
        )
    }

    private fun platformOf(entry: JournalEntry): String = when (entry) {
        is JournalEntry.Written -> entry.platform
        else -> platformResolver(entry.hostApp)
    }

    private fun dayAccumulator(days: MutableMap<String, DayAccumulator>, timestamp: Long): DayAccumulator {
        val date = dayFormat.format(Instant.ofEpochMilli(timestamp).atZone(zone))
        return days.getOrPut(date) { DayAccumulator() }
    }

    /** 同一类异常在平台上只会出现一次，计数累加；错误消息先归一化再分组。 */
    private fun normalize(message: String): String =
        digitRun.replace(whitespace.replace(message, " ").trim(), "#").trim()

    private inner class Accumulator(val platform: String, firstSeen: Long) {
        private var counts = FunnelCounts()
        private val hostApps = LinkedHashSet<String>()
        private var firstSeenAt = firstSeen
        private var lastAttemptAt = firstSeen
        private var lastSuccessAt: Long? = null
        private var lastFailureAt: Long? = null
        private var failuresAfterLastSuccess = 0L
        private var latestHostVersion: String? = null
        private var latestVersionAt = 0L
        private var versionAtLastSuccess: String? = null
        private val failures = LinkedHashMap<String, FailureSignature>()

        fun accept(entry: JournalEntry) {
            if (entry.hostApp.isNotBlank()) hostApps.add(entry.hostApp)
            firstSeenAt = minOf(firstSeenAt, entry.timestamp)
            lastAttemptAt = maxOf(lastAttemptAt, entry.timestamp)
            when (entry) {
                is JournalEntry.Received -> {
                    counts = counts.copy(received = counts.received + 1)
                    noteVersion(entry.hostVersion, entry.timestamp)
                }

                is JournalEntry.Written -> {
                    counts = counts.copy(writtenRecords = counts.writtenRecords + entry.records)
                }

                is JournalEntry.Frame -> {
                    val frame = entry.frame
                    counts = counts.copy(
                        hits = counts.hits + frame.hits,
                        enqueued = counts.enqueued + frame.enqueued,
                        rejectedContentType = counts.rejectedContentType + frame.rejectedContentType,
                        rejectedEmptyBody = counts.rejectedEmptyBody + frame.rejectedEmptyBody,
                        enqueueFailures = counts.enqueueFailures + frame.enqueueFailures
                    )
                    noteVersion(frame.hostApp, entry.timestamp)
                }

                is JournalEntry.Capture -> acceptCapture(entry.event)
            }
        }

        private fun acceptCapture(event: CaptureEvent) {
            noteVersion(event.hostVersion, event.timestamp)
            counts = when (event.outcome) {
                CaptureOutcome.PERSISTED -> counts.copy(
                    persistedCaptures = counts.persistedCaptures + 1,
                    parsedRecords = counts.parsedRecords + event.records
                )

                CaptureOutcome.PARTIAL -> counts.copy(
                    partialCaptures = counts.partialCaptures + 1,
                    parsedRecords = counts.parsedRecords + event.records
                )

                CaptureOutcome.EMPTY -> counts.copy(emptyCaptures = counts.emptyCaptures + 1)
                CaptureOutcome.FAILED -> counts.copy(failedCaptures = counts.failedCaptures + 1)
                CaptureOutcome.IGNORED -> counts.copy(ignoredCaptures = counts.ignoredCaptures + 1)
            }

            // 只有「真的写进去了记录」才算成功；空结果和失败都不推进这个水位。
            if (event.outcome == CaptureOutcome.PERSISTED ||
                (event.outcome == CaptureOutcome.PARTIAL && event.records > 0)
            ) {
                if (lastSuccessAt == null || event.timestamp >= lastSuccessAt!!) {
                    lastSuccessAt = event.timestamp
                    versionAtLastSuccess = event.hostVersion.ifBlank { versionAtLastSuccess }
                }
            }

            if (event.outcome == CaptureOutcome.FAILED) {
                lastFailureAt = maxOf(lastFailureAt ?: 0L, event.timestamp)
                failuresAfterLastSuccess++
                recordFailure(event)
            } else if (event.outcome == CaptureOutcome.PARTIAL) {
                recordFailure(event)
            }
        }

        /**
         * 归一化之前再脱敏一次。日志行的编码阶段已经脱敏过，
         * 但聚合器可能被直接喂入事件（测试、将来的内存态调用），
         * 而报告是要发出去的 —— 隐私边界必须落在报告这一侧。
         */
        private fun recordFailure(event: CaptureEvent) {
            val note = event.notes.firstOrNull()
            val stage = note?.stage?.ifBlank { null } ?: "capture.${event.outcome.wireValue}"
            val message = note?.message
            val detail = when {
                !message.isNullOrBlank() -> DiagnosticsRedaction.message(message)
                event.sampleUrl.isNotBlank() -> DiagnosticsRedaction.url(event.sampleUrl)
                else -> event.outcome.label
            }
            val normalized = normalize(detail)
            val key = "$stage|$normalized"
            val previous = failures[key]
            failures[key] = FailureSignature(stage, normalized, (previous?.count ?: 0L) + 1)
        }

        private fun noteVersion(version: String, timestamp: Long = Long.MAX_VALUE) {
            if (version.isBlank()) return
            if (latestHostVersion == null || timestamp >= latestVersionAt) {
                latestHostVersion = version
                latestVersionAt = maxOf(latestVersionAt, timestamp)
            }
        }

        fun snapshot(maxFailures: Int): PlatformFunnel = PlatformFunnel(
            platform = platform,
            hostApps = hostApps.toSet(),
            counts = counts,
            firstSeenAt = firstSeenAt,
            lastAttemptAt = lastAttemptAt,
            lastSuccessAt = lastSuccessAt,
            lastFailureAt = lastFailureAt,
            failuresAfterLastSuccess = failuresAfterLastSuccess,
            latestHostVersion = latestHostVersion,
            versionAtLastSuccess = versionAtLastSuccess,
            failures = failures.values
                .sortedWith(compareByDescending<FailureSignature> { it.count }.thenBy { it.stage })
                .take(maxFailures)
        )
    }

    private class DayAccumulator {
        var received = 0L
        var written = 0L
        var failed = 0L

        fun accept(entry: JournalEntry) {
            when (entry) {
                is JournalEntry.Received -> received++
                is JournalEntry.Written -> written += entry.records
                is JournalEntry.Capture -> if (entry.event.outcome == CaptureOutcome.FAILED) failed++
                is JournalEntry.Frame -> Unit
            }
        }
    }
}
