package com.melonhu.indexrecord.logic.export

import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import java.util.Locale

/**
 * 把存储里的 HTML 正文转成 Markdown。
 *
 * 这不是通用转换器：目标只是让知乎/豆瓣这类以 HTML 存储的正文在 Obsidian 里可读、
 * 可搜索、链接与图片不丢失。因此保留文章结构（标题、列表、引用、代码块、表格），
 * 但不再还原内联样式——样式在归档语境里没有信息价值。
 */
internal object HtmlToMarkdown {
    private const val INDENT = "  "
    private val MULTI_NEWLINE = Regex("\n{3,}")
    private val TRAILING_SPACE = Regex("[ \\t]+\n")
    private val BLOCK_TAGS = setOf("p", "div", "section", "article", "header", "footer", "figure")

    fun convert(html: String): String {
        if (html.isBlank()) return ""
        val document = Jsoup.parseBodyFragment(html, "")
        document.outputSettings().prettyPrint(false)
        val out = StringBuilder()
        renderChildren(document.body(), out)
        return tidy(out.toString())
    }

    private fun renderChildren(parent: Node, out: StringBuilder) {
        for (child in parent.childNodes()) renderNode(child, out)
    }

    private fun renderNode(node: Node, out: StringBuilder) {
        when (node) {
            is TextNode -> out.append(collapse(node.text()))
            is Element -> renderElement(node, out)
            else -> renderChildren(node, out)
        }
    }

    private fun renderElement(element: Element, out: StringBuilder) {
        val tag = element.tagName().lowercase(Locale.US)
        when {
            tag == "br" -> out.append('\n')
            tag == "hr" -> {
                out.ensureBlankLine()
                out.append("---\n")
                out.ensureBlankLine()
            }
            tag in BLOCK_TAGS || tag == "figcaption" -> block(out) { renderChildren(element, out) }
            tag.length == 2 && tag[0] == 'h' && tag[1].isDigit() -> block(out) {
                out.append("#".repeat(tag[1].digitToInt())).append(' ')
                renderChildren(element, out)
            }
            tag == "ul" || tag == "ol" -> renderList(element, out, ordered = tag == "ol")
            tag == "blockquote" -> renderBlockquote(element, out)
            tag == "pre" -> renderCodeBlock(element, out)
            tag == "code" -> out.append(inlineCode(element.text()))
            tag == "table" -> renderTable(element, out)
            tag == "img" -> out.append(imageMarkdown(element))
            tag == "a" -> renderLink(element, out)
            tag == "strong" || tag == "b" -> out.wrap("**") { renderChildren(element, out) }
            tag == "em" || tag == "i" -> out.wrap("*") { renderChildren(element, out) }
            tag == "del" || tag == "s" || tag == "strike" -> out.wrap("~~") { renderChildren(element, out) }
            tag == "script" || tag == "style" || tag == "noscript" || tag == "svg" || tag == "head" -> Unit
            else -> renderChildren(element, out)
        }
    }

    private inline fun block(out: StringBuilder, content: () -> Unit) {
        val start = out.length
        content()
        if (out.length > start) out.ensureBlankLine()
    }

    private inline fun StringBuilder.wrap(marker: String, content: () -> Unit) {
        val start = length
        content()
        if (length == start) return
        val inner = substring(start, length).trim()
        setLength(start)
        if (inner.isEmpty()) return
        append(marker).append(inner).append(marker)
    }

    private fun renderList(list: Element, out: StringBuilder, ordered: Boolean) {
        val items = list.children().filter { it.tagName().equals("li", ignoreCase = true) }
        if (items.isEmpty()) return
        out.ensureBlankLine()
        items.forEachIndexed { index, item ->
            val marker = if (ordered) "${index + 1}. " else "- "
            val buffer = StringBuilder()
            renderChildren(item, buffer)
            val lines = tidy(buffer.toString()).lines().filter { it.isNotBlank() }
            if (lines.isEmpty()) return@forEachIndexed
            lines.forEachIndexed { lineIndex, line ->
                if (lineIndex > 0) out.append(INDENT)
                out.append(if (lineIndex == 0) marker else "").append(line.trim()).append('\n')
            }
        }
        out.ensureBlankLine()
    }

    private fun renderBlockquote(element: Element, out: StringBuilder) {
        val buffer = StringBuilder()
        renderChildren(element, buffer)
        val text = tidy(buffer.toString())
        if (text.isBlank()) return
        out.ensureBlankLine()
        text.lines().forEach { line ->
            // 段间空行写成单个 ">"，否则行尾会留下多余空格
            out.append(if (line.isBlank()) ">" else "> $line").append('\n')
        }
        out.ensureBlankLine()
    }

    private fun renderCodeBlock(element: Element, out: StringBuilder) {
        val codeElement = element.children().firstOrNull { it.tagName().equals("code", ignoreCase = true) }
        val source = (codeElement ?: element).wholeText().trimEnd()
        if (source.isBlank()) return
        out.ensureBlankLine()
        out.append("```").append(languageOf(codeElement ?: element)).append('\n')
        out.append(source).append('\n')
        out.append("```\n")
        out.ensureBlankLine()
    }

    private fun languageOf(element: Element): String {
        for (className in element.classNames()) {
            val lower = className.lowercase(Locale.US)
            if (lower.startsWith("language-")) return className.substring("language-".length)
            if (lower.startsWith("lang-")) return className.substring("lang-".length)
        }
        return ""
    }

    private fun renderTable(table: Element, out: StringBuilder) {
        val matrix = table.getElementsByTag("tr").map { row ->
            row.children()
                .filter { it.tagName().equals("td", true) || it.tagName().equals("th", true) }
                .map { tidy(it.text()).replace("\n", " ").trim().replace("|", "\\|") }
        }.filter { it.isNotEmpty() }
        if (matrix.isEmpty()) return
        val columns = matrix.maxOf { it.size }
        out.ensureBlankLine()
        matrix.forEachIndexed { rowIndex, cells ->
            val padded = cells + List(columns - cells.size) { "" }
            out.append("| ").append(padded.joinToString(" | ")).append(" |\n")
            if (rowIndex == 0) {
                out.append("| ").append(List(columns) { "---" }.joinToString(" | ")).append(" |\n")
            }
        }
        out.ensureBlankLine()
    }

    private fun renderLink(element: Element, out: StringBuilder) {
        val href = element.attr("href").trim()
        val text = collapse(element.text()).trim()
        val unusable = href.isEmpty() || href.startsWith("#") || href.startsWith("javascript:", ignoreCase = true)
        when {
            unusable -> if (text.isNotEmpty()) out.append(text)
            text.isEmpty() || text == href -> out.append('<').append(href).append('>')
            else -> out.append('[').append(text).append("](").append(href).append(')')
        }
    }

    private fun imageMarkdown(element: Element): String {
        val source = sequenceOf("src", "data-src", "data-original", "data-actualsrc")
            .map { element.attr(it).trim() }
            .firstOrNull { it.isNotEmpty() } ?: return ""
        val alt = element.attr("alt").trim().ifEmpty { "图片" }
        return "![$alt]($source)"
    }

    private fun inlineCode(text: String): String {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return ""
        return if (trimmed.contains('`')) "`` $trimmed ``" else "`$trimmed`"
    }

    private fun collapse(text: String): String {
        val len = text.length
        var i = 0
        var prevSpace = false
        while (i < len) {
            val c = text[i]
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                if (c != ' ' || prevSpace) break
                prevSpace = true
            } else {
                prevSpace = false
            }
            i++
        }
        if (i == len) return text
        val out = StringBuilder(len)
        out.append(text, 0, i)
        while (i < len) {
            val c = text[i++]
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                if (!prevSpace) {
                    out.append(' ')
                    prevSpace = true
                }
            } else {
                out.append(c)
                prevSpace = false
            }
        }
        return out.toString()
    }

    private fun tidy(text: String): String =
        text.replace("\u00a0", " ")
            .replace(MULTI_NEWLINE, "\n\n")
            .replace(TRAILING_SPACE, "\n")
            .trim()

    private fun StringBuilder.ensureBlankLine() {
        if (isEmpty()) return
        var trailing = 0
        var index = length - 1
        while (index >= 0 && this[index] == '\n') {
            trailing++
            index--
        }
        when {
            trailing > 2 -> setLength(length - (trailing - 2))
            trailing < 2 -> repeat(2 - trailing) { append('\n') }
        }
    }
}
