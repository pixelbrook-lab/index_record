package com.melonhu.indexrecord.logic.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HtmlToMarkdownTest {
    @Test
    fun paragraphsSeparateWithBlankLine() {
        val result = HtmlToMarkdown.convert("<p>第一段</p><p>第二段</p>")
        assertEquals("第一段\n\n第二段", result)
    }

    @Test
    fun headingsKeepLevel() {
        assertEquals("## 小标题\n\n正文", HtmlToMarkdown.convert("<h2>小标题</h2><p>正文</p>"))
    }

    @Test
    fun unorderedListBecomesDashes() {
        val result = HtmlToMarkdown.convert("<ul><li>一</li><li>二</li></ul>")
        assertEquals("- 一\n- 二", result)
    }

    @Test
    fun orderedListNumbersItems() {
        val result = HtmlToMarkdown.convert("<ol><li>甲</li><li>乙</li></ol>")
        assertEquals("1. 甲\n2. 乙", result)
    }

    @Test
    fun linksAndImagesKeepTargets() {
        val result = HtmlToMarkdown.convert(
            """<p><a href="https://example.com/a">站点</a><img src="https://pic.example/1.jpg" alt="配图"></p>"""
        )
        assertTrue(result.contains("[站点](https://example.com/a)"))
        assertTrue(result.contains("![配图](https://pic.example/1.jpg)"))
    }

    @Test
    fun anchorOnlyLinksDegradeToText() {
        assertEquals("锚点", HtmlToMarkdown.convert("""<a href="#top">锚点</a>"""))
    }

    @Test
    fun codeBlockKeepsLanguage() {
        val result = HtmlToMarkdown.convert("""<pre><code class="language-kotlin">val a = 1</code></pre>""")
        assertEquals("```kotlin\nval a = 1\n```", result)
    }

    @Test
    fun inlineCodeIsWrapped() {
        assertEquals("调用 `foo()` 即可", HtmlToMarkdown.convert("<p>调用 <code>foo()</code> 即可</p>"))
    }

    @Test
    fun blockquoteGetsPrefix() {
        assertEquals("> 引用一\n>\n> 引用二", HtmlToMarkdown.convert("<blockquote><p>引用一</p><p>引用二</p></blockquote>"))
    }

    @Test
    fun tableBecomesPipeTable() {
        val result = HtmlToMarkdown.convert(
            "<table><tr><th>列A</th><th>列B</th></tr><tr><td>1</td><td>2</td></tr></table>"
        )
        assertEquals("| 列A | 列B |\n| --- | --- |\n| 1 | 2 |", result)
    }

    @Test
    fun tableCellsEscapePipes() {
        val result = HtmlToMarkdown.convert("<table><tr><th>a|b</th></tr><tr><td>1</td></tr></table>")
        assertTrue(result.contains("a\\|b"))
    }

    @Test
    fun scriptAndStyleAreDropped() {
        val result = HtmlToMarkdown.convert("<style>.a{color:red}</style><script>void 0</script><p>正文</p>")
        assertEquals("正文", result)
    }

    @Test
    fun entitiesAreDecoded() {
        assertEquals("A & B 空格", HtmlToMarkdown.convert("<p>A &amp; B&nbsp;空格</p>"))
    }

    @Test
    fun inlineFormattingIsPreserved() {
        val result = HtmlToMarkdown.convert("<p><strong>粗</strong><em>斜</em><del>删</del></p>")
        assertTrue(result.contains("**粗**"))
        assertTrue(result.contains("*斜*"))
        assertTrue(result.contains("~~删~~"))
    }

    @Test
    fun emptyInputYieldsEmptyString() {
        assertEquals("", HtmlToMarkdown.convert(""))
        assertEquals("", HtmlToMarkdown.convert("   "))
    }

    @Test
    fun repeatedTagsDoNotProduceRunawayBlankLines() {
        val result = HtmlToMarkdown.convert("<div><div><div><p>深</p></div></div></div>")
        assertFalse(result.contains("\n\n\n"))
    }
}
