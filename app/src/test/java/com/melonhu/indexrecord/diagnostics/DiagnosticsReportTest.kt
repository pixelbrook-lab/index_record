package com.melonhu.indexrecord.diagnostics

import com.melonhu.indexrecord.diagnostics.DiagnosticsFixtures.BASE_TIME
import com.melonhu.indexrecord.diagnostics.DiagnosticsFixtures.DAY
import com.melonhu.indexrecord.diagnostics.DiagnosticsFixtures.HOUR
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipFile

class DiagnosticsReportTest {

    private val now = BASE_TIME + 10 * DAY

    private fun snapshot(): FunnelSnapshot = DiagnosticsFixtures.aggregate(
        listOf(
            DiagnosticsFixtures.frame(timestamp = now - 2 * HOUR, hits = 30, enqueued = 28, rejectedContentType = 2),
            DiagnosticsFixtures.received(timestamp = now - 2 * HOUR),
            DiagnosticsFixtures.received(timestamp = now - HOUR),
            DiagnosticsFixtures.capture(
                timestamp = now - 2 * HOUR,
                outcome = CaptureOutcome.PERSISTED,
                records = 4,
                sampleUrl = "https://www.zhihu.com/question/123456/answer/987654?token=supersecret"
            ),
            DiagnosticsFixtures.capture(
                timestamp = now - HOUR,
                outcome = CaptureOutcome.FAILED,
                records = 0,
                notes = listOf(
                    DiagnosticNote(
                        "capture.answer",
                        "java.lang.IllegalStateException at https://www.zhihu.com/api/v4/answers/123456789?uid=555"
                    )
                )
            ),
            DiagnosticsFixtures.written(timestamp = now - 2 * HOUR, records = 4)
        )
    )

    private val environment = DiagnosticsEnvironment(
        appVersion = "0.10.0",
        androidRelease = "14",
        deviceModel = "Test Device",
        generatedAt = now
    )

    @Test
    fun markdownCarriesFunnelAndPlatformSections() {
        val markdown = DiagnosticsReport.renderMarkdown(
            snapshot(),
            mapOf("zhihu" to PlatformHealth.FAILING),
            environment,
            zone = DiagnosticsFixtures.ZONE
        )
        assertTrue("overview section", markdown.contains("## 一、总览"))
        assertTrue("hit row", markdown.contains("| 命中目标请求 | 30 |"))
        assertTrue("written row", markdown.contains("| 实际写入记录 | 4 条 |"))
        assertTrue("platform name", markdown.contains("zhihu"))
        assertTrue("state label", markdown.contains("连续失败"))
        assertTrue("failure stage", markdown.contains("capture.answer"))
    }

    @Test
    fun markdownNeverLeaksQueryStringsOrIdentifiers() {
        val markdown = DiagnosticsReport.renderMarkdown(
            snapshot(),
            mapOf("zhihu" to PlatformHealth.FAILING),
            environment,
            zone = DiagnosticsFixtures.ZONE
        )
        assertFalse(markdown.contains("supersecret"))
        assertFalse(markdown.contains("uid=555"))
        assertFalse(markdown.contains("987654"))
        assertFalse(markdown.contains("123456789"))
        assertFalse(markdown.contains("zhihu.com/api/v4/answers/123"))
    }

    @Test
    fun markdownExplainsHowToReadIt() {
        val markdown = DiagnosticsReport.renderMarkdown(
            snapshot(),
            mapOf("zhihu" to PlatformHealth.OK),
            environment,
            zone = DiagnosticsFixtures.ZONE
        )
        assertTrue(markdown.contains("怎么读这份报告"))
        assertTrue(markdown.contains("命中→入队"))
    }

    @Test
    fun jsonIsMachineReadable() {
        val json = DiagnosticsReport.renderJson(
            snapshot(),
            mapOf("zhihu" to PlatformHealth.FAILING),
            environment
        )
        val root = com.google.gson.JsonParser.parseString(json).asJsonObject
        assertEquals("index_record_diagnostics", root.get("format").asString)
        assertEquals(1, root.get("version").asInt)
        val platform = root.getAsJsonArray("platforms").first().asJsonObject
        assertEquals("zhihu", platform.get("platform").asString)
        assertEquals("FAILING", platform.get("state").asString)
        assertEquals(30L, platform.getAsJsonObject("counts").get("hits").asLong)
    }

    @Test
    fun bundleContainsReportAndJournalTail() {
        val dir = Files.createTempDirectory("diag-bundle").toFile()
        val target = File(dir, DiagnosticsReport.bundleFileName(now, DiagnosticsFixtures.ZONE))
        DiagnosticsReport.writeBundle(
            target = target,
            markdown = "# report",
            json = "{\"format\":\"index_record_diagnostics\"}",
            journalTail = listOf("{\"v\":1}", "{\"v\":1}")
        )
        assertTrue(target.isFile)
        assertTrue(target.name.startsWith("index_record_diagnostics_"))
        assertTrue(target.name.endsWith(".zip"))
        ZipFile(target).use { zip ->
            val names = zip.entries().toList().map { it.name }.sorted()
            assertEquals(listOf("capture_journal.jsonl", "report.json", "report.md"), names)
        }
    }

    @Test
    fun stateLabelsAreDistinct() {
        val labels = PlatformHealth.entries.map { DiagnosticsReport.stateLabel(it) }
        assertEquals(labels.size, labels.toSet().size)
    }
}
