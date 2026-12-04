package com.melonhu.indexrecord.logic.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

class MarkdownExportTest {
    private val zone = ZoneId.of("Asia/Shanghai")

    @Test
    fun frontMatterContainsStableFields() {
        val markdown = MarkdownExport.render(testRecord(), zone)
        assertTrue(markdown.startsWith("---\n"))
        assertTrue(markdown.contains("\nplatform: \"zhihu\"\n"))
        assertTrue(markdown.contains("\nrecord_type: \"answer\"\n"))
        assertTrue(markdown.contains("\nrecord_id: \"answer-100\"\n"))
        assertTrue(markdown.contains("\nauthor: \"张三\"\n"))
        assertTrue(markdown.contains("\ncontent_format: \"markdown\"\n"))
        assertTrue(markdown.contains("\nurl: \"https://www.zhihu.com/answer/100\"\n"))
        // front-matter 必须以第二个 --- 闭合，否则 Obsidian 会把整篇当正文
        assertEquals(2, markdown.lines().count { it == "---" })
    }

    @Test
    fun titleWithYamlSignificantCharactersIsEscaped() {
        val record = testRecord(title = "标题: \"引号\"\n第二行")
        val markdown = MarkdownExport.render(record, zone)
        assertTrue(markdown.contains("title: \"标题: \\\"引号\\\"\\n第二行\"\n"))
        // H1 必须是单行，否则 markdown 结构被打断
        assertTrue(markdown.contains("# 标题: \"引号\" 第二行\n"))
    }

    @Test
    fun emptyTitleFallsBackToRecordType() {
        val markdown = MarkdownExport.render(testRecord(title = ""), zone)
        assertTrue(markdown.contains("title: \"answer\"\n"))
        assertFalse(markdown.contains("# \n"))
    }

    @Test
    fun htmlBodyIsConvertedToMarkdown() {
        val record = testRecord(
            content = "<p>第一段</p><p>第二段<strong>加粗</strong></p>",
            contentFormat = RecordBodyFormats.HTML
        )
        val markdown = MarkdownExport.render(record, zone)
        assertTrue(markdown.contains("第一段"))
        assertTrue(markdown.contains("**加粗**"))
        assertFalse(markdown.contains("<p>"))
    }

    @Test
    fun unknownFormatFallsBackToPlainTextInsteadOfThrowing() {
        val record = testRecord(content = "原文保留", contentFormat = "legacy_unknown")
        val markdown = MarkdownExport.render(record, zone)
        assertTrue(markdown.contains("原文保留"))
    }

    @Test
    fun fileNameIsStableAndFreeOfIllegalCharacters() {
        val record = testRecord(title = "a/b:c*d?e\"f<g>h|i\u0007")
        val name = MarkdownExport.fileName(record, zone)
        assertTrue(name.endsWith(".md"))
        for (illegal in listOf('/', '\\', ':', '*', '?', '"', '<', '>', '|')) {
            assertFalse("文件名不应包含 $illegal: $name", name.contains(illegal))
        }
        assertEquals(name, MarkdownExport.fileName(record, zone))
    }

    @Test
    fun fileNameIsStableAcrossRecapturesButDiffersByIdentity() {
        val first = testRecord(captureTime = 1_700_000_100_000)
        val recaptured = testRecord(captureTime = 1_800_000_100_000)
        // 同一内容隔天再被读到，不应该产生第二个文件
        assertEquals(MarkdownExport.fileName(first, zone), MarkdownExport.fileName(recaptured, zone))

        val other = testRecord(platformId = "answer-200")
        assertNotEquals(MarkdownExport.fileName(first, zone), MarkdownExport.fileName(other, zone))
    }

    @Test
    fun fileNameTruncatesWithoutSplittingSurrogatePairs() {
        val title = "😀".repeat(80)
        val name = MarkdownExport.fileName(testRecord(title = title), zone)
        val slug = name.substringAfter("_zhihu_").substringBefore("__")
        assertTrue(slug.length <= 48)
        assertFalse("截断不能以孤立高位代理结尾", Character.isHighSurrogate(slug.last()))
        assertEquals(24, slug.codePointCount(0, slug.length))
    }

    @Test
    fun fileNameAvoidsWindowsReservedNames() {
        val name = MarkdownExport.fileName(testRecord(title = "CON"), zone)
        val slug = name.substringAfter("_zhihu_").substringBefore("__")
        assertEquals("_CON", slug)
    }

    @Test
    fun fingerprintIgnoresCaptureTimeButTracksContent() {
        val base = testRecord(content = "版本A")
        val recaptured = base.copy(captureTime = base.captureTime + 60_000, id = 99)
        val edited = base.copy(content = "版本B")

        assertEquals(MarkdownExport.contentFingerprint(base), MarkdownExport.contentFingerprint(recaptured))
        assertNotEquals(MarkdownExport.contentFingerprint(base), MarkdownExport.contentFingerprint(edited))
    }

    @Test
    fun sourceLinkIsRenderedAsTrailingReference() {
        val markdown = MarkdownExport.render(testRecord(), zone)
        assertTrue(markdown.trimEnd().endsWith("> 原文：<https://www.zhihu.com/answer/100>"))
    }

    @Test
    fun missingUrlOmitsTheReferenceLine() {
        val markdown = MarkdownExport.render(testRecord(sourceUrl = ""), zone)
        assertFalse(markdown.contains("> 原文："))
    }
}
