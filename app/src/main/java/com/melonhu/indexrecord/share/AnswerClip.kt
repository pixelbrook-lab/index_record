package com.melonhu.indexrecord.share

import com.google.gson.JsonParser
import com.melonhu.indexrecord.data.model.RecordBodyFormat
import com.melonhu.indexrecord.data.model.RecordContent
import com.melonhu.indexrecord.data.model.ZhihuBody
import com.melonhu.indexrecord.data.model.zhihuBody
import com.melonhu.indexrecord.markdown.*
import org.jsoup.Jsoup
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.URI
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

internal data class AnswerClip(
    val title: String,
    val author: String,
    val source: String,
    val blocks: List<Part>,
    val question: String? = null,
    val bodyState: ZhihuBody = ZhihuBody.UNKNOWN,
    val selected: Set<Int> = emptySet(),
    val chapters: List<Chapter> = emptyList(),
    val inputBytes: Int = 0
) {
    data class Chapter(val start: Int, val author: String, val source: String, val body: ZhihuBody)
    sealed interface Part
    enum class Kind { TEXT, HEADING, QUOTE, CODE, NOTE, EQUATION }
    data class Run(val value: String, val bold: Boolean = false, val math: Boolean = false)
    data class Paragraph(val runs: List<Run>, val kind: Kind) : Part
    data class Photo(val url: String, val caption: String) : Part
    data object Rule : Part

    val isBook get() = chapters.isNotEmpty()
    val isSelection get() = selected.isNotEmpty()
    fun supports(format: String): Boolean = format == "html" || (!isBook && (format == "pdf" || format == "md"))
    val answerId: String? get() = canonicalAnswer.matchEntire(source)?.groupValues?.get(1)
    val hasUnknownBody get() = if (isBook) chapters.any { it.body == ZhihuBody.UNKNOWN } else bodyState == ZhihuBody.UNKNOWN
    val characters: Int get() = blocks.filterIsInstance<Paragraph>().sumOf { p -> p.runs.sumOf { it.value.length } }
    val photos: List<Photo> get() = blocks.filterIsInstance<Photo>()
    /** Plan once, in document order. A repeated picture only occupies one download slot. */
    val imageUrls: Set<String> = buildSet {
        for (part in blocks) {
            if (part !is Photo || part.url in this) continue
            if (size == MAX_PHOTOS) {
                if (isBook) throw AnswerBookImageLimit()
                break
            }
            add(part.url)
        }
    }
    val fileName: String get() {
        val name = title.replace(Regex("""[\p{Cntrl}\\/:*?"<>|]+"""), " ").trim().trim('.')
        val cut = name.offsetByCodePoints(0, name.codePointCount(0, name.length).coerceAtMost(48))
        val suffix = when {
            isBook -> "（" + chapters.size + " 篇回答）"
            isSelection -> "（节选）"
            else -> ""
        }
        return name.take(cut).trim().ifBlank { "知乎回答" } + suffix + ".pdf"
    }

    companion object {
        const val MAX_BYTES = 3 * 1024 * 1024
        const val MAX_EXTRA = 350_000
        const val MAX_PARTS = 6000
        const val MAX_PHOTOS = 60
        const val PHOTO_LIMIT_NOTICE = "〔配图超出单篇数量上限，未嵌入〕"
        private val canonicalAnswer = Regex("https://www[.]zhihu[.]com/answer/([1-9][0-9]{0,24})")

        fun bodyFromRecord(r: RecordContent): String {
            require(r.platform == "zhihu" && r.recordType == "answer")
            val state = r.zhihuBody()
            require(state.canShareAsAnswer) { "回答尚未展开" }
            val answer = r.zhihuAnswerId()
            return com.google.gson.JsonObject().apply {
                addProperty("question", r.verifiedQuestion())
                addProperty(ZhihuBody.FIELD, state.wire)
                addProperty("title", r.title)
                addProperty("author", r.authorName)
                addProperty("source", if (answer != null) "https://www.zhihu.com/answer/$answer" else "")
                addProperty("format", r.contentFormat)
                addProperty("body", r.content)
            }.toString()
        }

        fun compress(raw: String): ByteArray {
            val bytes = raw.toByteArray()
            require(bytes.size <= MAX_BYTES) { "回答篇幅过长" }
            val buffer = ByteArrayOutputStream()
            GZIPOutputStream(buffer).use { it.write(bytes) }
            return buffer.toByteArray().also { require(it.size <= MAX_EXTRA) { "回答体积过大" } }
        }

        fun parse(bytes: ByteArray, fromPage: Boolean): AnswerClip {
            require(bytes.isNotEmpty() && bytes.size <= MAX_EXTRA) { "回答内容异常" }
            val raw = GZIPInputStream(ByteArrayInputStream(bytes)).use { src ->
                val output = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                while (true) {
                    val n = src.read(buf)
                    if (n < 0) break
                    require(output.size() + n <= MAX_BYTES) { "回答篇幅过长" }
                    output.write(buf, 0, n)
                }
                output.toString("UTF-8")
            }
            return parseJson(raw, fromPage)
        }

        internal fun parseJson(raw: String, fromPage: Boolean): AnswerClip {
            val inputBytes = raw.toByteArray().size
            require(inputBytes <= MAX_BYTES) { "回答篇幅过长" }
            val obj = JsonParser.parseString(raw).asJsonObject
            fun field(k: String) = obj.get(k)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            val title = field("title").replace(Regex("""\s*[-–—]\s*知乎\s*$"""), "")
                .replace(Regex("""\s+"""), " ").trim().take(320).ifBlank { "知乎回答" }
            val author = field("author").lineSequence().firstOrNull()?.trim().orEmpty().take(64)
            val source = cleanSource(field("source"))
            val body = field("body")
            val declared = ZhihuBody.entries.firstOrNull { it.wire == field(ZhihuBody.FIELD) }
            val state = declared ?: if (fromPage) ZhihuBody.BODY else ZhihuBody.UNKNOWN
            require(ZhihuBody.classify(obj, body.isNotBlank()).canShareAsAnswer)
            require(state.canShareAsAnswer && body.isNotBlank() && obj.get("expand")?.asBoolean != true) {
                "请先展开完整回答，再分享"
            }
            val question = if (fromPage) questionFromSource(field("source")) else {
                field("question").takeIf(questionKey::matches)
            }
            val format = if (fromPage) RecordBodyFormat.HTML else RecordBodyFormat.fromStorage(field("format"))
            val doc = if (format == RecordBodyFormat.HTML) {
                val root = Jsoup.parseBodyFragment(body).body()
                root.select("script,style,iframe,noscript,button,nav,aside,footer,header,form,.Comments,.CommentList,.ContentItem-actions,.Recommendations,.Adblock,.AuthorInfo,[hidden]").remove()
                htmlToMdAst(root.html())
            } else contentToMdAst(body, format.renderingFormat, format.enableMath)
            val parts = Blocks(splitLines = format.renderingFormat == MarkdownContentFormat.PLAIN_TEXT).apply { collect(doc) }.parts
            require(parts.any { it is Paragraph || it is Photo }) { "当前没有可排版的内容，请在知乎展开回答" }
            require(parts.size <= MAX_PARTS) { "篇幅过长，请选择更短的回答" }
            return AnswerClip(title, author, source, parts, question, state, inputBytes = inputBytes)
        }

        fun cleanSource(value: String): String {
            val path = zhihuPath(value) ?: return ""
            val id = Regex("""/(?:question/[1-9][0-9]{0,24}/|appview/v2/|(?:api/)?v4/)?answers?/(?:v2/)?([1-9][0-9]{0,24})/?""")
                .matchEntire(path)?.groupValues?.get(1) ?: return ""
            return "https://www.zhihu.com/answer/$id"
        }

        fun sampleSize(width: Int, height: Int): Int {
            require(width > 0 && height > 0)
            var factor = 1
            while (width / factor > 1344 || height / factor > 7000 ||
                (width / factor).toLong() * (height / factor) > 3_200_000L) factor *= 2
            return factor
        }

        fun photoUrl(value: String): String? {
            val normalized = if (value.startsWith("//")) "https:$value" else value
            val url = runCatching { URI(normalized) }.getOrNull() ?: return null
            val host = url.host?.lowercase() ?: return null
            if (normalized.length > 4096 || url.rawUserInfo != null || url.port !in listOf(-1,443)) return null
            if (host != "zhimg.com" && !host.endsWith(".zhimg.com")) return null
            if (url.scheme !in listOf("https","http")) return null
            return normalized.replaceFirst(Regex("^http:"), "https:").substringBefore('#')
        }
    }

    private class Blocks(private val splitLines: Boolean) {
        val parts = ArrayList<Part>()
        fun collect(node: MdNode, kind: Kind = Kind.TEXT, prefix: String = "") {
            when (node) {
                is MdDocument -> {
                    node.children.forEach { collect(it) }
                    node.allFootnotes().forEach {
                        if (it.content.isNotBlank()) parts.add(Paragraph(listOf(Run("[${it.index}] ${it.content}")), Kind.NOTE))
                    }
                }
                is MdList -> node.children.forEachIndexed { i, v ->
                    collect(v, kind, if (node.isOrdered) "${node.startNumber + i}.  " else "•  ")
                }
                is MdBlockQuote, is MdListItem -> node.children.forEachIndexed { i,v ->
                    collect(v, if (node is MdBlockQuote) Kind.QUOTE else kind, if (i==0) prefix else "")
                }
                is MdTable -> node.children.forEach { collect(it) }
                is MdFencedCodeBlock -> parts.add(Paragraph(listOf(Run(node.code.trimEnd())),Kind.CODE))
                is MdThematicBreak -> parts.add(Rule)
                else -> {
                    val style = when (node) {
                        is MdHeading -> Kind.HEADING
                        is MdMathBlock -> Kind.EQUATION
                        else -> kind
                    }
                    val runs = ArrayList<Run>()
                    if (prefix.isNotEmpty()) runs.add(Run(prefix, true))
                    fun flush() {
                        if (runs.any { it.value.isNotBlank() }) parts.add(Paragraph(runs.toList(),style))
                        runs.clear()
                    }
                    fun inline(n: MdNode, strong: Boolean = false) {
                        when (n) {
                            is MdText -> runs.add(Run(n.text,strong))
                            is MdInlineCode -> runs.add(Run(n.literal,true))
                            is MdInlineMath -> runs.add(Run(n.formula, math = true))
                            is MdMathBlock -> runs.add(Run(n.formula, math = true))
                            is MdHardLineBreak -> if (splitLines) flush() else runs.add(Run("\n"))
                            is MdFootnoteReference -> runs.add(Run("[${n.index}]"))
                            is MdImage -> {
                                flush()
                                parts.add(Photo(n.url,n.altText.take(240)))
                            }
                            is MdGif -> {flush();parts.add(Photo(n.url,"动图首帧"))}
                            is MdTableRow -> n.children.forEachIndexed { i, item ->
                                if(i>0) runs.add(Run("   │   "))
                                inline(item, n.isHeader)
                            }
                            else -> n.children.forEach { inline(it, strong || n is MdStrongEmphasis) }
                        }
                    }
                    inline(node)
                    flush()
                }
            }
        }
    }
}
