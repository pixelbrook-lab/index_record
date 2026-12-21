package com.melonhu.indexrecord.search

import androidx.compose.ui.text.buildAnnotatedString
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.markdown.MarkdownContentFormat
import com.melonhu.indexrecord.markdown.contentToMdAst
import com.melonhu.indexrecord.markdown.toPlainText
import com.melonhu.indexrecord.ui.search.highlightedText
import org.junit.Assert.*
import org.junit.Test

class SearchTextAnchorTest {
    private val anchor = SearchTextAnchor(1, RecordIdentity.of("zhihu", "zhihu_answer_1"),
        listOf("机器人"), "目标段落中出现了机器人，随后又走了。", false)

    @Test fun disambiguatesRepeatedWordsUsingTheExcerptAndPointsToRealUtf16Offset() {
        val text = "🤖机器人走过。\n" + "很长的一段正文。".repeat(200) + "目标段落中出现了  机器人，随后又走了。"
        val match = anchor.match(text)!!
        assertEquals(text.lastIndexOf("机器人"), match.focus)
        assertEquals(2, match.ranges.size)
        assertTrue(match.score > anchor.match("机器人走过。")!!.score)
        assertNull(anchor.match("这是另一段文字"))
    }

    @Test fun actualRenderedHtmlMarkdownAndPlainTextUseEquivalentAnchors() {
        val documents = listOf(
            "<p>目标段落中出现了<strong>机器人</strong>，随后又走了。</p>" to MarkdownContentFormat.HTML,
            "目标段落中出现了**机器人**，随后又走了。" to MarkdownContentFormat.MARKDOWN,
            "目标段落中出现了机器人，随后又走了。" to MarkdownContentFormat.PLAIN_TEXT
        )
        for ((source, format) in documents) {
            val text = contentToMdAst(source, format).toPlainText()
            assertEquals(text.indexOf("机器人"), anchor.match(text)!!.focus)
        }
    }

    @Test fun highlightedLinksKeepAnnotationsAndOverlappingTermsCollapse() {
        val source = buildAnnotatedString {
            append("A Robot and 中文示例")
            addStringAnnotation("URL", "https://example.org", 2, 7)
        }
        val ranges = searchHighlightRanges(source.text, listOf("Robot", "bot", "中文", "文示", ""))
        val marked = highlightedText(source, ranges)
        assertEquals(listOf(2..6, 12..14), ranges)
        assertEquals(source.text, marked.text)
        assertEquals("https://example.org", marked.getStringAnnotations("URL", 4, 4).single().item)
        assertEquals(2, marked.spanStyles.size)
    }

    @Test fun semanticHitUsesVerbatimPassageAndDoesNotInventOffsetsInADifferentRevision() {
        val row = UniversalRecord(platform = "zhihu", platformId = "zhihu_answer_1")
        val item = SearchResultItem(row, .8, setOf(SearchMatchSource.TEXT_SEMANTIC),
            textSemanticSnippet = "…在南京长江大桥上远眺江面，过往船只缓缓前行。…")
        val pointer = item.detailAnchor(9, listOf("风景"))!!
        val text = "之前的风景不一样。\n在南京长江大桥上远眺江面，过往船只缓缓前行。"
        val result = pointer.match(text)!!
        assertEquals(text.indexOf("在南京"), result.focus)
        assertEquals("在南京长江大桥上远眺江面，过往船只缓缓前行。", text.substring(result.ranges.single()))
        assertNull(pointer.match("在这里看风景。"))
        assertNull(item.copy(sources = setOf(SearchMatchSource.OCR_EXACT)).detailAnchor(10, listOf("风景")))
        assertNull(item.copy(sources = setOf(SearchMatchSource.IMAGE_VISUAL)).detailAnchor(11, listOf("风景")))
    }

    @Test fun selectingTheSemanticSnippetOverridesTheDefaultExactHit() {
        val hit = SearchResultItem(UniversalRecord(platform = "zhihu", platformId = "zhihu_answer_1"),
            .7, setOf(SearchMatchSource.TEXT_EXACT, SearchMatchSource.TEXT_SEMANTIC),
            textExactSnippet = "正文甲", textSemanticSnippet = "正文乙")
        assertEquals("正文甲", hit.detailAnchor(12, listOf("正文"))!!.excerpt)
        assertEquals("正文乙", hit.copy(sources = setOf(SearchMatchSource.TEXT_SEMANTIC))
            .detailAnchor(12, listOf("正文"))!!.excerpt)
    }
}
