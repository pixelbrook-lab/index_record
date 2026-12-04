package com.melonhu.indexrecord.logic.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.ZoneId
import java.util.zip.ZipFile

class MarkdownZipExporterTest {
    private val zone = ZoneId.of("Asia/Shanghai")

    private fun zipFile(): File = File(Files.createTempDirectory("md-zip").toFile(), "markdown.zip")

    private fun readZipEntries(file: File): Map<String, String> {
        val entries = linkedMapOf<String, String>()
        ZipFile(file).use { zip ->
            for (entry in zip.entries()) {
                entries[entry.name] = zip.getInputStream(entry).use { String(it.readBytes(), Charsets.UTF_8) }
            }
        }
        return entries
    }

    @Test
    fun exportsRecordsGroupedByPlatformInsideSingleReadTransaction() {
        val source = FakeExportSource()
        source.records += testRecord(
            id = 1,
            platform = "zhihu",
            platformId = "a-1",
            title = "知乎测试",
            content = "<p>HTML 正文</p>",
            contentFormat = RecordBodyFormats.HTML
        )
        source.records += testRecord(
            id = 2,
            platform = "douban",
            recordType = "note",
            platformId = "n-2",
            title = "豆瓣日记",
            content = "Markdown 正文",
            contentFormat = RecordBodyFormats.MARKDOWN
        )

        val out = zipFile()
        val result = out.outputStream().use { MarkdownZipExporter(source, zone).export(it) }

        assertEquals(2, result.totalRecords)
        assertEquals(2, result.written)
        assertEquals(0, result.failed)
        assertEquals(1, source.readTxCalls)
        assertFalse(source.sawOutsideTx)

        val entries = readZipEntries(out)
        assertEquals(2, entries.size)
        val zhihuEntry = entries.entries.single { it.key.startsWith("zhihu/") && it.key.endsWith(".md") }
        val doubanEntry = entries.entries.single { it.key.startsWith("douban/") && it.key.endsWith(".md") }
        assertTrue(zhihuEntry.value.contains("HTML 正文"))
        assertFalse(zhihuEntry.value.contains("<p>"))
        assertTrue(doubanEntry.value.contains("Markdown 正文"))
    }

    @Test
    fun disambiguatesDuplicateEntryNamesInsteadOfFailingZip() {
        val source = FakeExportSource()
        source.records += testRecord(id = 1, platformId = "dup-1", title = "同身份记录")
        source.records += testRecord(id = 2, platformId = "dup-1", title = "同身份记录")

        val out = zipFile()
        val result = out.outputStream().use { MarkdownZipExporter(source, zone).export(it) }

        assertEquals(2, result.totalRecords)
        assertEquals(2, result.written)
        assertEquals(0, result.failed)

        val entries = readZipEntries(out)
        assertEquals(2, entries.size)
        assertTrue(entries.keys.any { it.endsWith("_2.md") })
    }

    @Test
    fun emptyDatabaseProducesValidEmptyZip() {
        val source = FakeExportSource()
        val out = zipFile()
        val result = out.outputStream().use { MarkdownZipExporter(source, zone).export(it) }

        assertEquals(0, result.totalRecords)
        assertEquals(0, result.written)
        assertEquals(0, result.failed)
        assertTrue(readZipEntries(out).isEmpty())
    }

    @Test
    fun reportsProgressAndParallelBatchRenderingPreservesAllRecords() {
        val source = FakeExportSource()
        repeat(300) { idx ->
            source.records += testRecord(
                id = idx.toLong() + 1,
                platform = if (idx % 2 == 0) "zhihu" else "douban",
                platformId = "id-$idx",
                title = "标题 $idx",
                content = "<p>第 $idx 篇 <strong>HTML</strong> 内容</p><ul><li>一</li><li>二</li></ul>",
                contentFormat = RecordBodyFormats.HTML
            )
        }
        val progressEvents = mutableListOf<Pair<Int, Int>>()
        val out = zipFile()
        val result = out.outputStream().use { stream ->
            MarkdownZipExporter(source, zone).export(stream) { processed, total ->
                progressEvents += processed to total
            }
        }

        assertEquals(300, result.totalRecords)
        assertEquals(300, result.written)
        assertEquals(0, result.failed)
        assertEquals(300, readZipEntries(out).size)
        assertTrue(progressEvents.isNotEmpty())
        assertEquals(0 to 300, progressEvents.first())
        assertEquals(300 to 300, progressEvents.last())
    }
}
