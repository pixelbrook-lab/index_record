package com.melonhu.indexrecord.share

import com.melonhu.indexrecord.markdown.*
import com.melonhu.indexrecord.share.OfflineHtml.escape
import java.io.File
import java.io.OutputStream
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Base64

internal data class ArchiveEmbeddedImage(val file: File, val mime: String, val width: Int, val height: Int)
internal data class ArchiveWebCounts(val embedded: Int, val missing: Int, val overLimit: Int, val mathFallbacks: Int) {
    val totalMissing get() = missing + overLimit
}

/** Serialize only display nodes and public fields. Never reuse the original page's HTML or raw media references. */
internal object ArchiveShareWeb {
    private val date = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
    private const val CSS = """
:root{color-scheme:light dark;--paper:#fff;--ink:#1f2733;--title:#111824;--faint:#5d6b7c;--rule:#e2e7ee;--accent:#245e9d;--tint:#f4f7fb;--warn-bg:#fdf6ec;--warn-border:#e6c494;--warn-ink:#8a5315}
@media(prefers-color-scheme:dark){:root{--paper:#14171c;--ink:#dce2ea;--title:#f3f6fb;--faint:#9eaab8;--rule:#313944;--accent:#8ec0fa;--tint:#1e2530;--warn-bg:#2a2216;--warn-border:#66502c;--warn-ink:#f2c98a}}
*{box-sizing:border-box}
html{background:var(--paper);color:var(--ink);-webkit-text-size-adjust:100%;text-size-adjust:100%}
body{margin:0;font:17px/1.85 -apple-system,BlinkMacSystemFont,"PingFang SC","Microsoft YaHei",system-ui,sans-serif}
article{width:min(100%,760px);padding:26px clamp(16px,5vw,40px) 48px;margin:auto;overflow-wrap:anywhere}
header{border-bottom:1px solid var(--rule);padding-bottom:18px;margin-bottom:24px}
.kicker{color:var(--accent);font-size:13px;letter-spacing:.05em;font-weight:600;display:flex;align-items:center;gap:8px;flex-wrap:wrap}
.kicker:before{content:'';display:inline-block;background:var(--accent);width:3px;height:13px;border-radius:3px}
.badge{display:inline-block;padding:1px 8px;border-radius:999px;background:var(--tint);color:var(--accent);font-size:12px;font-weight:500}
h1,h2,h3,h4,h5,h6,strong{color:var(--title);font-weight:650}
h1{font-size:clamp(22px,5.6vw,30px);line-height:1.42;margin:10px 0 0}
.meta{margin-top:14px;display:flex;flex-wrap:wrap;gap:6px 16px;font-size:14px;line-height:1.55;color:var(--faint)}
.meta span b{color:var(--ink);font-weight:550}
.meta a,main a,footer a,.footnotes a{color:var(--accent);text-decoration:none}
.meta a:hover,main a:hover,footer a:hover,.footnotes a:hover{text-decoration:underline}
p,.para,blockquote,pre{white-space:pre-wrap}
p,.para{margin:0 0 1.05em}
h2{font-size:1.22em;line-height:1.48;margin:1.6em 0 .7em}
h3{font-size:1.12em;line-height:1.48;margin:1.4em 0 .6em}
h4,h5,h6{font-size:1.04em;line-height:1.48;margin:1.2em 0 .5em}
blockquote{margin:1em 0;padding:10px 16px;border-left:3px solid var(--accent);background:var(--tint);border-radius:0 6px 6px 0;font-size:.96em}
blockquote>:last-child{margin-bottom:0}
pre{font:14px/1.62 ui-monospace,SFMono-Regular,Menlo,Consolas,monospace;padding:13px 16px;background:var(--tint);border-radius:8px;overflow-x:auto;margin:1em 0}
code{font:14px/1.5 ui-monospace,SFMono-Regular,Menlo,Consolas,monospace;background:var(--tint);padding:1px 5px;border-radius:4px}
pre code{background:transparent;padding:0;border-radius:0}
ul,ol{margin:0 0 1.05em;padding-left:1.5em}
li{margin:.25em 0}
li>.para:last-child{margin-bottom:0}
hr{border:0;border-top:1px solid var(--rule);margin:1.6em 0}
figure{margin:1.15em auto 1.3em}
figure img{display:block;max-width:100%;height:auto;margin:0 auto;border-radius:6px}
figcaption{font-size:13.5px;line-height:1.6;color:var(--faint);text-align:center;margin-top:8px}
.missing-image{margin:1.05em 0;padding:12px 14px;border:1px dashed var(--warn-border);background:var(--warn-bg);color:var(--warn-ink);border-radius:8px;font-size:14px;line-height:1.6;display:flex;align-items:baseline;gap:8px;flex-wrap:wrap}
.missing-badge{display:inline-block;padding:1px 7px;border-radius:4px;border:1px solid var(--warn-border);font-size:12px;font-weight:600}
.missing-caption{color:var(--faint);font-size:13px}
.table-wrap{overflow-x:auto;margin:1em 0}
table{border-collapse:collapse;width:100%;font-size:15px}
th,td{border:1px solid var(--rule);padding:8px 10px;text-align:left;vertical-align:top}
th{background:var(--tint);color:var(--title);font-weight:600}
.align-center{text-align:center}
.align-right{text-align:right}
.equation{text-align:center;margin:1.1em 0}
.math{display:inline-block;vertical-align:middle;max-width:100%;height:auto;background:#fff;border-radius:2px}
.footnotes{border-top:1px solid var(--rule);margin-top:26px;padding-top:14px;font-size:14px;color:var(--faint)}
.footnotes h2{font-size:14px;margin:0 0 8px;color:var(--faint)}
.footnotes ol{margin:0;padding-left:1.5em}
.empty-note{color:var(--faint);font-style:italic}
footer{border-top:1px solid var(--rule);padding-top:16px;margin-top:28px;font-size:13px;line-height:1.7;color:var(--faint)}
footer .source-line{margin-top:6px;word-break:break-all}
@media(min-width:720px){body{font-size:18px}article{padding-top:44px}}
"""

    fun write(
        doc: ArchiveShareDoc, images: Map<String, ArchiveEmbeddedImage>, out: OutputStream,
        zoneId: ZoneId = ZoneId.systemDefault(),
        formulaRenderer: (String, Boolean) -> AnswerWeb.FormulaImage? = { _, _ -> null },
        checkActive: () -> Unit = {}
    ): ArchiveWebCounts {
        fun text(s: String) = escape(ArchiveUrlSanitizer.text(s))
        fun emit(s: String) = out.write(s.toByteArray())
        fun stamp(ms: Long) = if (ms > 0) date.withZone(zoneId).format(Instant.ofEpochMilli(ms)) else "未知"
        var missing = 0
        var embedded = 0
        var over = 0
        var maths = 0
        var left = ArchiveImagePolicy.MAX_TOTAL_EMBEDDED_BYTES
        var position = 0
        val allowed = doc.imageUrls.toSet()

        emit("""<!doctype html><html lang="zh-CN"><head><meta charset="utf-8">
            <meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
            <meta name="referrer" content="no-referrer">
            <meta http-equiv="Content-Security-Policy" content="default-src 'none'; img-src data:; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'">
            <title>${escape(doc.title)}</title><style>$CSS</style></head><body><article>
            <header><div class="kicker">${escape(doc.platformLabel)} · ${escape(doc.typeLabel)}""")
        doc.floorLabel?.let { emit("""<span class="badge">${text(it)}</span>""") }
        if (doc.historical) emit("""<span class="badge">历史快照</span>""")
        emit("""</div><h1>${escape(doc.title)}</h1><div class="meta">
            <span>作者：<b>${escape(doc.author)}</b></span><span>收录时间：${stamp(doc.captureTime)}</span>""")
        if (doc.publishTime > 0) emit("<span>发布时间：${stamp(doc.publishTime)}</span>")
        emit("</div></header><main>")
        if (doc.notice.isNotEmpty()) emit("<p class=\"badge\">${text(doc.notice)}</p>")
        if (doc.historical && images.isNotEmpty()) {
            emit("<p class=\"empty-note\">配图来自现有本地缓存，未核实是否与收录时相同。</p>")
        }

        fun media(raw: String, alt: String) {
            val index = ++position
            val key = ArchiveUrlSanitizer.imageKey(raw)
            val image = key?.let { images[it] }
            val size = image?.file?.length() ?: 0
            val reason = when {
                key == null -> "配图地址无效"
                key !in allowed -> "超出单篇数量上限"
                image == null || image.mime !in ArchiveImagePolicy.OUTPUT_MIMES -> "配图未在本地缓存或无法读取"
                size !in 1L..minOf(left, ArchiveImagePolicy.MAX_EMBEDDED_IMAGE_BYTES) -> "超出配图体积上限"
                else -> null
            }
            if (reason != null) {
                if (reason.startsWith("超出")) over++ else missing++
                emit("""<div class="missing-image"><span class="missing-badge">图 $index</span>$reason</div>""")
                return
            }
            checkNotNull(image)
            left -= size
            embedded++
            val label = alt.takeUnless { it.contains("://") }?.take(200).orEmpty()
            emit("""<figure><img alt="${text(label)}" width="${image.width}" height="${image.height}" src="data:${image.mime};base64,""")
            OfflineHtml.base64(out, image.file)
            emit("""">""")
            if (label.isNotBlank() && label != "图片") emit("<figcaption>${text(label)}</figcaption>")
            emit("</figure>")
        }

        fun math(value: String, block: Boolean) {
            val formula = ArchiveUrlSanitizer.text(value)
            val png = if (formula.length in 1..4000 && left > 0) formulaRenderer(formula, block) else null
            if (png == null || png.bytes.size.toLong() !in 1L..left) {
                maths++
                val escaped = "<code>${escape(formula)}</code>"
                emit(if (block) "<pre class=\"equation\">$escaped</pre>" else escaped)
                return
            }
            left -= png.bytes.size
            val img = """<img class="math" width="${png.width}" alt="${escape(formula)}" src="data:image/png;base64,${Base64.getEncoder().encodeToString(png.bytes)}">"""
            emit(if (block) "<p class=\"equation\">$img</p>" else img)
        }

        // Forums frequently wrap an inline thumbnail in a link to its signed
        // original. Keep the cached pixels, discard the entire image link.
        fun containsImage(node: MdNode): Boolean =
            node is MdImage || node is MdGif || node.children.any(::containsImage)

        fun render(node: MdNode) {
            checkActive()
            fun wrap(tag: String, attrs: String = "") {
                emit("<$tag$attrs>")
                node.children.forEach(::render)
                emit("</$tag>")
            }
            when (node) {
                is MdDocument -> node.children.forEach(::render)
                is MdHeading -> wrap("h" + (node.level + 1).coerceIn(2, 6))
                is MdParagraph -> wrap("div", " class=\"para\"")
                is MdText -> emit(text(node.text))
                is MdEmphasis -> wrap("em")
                is MdStrongEmphasis -> wrap("strong")
                is MdStrikethrough -> wrap("del")
                is MdLink -> {
                    val url = if (containsImage(node) || ArchiveUrlSanitizer.imageKey(node.destination)?.let(allowed::contains) == true)
                        null else ArchiveUrlSanitizer.sanitize(node.destination)
                    if (url == null) node.children.forEach(::render)
                    else wrap("a", """ href="${escape(url)}" rel="noreferrer noopener"""")
                }
                is MdInlineCode -> emit("<code>${text(node.literal)}</code>")
                is MdFencedCodeBlock -> emit("<pre><code>${text(node.code)}</code></pre>")
                is MdBlockQuote -> wrap("blockquote")
                is MdList -> if (node.isOrdered) wrap("ol", """ start="${node.startNumber}"""") else wrap("ul")
                is MdListItem -> wrap("li")
                is MdTable -> { emit("<div class=\"table-wrap\">"); wrap("table"); emit("</div>") }
                is MdTableRow -> wrap("tr")
                is MdTableCell -> wrap(if (node.isHeader) "th" else "td")
                is MdInlineMath -> math(node.formula, false)
                is MdMathBlock -> math(node.formula, true)
                is MdHardLineBreak -> emit("<br>")
                is MdThematicBreak -> emit("<hr>")
                is MdImage -> media(node.url, node.altText)
                is MdGif -> media(node.url, "动图首帧")
                is MdFootnoteReference -> emit("<sup>[${node.index.takeIf { it > 0 } ?: text(node.label)}]</sup>")
                is MdFootnoteDefinition -> Unit
            }
        }
        render(doc.document)
        if (doc.document.children.isEmpty()) emit("<p>本次仅收录标题。</p>")
        val notes = doc.document.allFootnotes()
        if (notes.isNotEmpty()) {
            emit("<section class=\"footnotes\"><h2>注释</h2><ol>")
            notes.forEach { emit("<li>${text(it.content)}</li>") }
            emit("</ol></section>")
        }
        emit("</main><footer>小茵记录 · 仅含本次收录的内容")
        val url = ArchiveUrlSanitizer.sanitize(doc.sourceUrl, source = true)
        emit(if (url != null) """<div class="source-line">原始链接：<a href="${escape(url)}" rel="noreferrer noopener">${escape(url)}</a></div>"""
             else """<div class="source-line">原始链接：未记录或无法安全分享</div>""")
        emit("</footer></article></body></html>")
        return ArchiveWebCounts(embedded, missing, over, maths)
    }
}
