package com.melonhu.indexrecord.logic.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.ZoneId

class MarkdownVaultExporterTest {
    private val zone = ZoneId.of("Asia/Shanghai")

    private fun tempDir(): File = Files.createTempDirectory("vault").toFile()

    private fun export(source: ExportSource, directory: File, removeStale: Boolean = false): VaultExportResult =
        MarkdownVaultExporter(source, zone, removeStale).export(directory)

    private fun markdownFiles(directory: File): List<File> =
        directory.listFiles { file -> file.isFile && file.name.endsWith(".md") }?.sortedBy { it.name } ?: emptyList()

    @Test
    fun firstExportWritesEveryRecord() {
        val source = FakeExportSource()
        repeat(3) { index ->
            source.records += testRecord(id = index.toLong() + 1, platformId = "answer-$index", title = "标题$index")
        }
        val directory = tempDir()

        val result = export(source, directory)

        assertEquals(3, result.totalRecords)
        assertEquals(3, result.written)
        assertEquals(0, result.unchanged)
        assertEquals(3, markdownFiles(directory).size)
    }

    @Test
    fun secondExportWritesNothingWhenContentIsUnchanged() {
        val source = FakeExportSource()
        source.records += testRecord()
        val directory = tempDir()
        export(source, directory)

        val result = export(source, directory)

        assertEquals(0, result.written)
        assertEquals(1, result.unchanged)
    }

    @Test
    fun onlyChangedRecordIsRewritten() {
        val source = FakeExportSource()
        source.records += testRecord(id = 1, platformId = "a-1", title = "甲")
        source.records += testRecord(id = 2, platformId = "a-2", title = "乙")
        val directory = tempDir()
        export(source, directory)

        source.records[1] = source.records[1].copy(content = "乙的新正文")
        val result = export(source, directory)

        assertEquals(1, result.written)
        assertEquals(1, result.unchanged)
    }

    @Test
    fun recaptureWithSameContentDoesNotRewrite() {
        val source = FakeExportSource()
        source.records += testRecord()
        val directory = tempDir()
        export(source, directory)

        source.records[0] = source.records[0].copy(id = 7, captureTime = source.records[0].captureTime + 86_400_000)
        val result = export(source, directory)

        assertEquals(0, result.written)
    }

    @Test
    fun renamedTitleRemovesStaleFile() {
        val source = FakeExportSource()
        source.records += testRecord(title = "旧标题")
        val directory = tempDir()
        export(source, directory)
        assertEquals(1, markdownFiles(directory).size)

        source.records[0] = source.records[0].copy(title = "新标题")
        export(source, directory)

        val files = markdownFiles(directory)
        assertEquals(1, files.size)
        assertTrue(files.single().name.contains("新标题"))
    }

    @Test
    fun staleFilesAreKeptByDefaultAndRemovedOnDemand() {
        val source = FakeExportSource()
        source.records += testRecord(id = 1, platformId = "a-1", title = "甲")
        source.records += testRecord(id = 2, platformId = "a-2", title = "乙")
        val directory = tempDir()
        export(source, directory)
        assertEquals(2, markdownFiles(directory).size)

        source.records.removeAt(1)
        export(source, directory)
        assertEquals("默认不删除，避免误删用户手工整理过的文件", 2, markdownFiles(directory).size)

        val result = export(source, directory, removeStale = true)
        assertEquals(1, result.removedStale)
        assertEquals(1, markdownFiles(directory).size)
    }

    @Test
    fun indexFileSurvivesAndIsNotCountedAsNote() {
        val source = FakeExportSource()
        source.records += testRecord()
        val directory = tempDir()
        export(source, directory)

        val index = File(directory, MarkdownVaultExporter.INDEX_FILE_NAME)
        assertTrue(index.isFile)
        assertEquals(1, markdownFiles(directory).size)
        assertTrue(index.readText(Charsets.UTF_8).contains("fingerprint"))
    }

    @Test
    fun corruptedIndexFallsBackToFullExport() {
        val source = FakeExportSource()
        source.records += testRecord()
        val directory = tempDir()
        File(directory, MarkdownVaultExporter.INDEX_FILE_NAME).writeText("{ 这不是 json", Charsets.UTF_8)

        val result = export(source, directory)

        assertEquals(1, result.written)
    }

    @Test
    fun exportCreatesMissingDirectory() {
        val directory = File(tempDir(), "nested/out")
        val source = FakeExportSource()
        source.records += testRecord()

        val result = export(source, directory)

        assertEquals(1, result.written)
        assertTrue(directory.isDirectory)
    }

    @Test
    fun renderBodyHandlesWindowsLineEndings() {
        val source = FakeExportSource()
        source.records += testRecord(content = "第一行\r\n第二行\r第三行")
        val directory = tempDir()

        export(source, directory)

        val text = markdownFiles(directory).single().readText(Charsets.UTF_8)
        assertFalse(text.contains("\r"))
        assertTrue(text.contains("第一行\n第二行\n第三行"))
    }

    @Test
    fun exporterReadsInsideSingleReadTransactionAndSupportsCustomVaultDirectory() {
        val source = FakeExportSource()
        source.records += testRecord(id = 1, platformId = "a-1", title = "第一篇")
        val memoryFiles = linkedMapOf<String, String>()
        val customDir = object : VaultDirectory {
            override val displayPath: String = "saf://custom"
            override fun exists(name: String): Boolean = name in memoryFiles
            override fun readTextOrNull(name: String): String? = memoryFiles[name]
            override fun writeFile(name: String, content: String) {
                memoryFiles[name] = content
            }
            override fun delete(name: String): Boolean = memoryFiles.remove(name) != null
        }

        val first = MarkdownVaultExporter(source, zone).export(customDir)
        assertEquals(1, source.readTxCalls)
        assertFalse(source.sawOutsideTx)
        assertEquals(1, first.written)
        assertTrue(MarkdownVaultExporter.INDEX_FILE_NAME in memoryFiles)

        val second = MarkdownVaultExporter(source, zone).export(customDir)
        assertEquals(2, source.readTxCalls)
        assertEquals(0, second.written)
        assertEquals(1, second.unchanged)
    }
}
