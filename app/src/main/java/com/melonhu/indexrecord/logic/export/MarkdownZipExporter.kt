package com.melonhu.indexrecord.logic.export

import java.io.BufferedOutputStream
import java.io.OutputStream
import java.time.ZoneId
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal data class MarkdownZipExportResult(
    val totalRecords: Int,
    val written: Int,
    val failed: Int
)

/**
 * 将全库记录流式导出为单个 Markdown 压缩包（按平台分目录，每条记录一个 .md）。
 *
 * 性能优化策略：
 * 1. 分批并发渲染：HTML -> Markdown（Jsoup）与 front-matter 拼接分摊到多核，Zip 写入保持单线程无锁顺序写；
 * 2. 快速压缩级别（BEST_SPEED）：在十万级小文件场景下大幅降低手机 CPU 耗时；
 * 3. 有界批次（128 条）控制峰值内存，并实时回调导出进度。
 */
internal class MarkdownZipExporter(
    private val source: ExportSource,
    private val zone: ZoneId = ZoneId.systemDefault()
) {
    private class RenderedEntry(val path: String, val payload: ByteArray)

    fun export(
        outputStream: OutputStream,
        onProgress: (processed: Int, total: Int) -> Unit = { _, _ -> }
    ): MarkdownZipExportResult {
        var totalSeen = 0
        var written = 0
        var failed = 0
        val usedEntries = HashSet<String>()
        val workerCount = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
        val pool = Executors.newFixedThreadPool(workerCount) { runnable ->
            Thread(runnable, "md-zip-render-${THREAD_ID.incrementAndGet()}").apply { isDaemon = true }
        }

        try {
            ZipOutputStream(BufferedOutputStream(outputStream, BUFFER_BYTES)).use { zip ->
                zip.setLevel(Deflater.BEST_SPEED)
                source.readTx {
                    val expectedTotal = source.countRecords().coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                    onProgress(0, expectedTotal)

                    val batch = ArrayList<ExportRecord>(RENDER_BATCH_SIZE)
                    fun flushBatch() {
                        if (batch.isEmpty()) return
                        val rendered = renderBatch(batch, pool, workerCount)
                        for (entry in rendered) {
                            if (entry == null) {
                                failed++
                            } else {
                                val entryName = uniqueEntryName(entry.path, usedEntries)
                                zip.putNextEntry(ZipEntry(entryName))
                                zip.write(entry.payload)
                                zip.closeEntry()
                                written++
                            }
                            totalSeen++
                        }
                        batch.clear()
                        onProgress(totalSeen, maxOf(expectedTotal, totalSeen))
                    }

                    source.forEachRecord { record ->
                        batch.add(record)
                        if (batch.size >= RENDER_BATCH_SIZE) {
                            flushBatch()
                        }
                    }
                    flushBatch()
                    onProgress(totalSeen, maxOf(expectedTotal, totalSeen))
                }
            }
        } finally {
            pool.shutdownNow()
        }

        return MarkdownZipExportResult(
            totalRecords = totalSeen,
            written = written,
            failed = failed
        )
    }

    private fun renderBatch(
        batch: List<ExportRecord>,
        pool: ExecutorService,
        workerCount: Int
    ): Array<RenderedEntry?> {
        val count = batch.size
        val output = arrayOfNulls<RenderedEntry>(count)
        if (count < PARALLEL_THRESHOLD) {
            for (i in 0 until count) {
                output[i] = renderOne(batch[i])
            }
            return output
        }

        val chunkSize = ((count + workerCount - 1) / workerCount).coerceAtLeast(1)
        val tasks = ArrayList<Callable<Unit>>(workerCount)
        var start = 0
        while (start < count) {
            val from = start
            val to = minOf(start + chunkSize, count)
            tasks.add(Callable {
                for (i in from until to) {
                    output[i] = renderOne(batch[i])
                }
            })
            start = to
        }
        val futures = pool.invokeAll(tasks)
        for (future in futures) {
            future.get()
        }
        return output
    }

    private fun renderOne(record: ExportRecord): RenderedEntry? = try {
        val folder = MarkdownExport.slugifyPlatform(record.platform.ifBlank { "unknown" })
        val fileName = MarkdownExport.fileName(record, zone)
        val payload = MarkdownExport.render(record, zone).toByteArray(Charsets.UTF_8)
        RenderedEntry("$folder/$fileName", payload)
    } catch (_: Exception) {
        null
    }

    private fun uniqueEntryName(candidate: String, usedEntries: MutableSet<String>): String {
        if (usedEntries.add(candidate)) return candidate
        val stem = candidate.removeSuffix(".md")
        var suffix = 2
        while (true) {
            val disambiguated = "${stem}_$suffix.md"
            if (usedEntries.add(disambiguated)) return disambiguated
            suffix++
        }
    }

    private companion object {
        const val BUFFER_BYTES = 64 * 1024
        const val RENDER_BATCH_SIZE = 128
        const val PARALLEL_THRESHOLD = 16
        val THREAD_ID = AtomicInteger(0)
    }
}
