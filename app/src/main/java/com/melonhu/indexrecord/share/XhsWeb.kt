package com.melonhu.indexrecord.share

import com.melonhu.indexrecord.share.OfflineHtml.escape
import java.io.File
import java.io.OutputStream

/** A single, script-free document. Scroll snapping and the inline zoom toggle work offline. */
internal object XhsWeb {
    private const val CSS = """
:root{color-scheme:light dark;--paper:#fff;--ink:#252629;--sub:#64666f;--pale:#f4f4f6;--dot:#cfcfd5;--red:#c92b46;--frame:55vh}
@supports(height:min(1vh,1vw)){:root{--frame:min(max(55vh,min(75vw,220px)),126vw,760px)}}
@media(prefers-color-scheme:dark){:root{--paper:#17181b;--ink:#eeeef1;--sub:#b0b2be;--pale:#23252a;--dot:#52565c;--red:#ff8699}}
*{box-sizing:border-box}
html,body{margin:0;padding:0;background:var(--paper);color:var(--ink);-webkit-text-size-adjust:100%}
body{font:17px/1.84 system-ui,-apple-system,"PingFang SC","Microsoft YaHei",sans-serif;overflow-wrap:anywhere}
article{margin:auto;max-width:720px;padding-bottom:32px}
header{display:flex;align-items:center;flex-wrap:wrap;padding:14px 18px;gap:5px 12px;font-size:14px}
header b{font-weight:600}
header small{margin-left:auto;font-size:12px;color:var(--sub)}
.roll{display:flex;overflow-x:auto;overflow-y:hidden;scroll-snap-type:x mandatory;overscroll-behavior-x:contain;touch-action:auto;scrollbar-width:none}
.roll::-webkit-scrollbar{display:none}
figure{position:relative;flex:0 0 100%;min-width:0;width:100%;height:calc(var(--frame) + 44px);scroll-snap-align:start;scroll-snap-stop:always;margin:0}
.photo,.missing{display:block;width:100%;height:var(--frame);background:var(--pale)}
.photo{cursor:zoom-in}
.photo img{display:block;width:100%;height:100%;object-fit:contain}
.missing{display:grid;place-items:center;font-size:14px;color:var(--sub)}
.count,.close{position:absolute;top:12px;right:13px;padding:4px 12px;color:white;background:rgba(18,18,22,.66);border-radius:22px;font-size:13px;font-variant-numeric:tabular-nums}
.count{pointer-events:none}
.zoom{position:absolute;width:1px;height:1px;opacity:0}
.zoom:focus-visible+.photo{outline:3px solid var(--red);outline-offset:-3px}
.close{display:none}
.zoom:checked+.photo{position:fixed;z-index:10;inset:0;height:100%;overflow-y:auto;overscroll-behavior:contain;background:#111;cursor:zoom-out}
.zoom:checked+.photo img{height:auto;width:100%;min-height:100%;object-fit:contain}
.zoom:checked~.close{display:block;position:fixed;z-index:11;padding:9px 17px;cursor:pointer;border:1px solid #aaa}
body:has(.zoom:checked){overflow:hidden}
nav{position:absolute;top:var(--frame);width:100%;height:44px;display:flex;align-items:center;justify-content:space-between;padding:0 12px;font-size:13px;color:var(--sub)}
nav>a,nav>span{min-width:60px;text-align:center;line-height:44px}
nav a,footer a{color:inherit;text-decoration:none}
nav em{display:flex;gap:4px;align-items:center}
nav i{width:5px;height:5px;background:var(--dot);border-radius:5px}
nav i.on{background:var(--red);width:12px}
nav.only{justify-content:center}
main{padding:0 18px}
h1{font-size:1.27em;font-weight:650;line-height:1.5;margin:4px 0 12px}
p{white-space:pre-wrap;margin:0}
footer{display:flex;justify-content:space-between;flex-wrap:wrap;gap:6px 12px;margin-top:26px;font-size:13px;padding-top:14px;border-top:1px solid var(--dot);color:var(--sub)}
footer a{color:var(--red)}
"""
    data class Image(val file: File, val mime: String)

    /** Never silently omit a selected slot. A failed download can be retried or explicitly deselected. */
    fun write(
        note: XhsNote,
        options: XhsOptions,
        images: Map<String, Image>,
        out: OutputStream,
        checkActive: () -> Unit = {}
    ): List<Int> {
        require(options.validFor(note))
        val positions = options.positions(note)
        val text = note.text.takeIf { options.hasText(note) }.orEmpty()
        val excerpt = positions.size != note.images.size || text != note.text
        val missing = mutableListOf<Int>()
        val title = escape(note.title)
        fun emit(s: String) = out.write(s.toByteArray())
        emit("""<!doctype html><html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover"><meta name="referrer" content="no-referrer"><meta http-equiv="Content-Security-Policy" content="default-src 'none'; img-src data:; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'"><title>$title</title><style>$CSS</style></head><body><article>""")
        emit("<header><b>${escape(note.author.ifBlank { "作者未知" })}</b><small>小红书笔记")
        if (excerpt) emit(" · 节选")
        emit("</small></header>")
        if (positions.isNotEmpty()) {
            emit("""<section class="roll" aria-label="图集">""")
            val count = positions.size
            var total = 0L
            positions.forEachIndexed { index, position ->
                checkActive()
                val n = index + 1
                val image = images[note.images[position]]
                emit("""<figure id="pic$n">""")
                if (image == null) {
                    missing.add(position)
                    emit("""<div class="missing">原笔记第 ${position+1} 张图未加载</div>""")
                } else {
                    require(image.mime in setOf("image/jpeg", "image/png", "image/gif", "image/webp"))
                    total += image.file.length()
                    require(total <= 48L * 1024 * 1024) { "网页超过大小限制，请减少选图或改用适合转发" }
                    emit("""<input class="zoom" type="checkbox" id="view$n" aria-label="展开或收起第 $n 张图"><label class="photo" for="view$n"><img alt="第 $n 张图" src="data:${image.mime};base64,""")
                    OfflineHtml.base64(out, image.file)
                    emit(""""></label><label class="close" for="view$n">收起大图</label>""")
                }
                emit("""<span class="count">$n / $count</span>""")
                if (count > 1) {
                    emit("<nav>")
                    if (n > 1) emit("""<a href="#pic${n-1}">‹ 上一张</a>""") else emit("<span></span>")
                    emit("""<em aria-hidden="true">""")
                    val first = (n - 4).coerceIn(1, maxOf(1, count - 8))
                    for (dot in first..minOf(count, first + 8)) {
                        emit(if (dot == n) """<i class="on"></i>""" else "<i></i>")
                    }
                    emit("</em>")
                    if (n < count) emit("""<a href="#pic${n+1}">下一张 ›</a>""") else emit("<span></span>")
                    emit("</nav>")
                } else if (image != null) {
                    emit("""<nav class="only">轻触图片查看大图</nav>""")
                }
                emit("</figure>")
            }
            emit("</section>")
        }
        emit("<main><h1>$title</h1>")
        if (text.isNotBlank()) emit("<p>${escape(text)}</p>")
        emit("""<footer><span>小茵记录 · 离线网页</span><a href="${escape(note.identity.sourceUrl)}" rel="noreferrer noopener">查看原笔记 ↗</a></footer></main></article></body></html>""")
        return missing
    }
}
