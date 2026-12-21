package com.melonhu.indexrecord.share

import com.google.gson.JsonObject
import com.melonhu.indexrecord.data.model.MyObjectBox
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.ZhihuBody
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream

class AnswerSelectionTest {
    @get:Rule val temp = TemporaryFolder()
    private fun answer(id: Int, question: Int = 70, state: String = "body") = UniversalRecord(
        platform = "zhihu", recordType = "answer", platformId = "zhihu_answer_$id",
        parentId = "zhihu_question_$question", title = "同一个标题", content = "正文 $id",
        authorName = "作者 $id", sourceUrl = "https://api.zhihu.com/answers/$id?token=private",
        extraMetadata = """{"question_id":$question,"zhihu_body":"$state","extra":"private"}""",
        captureTime = id.toLong()
    )
    private fun clip(row: UniversalRecord) = AnswerClip.parse(AnswerClip.compress(AnswerClip.bodyFromRecord(row)), false)
    private fun page(url: String, body: String = "<p>来自页面</p>") =
        AnswerClip.parse(AnswerClip.compress(JsonObject().apply {
            addProperty("title", "同一个标题")
            addProperty("body", body)
            addProperty("source", url)
            addProperty("question", "zhihu_question_222")
        }.toString()), true)
    private fun html(article: AnswerClip): String {
        val stream = ByteArrayOutputStream()
        AnswerWeb.write(article, emptyMap(), stream, { null }, { _, _ -> null }, {})
        return stream.toString("UTF-8")
    }

    @Test fun selectionIsOrderedOmitsPrivatePartsAndKeepsMarkdownRunsAndLinks() {
        val original = clip(answer(1).copy(contentFormat = "markdown_math", content = """
            首段内容

            ![示例配图](https://pic1.zhimg.com/hidden.jpg)

            不选的内容

            **重点**和说明
        """.trimIndent()))
        val part = original.selectParts(linkedSetOf(3, 0))
        assertTrue(part.isSelection)
        assertTrue(part.photos.isEmpty())
        assertTrue(part.fileName.contains("节选"))
        val doc = Jsoup.parse(html(part))
        assertTrue(doc.text().contains("节选"))
        assertTrue(doc.text().contains("……"))
        assertTrue(doc.text().indexOf("首段内容") < doc.text().indexOf("重点"))
        assertEquals("重点", doc.select("strong").text())
        assertEquals("https://www.zhihu.com/answer/1", doc.select("footer a").attr("href"))
        assertEquals("作者 1", doc.select(".by b").text())
        assertFalse(doc.text().contains("不选的内容"))
        assertFalse(doc.html().contains("hidden.jpg"))
        assertFalse(doc.html().contains("private"))
        assertEquals(original, original.selectParts(original.blocks.indices.toSet()))
        assertTrue(runCatching { original.selectParts(emptySet()) }.isFailure)
        assertTrue(runCatching { original.selectParts(setOf(4000)) }.isFailure)
        assertTrue(runCatching { part.selectParts(setOf(1)) }.isFailure)
    }

    @Test fun plainTextAndPhotoChoicesAreIndependentAndOnlyTheChosenPhotoIsRequested() {
        val plain = clip(answer(3).copy(content = "甲\n乙\n\n丙"))
        assertEquals(3, plain.blocks.size)
        val text = Jsoup.parse(html(plain.selectParts(setOf(1)))).select("main").text()
        assertTrue(text.contains("乙"))
        assertFalse(text.contains("甲") || text.contains("丙"))
        val mixed = page("https://www.zhihu.com/question/70/answer/12?private=1",
            """<p>甲</p><img src="https://pic1.zhimg.com/keep.jpg"><img src="https://pic1.zhimg.com/remove.jpg">""")
        assertEquals("zhihu_question_70", mixed.question)
        assertEquals("https://pic1.zhimg.com/keep.jpg", mixed.selectParts(setOf(1)).photos.single().url)
    }

    @Test fun rejectsExplicitExcerptsAndTruncationButLabelsOldRowsWithoutGuessingByLength() {
        for (state in listOf("excerpt", "partial")) {
            val incomplete = answer(1, state = state).copy(content = "x".repeat(600))
            assertTrue(runCatching { clip(incomplete) }.isFailure)
            val wire = """{"title":"标题","format":"plain_text","body":"文字","zhihu_body":"$state"}"""
            assertTrue(runCatching { AnswerClip.parseJson(wire, false) }.isFailure)
            assertTrue(runCatching { AnswerClip.parseJson(wire, true) }.isFailure)
        }
        assertTrue(runCatching { AnswerClip.parseJson("""{"body":"文字","is_truncated":true}""", true) }.isFailure)
        val legacy = clip(answer(3).copy(extraMetadata = "{}"))
        assertEquals(ZhihuBody.UNKNOWN, legacy.bodyState)
        assertTrue(legacy.hasUnknownBody)
        assertTrue(html(legacy).contains("正文完整性未知"))
        assertTrue(runCatching { html(legacy.copy(bodyState = ZhihuBody.PARTIAL)) }.isFailure)
    }

    @Test fun canonicalQuestionMustMatchMetadataParentAndSourceAndBeLocalOrOnZhihu() {
        assertNull(answer(1).copy(parentId = "zhihu_question_7").verifiedQuestion())
        assertNull(answer(1).copy(sourceUrl = "https://www.zhihu.com/question/7/answer/1").verifiedQuestion())
        assertNull(answer(1).copy(sourceUrl = "https://www.zhihu.com/question/70/answer/2").verifiedQuestion())
        assertNull(answer(1).copy(parentId = "", extraMetadata = "{}").verifiedQuestion())
        assertEquals("zhihu_question_70", answer(1).copy(parentId = "").verifiedQuestion())
        assertNull(page("https://www.zhihu.com.evil.example/question/70/answer/2").answerId)
        assertNull(page("https://www.zhihu.com/question/70/answer/2/answer/1").question)
        assertNull(page("https://www.zhihu.com/question/70/answer/2/answer/1").answerId)
        assertEquals("12", page("https://www.zhihu.com/appview/v2/answer/12/?private=1").answerId)
        assertNull(page("https://www.zhihu.com/answer/12").question)
        assertNull(answer(1).copy(recordType = "comment").zhihuAnswerId())
    }

    @Test fun bookRejectsDuplicatesCrossQuestionNestedAndUnverifiedItems() {
        val one = clip(answer(1))
        val two = clip(answer(2))
        val other = clip(answer(3, 71))
        val unknown = clip(answer(4).copy(parentId = "", extraMetadata = "{}"))
        val selected = clip(answer(5).copy(content = "片段\n正文")).selectParts(setOf(0))
        val book = bindAnswers(listOf(one, two))
        val invalid = listOf(listOf(one), listOf(one, one), listOf(one, other), listOf(one, unknown),
            listOf(book, two), listOf(one, selected), listOf(one, two.copy(bodyState = ZhihuBody.EXCERPT)),
            listOf(one, two.copy(source = "https://example.org/answer/2")))
        for (rows in invalid) assertTrue(runCatching { bindAnswers(rows) }.isFailure)
        assertTrue(runCatching { book.selectParts(setOf(0)) }.isFailure)
    }

    @Test fun objectBoxChooserExcludesCommentsOtherQuestionsSummaryCardsAndStaleRows() {
        MyObjectBox.builder().directory(temp.newFolder()).build().use { store ->
            val box = store.boxFor(UniversalRecord::class.java)
            val base = answer(1)
            val legacy = answer(2).copy(parentId = "")
            val summary = answer(3, state = "excerpt")
            val partial = answer(4, state = "partial")
            val unrelated = answer(5, 700).copy(parentId = "")
            val comment = answer(6).copy(recordType = "comment", platformId = "zhihu_comment_6")
            val other = answer(7, 7)
            val mismatched = answer(8).copy(parentId = "zhihu_question_70", extraMetadata = """{"question_id":71}""")
            val empty = answer(9).copy(content = "")
            val historicalUrl = answer(10).copy(parentId = "", extraMetadata = "{}",
                sourceUrl = "https://www.zhihu.com/question/70/answer/10")
            box.put(listOf(base, legacy, summary, partial, unrelated, comment, other, mismatched, empty, historicalUrl))
            val source = AnswerBookStore(store)
            val choices = source.choices(page("https://www.zhihu.com/answer/1"))!!
            assertEquals("zhihu_question_70", choices.base.question)
            assertEquals(setOf("1", "2", "10"), choices.rows.filter { it.available }.map { it.key }.toSet())
            assertEquals(setOf("3", "4", "9"), choices.rows.filterNot { it.available }.map { it.key }.toSet())
            assertEquals(1, choices.rows.count { it.key == "1" })
            assertNull(source.choices(page("https://www.zhihu.com/question/71/answer/1")))
            assertNull(source.choices(page("https://www.zhihu.com/answer/100000")))
            assertTrue(runCatching { source.compile(choices, listOf("1", "3")) }.isFailure)
            assertTrue(runCatching { source.compile(choices, listOf("1", "7")) }.isFailure)
            val book = source.compile(choices, listOf("2", "1"))
            assertTrue(book.isBook)
            assertEquals(listOf("2", "1"), book.chapters.map { it.source.substringAfterLast('/') })
            assertTrue(html(book).contains("来自页面"))
            box.put(legacy.copy(parentId = "zhihu_question_71", captureTime = 333))
            assertTrue(runCatching { source.compile(choices, listOf("2", "1")) }.isFailure)
            box.remove(historicalUrl.id)
            assertTrue(runCatching { source.compile(choices, listOf("1", "10")) }.isFailure)
        }
    }

    @Test fun bookHasNavigableContentsAndEverySourceEscapedInOneOfflineDocument() {
        val first = clip(answer(71).copy(authorName = "甲 <script>alert(1)</script>"))
        val second = clip(answer(72).copy(authorName = "乙 & 丙", extraMetadata = "{}"))
        val book = bindAnswers(listOf(second, first))
        assertTrue(book.hasUnknownBody)
        val raw = html(book)
        val doc = Jsoup.parse(raw)
        assertTrue(doc.select("script,iframe,form").isEmpty())
        assertFalse(raw.contains("private"))
        assertEquals(1, doc.select("article").size)
        assertEquals(listOf("#answer-1", "#answer-2"), doc.select("nav a").map { it.attr("href") })
        assertEquals(listOf("answer-1", "answer-2"), doc.select("main section").map { it.id() })
        assertEquals(listOf(second.author, first.author), doc.select("section > h2").map { it.text() })
        assertEquals(listOf(second.source, first.source), doc.select("section .chapter-meta a").map { it.attr("href") })
        assertEquals(listOf("#contents", "#contents"), doc.select("section .back a").map { it.attr("href") })
        assertEquals(1, doc.select("section .chapter-meta").count { "完整性未知" in it.text() })
        assertEquals(2, doc.select("main section").size)
        assertTrue(doc.select("#answer-1").text().contains("正文 72"))
        assertFalse(doc.select("#answer-1").text().contains("正文 71"))
        assertTrue(book.fileName.contains("2 篇回答"))
    }

    @Test fun aBookSharesTheExistingOutputBudgetsAndNeverSilentlyTruncates() {
        val first = clip(answer(1))
        val second = clip(answer(2))
        val large = first.copy(blocks = List(AnswerClip.MAX_PARTS) { first.blocks.first() })
        assertTrue(runCatching { bindAnswers(listOf(large, second)) }.exceptionOrNull() is AnswerBookTooLarge)
        MyObjectBox.builder().directory(temp.newFolder()).build().use { store ->
            store.boxFor(UniversalRecord::class.java).put(answer(2))
            val source = AnswerBookStore(store)
            val choices = source.choices(first.copy(inputBytes = AnswerClip.MAX_BYTES))!!
            assertTrue(runCatching { source.compile(choices, listOf("1", "2")) }.exceptionOrNull() is AnswerBookTooLarge)
        }
    }
}
