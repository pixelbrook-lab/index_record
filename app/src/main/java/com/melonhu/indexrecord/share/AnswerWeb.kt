package com.melonhu.indexrecord.share

import java.io.File
import com.melonhu.indexrecord.data.model.ZhihuBody
import com.melonhu.indexrecord.share.OfflineHtml.escape as esc
import com.melonhu.indexrecord.share.OfflineHtml.base64
import java.io.OutputStream
import java.util.Base64

/** Independent, responsive article. Only text and locally embedded image bytes reach the reader. */
internal object AnswerWeb {
    private const val CSS = """
:root{color-scheme:light dark;--paper:#fff;--ink:#232c38;--title:#141e2c;--faint:#627182;--rule:#e3e8ed;--blue:#245e9d;--tint:#f3f7fa}
@media(prefers-color-scheme:dark){:root{--paper:#15181d;--ink:#dce1e7;--title:#f2f5fa;--faint:#a4b1bf;--rule:#343c46;--blue:#9dc9fb;--tint:#202833}}
*{box-sizing:border-box}
html{background:var(--paper);color:var(--ink);-webkit-text-size-adjust:100%;text-size-adjust:100%}
body{margin:0;font:17px/1.87 -apple-system,BlinkMacSystemFont,"PingFang SC","Microsoft Yahei",system-ui,sans-serif}
article{width:min(100%,750px);padding:28px clamp(18px,5.5vw,42px) 52px;margin:auto;overflow-wrap:anywhere}
header{border-bottom:1px solid var(--rule);padding-bottom:19px;margin-bottom:23px}
.kicker{color:var(--blue);font-size:13px;letter-spacing:.06em;font-weight:600}
.kicker:before{content:'';display:inline-block;background:var(--blue);width:3px;height:13px;vertical-align:-1px;border-radius:3px;margin-right:8px}
h1,h2,strong{color:var(--title);font-weight:650}
h1{font-size:clamp(24px,6vw,33px);line-height:1.42;margin:12px 0 0;letter-spacing:.01em}
.by{margin-top:14px;color:var(--faint);font-size:15px;line-height:1.5}
.by b{font-weight:550;color:var(--ink)}
p,h2,blockquote,pre{white-space:pre-wrap}
p{margin:0 0 1.05em}
h2{font-size:1.18em;line-height:1.5;margin:1.7em 0 .78em}
figure{margin:1.2em auto 1.35em}
figure img{display:block;max-width:100%;height:auto;margin:0 auto;border-radius:6px}
figcaption,.note{font-size:14px;line-height:1.65;color:var(--faint)}
figcaption{text-align:center;margin-top:9px}
blockquote{margin:1em 0;padding:10px 16px;border-left:3px solid var(--blue);font-size:.95em;background:var(--tint)}
pre{font:14px/1.65 ui-monospace,monospace;padding:13px 16px;background:var(--tint);border-radius:8px}
hr{border:0;border-top:1px solid var(--rule);margin:1.8em 0}
.equation{text-align:center}
.math{display:inline-block;vertical-align:middle;max-width:100%;height:auto;background:#fff;border-radius:2px}
footer{border-top:1px solid var(--rule);padding-top:18px;margin-top:30px;font-size:13px;color:var(--faint)}
nav{margin-top:18px}
nav ol{padding-left:1.6em;margin:10px 0 0}
nav li{padding:4px 0}
nav li::marker{color:var(--faint)}
nav a,footer a,.chapter-meta a,.back a{color:var(--blue);text-decoration:none}
.chapter{scroll-margin-top:24px}
.chapter+.chapter{border-top:1px solid var(--rule);margin-top:36px;padding-top:28px}
.chapter>h2:first-child{font-size:1.32em;margin:0}
.chapter-meta,.back{font-size:14px;line-height:1.65;color:var(--faint)}
.chapter-meta{margin:6px 0 22px}
.back{margin-top:22px;text-align:right}
@media(min-width:720px){body{font-size:18px}article{padding-top:50px}}
"""
    data class FormulaImage(val bytes:ByteArray,val width:Int)
    data class Counts(val missing:Int,val mathFallbacks:Int,val overLimit:Int = 0)

    fun write(
        clip:AnswerClip, images:Map<String,File>,out:OutputStream,
        mime:(File)->String?,equation:(String,Boolean)->FormulaImage?,active:()->Unit
    ):Counts {
        fun emit(text:String) {out.write(text.toByteArray())}
        val label = when {
            clip.isBook -> "知乎 · 同题回答 " + clip.chapters.size + " 篇"
            clip.isSelection -> "知乎 · 回答节选"
            else -> "知乎回答"
        }
        emit("""<!doctype html><html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover"><meta name="referrer" content="no-referrer"><meta http-equiv="Content-Security-Policy" content="default-src 'none'; img-src data:; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'"><title>${esc(clip.title)}</title><style>$CSS</style></head><body><article><header id="contents"><div class="kicker">$label</div><h1>${esc(clip.title)}</h1>""")
        if(clip.author.isNotBlank())emit("""<div class="by">作者　<b>${esc(clip.author)}</b></div>""")
        if (clip.isBook) {
            emit("""<nav aria-label="回答目录"><ol>""")
            clip.chapters.forEachIndexed { index, chapter ->
                require(chapter.body.canShareAsAnswer && chapter.source.isNotEmpty() &&
                    AnswerClip.cleanSource(chapter.source) == chapter.source)
                emit("""<li><a href="#answer-${index + 1}">${esc(chapter.author.ifBlank { "未记录作者" })}</a></li>""")
            }
            emit("</ol></nav>")
        } else {
            require(clip.bodyState.canShareAsAnswer)
            if (clip.hasUnknownBody) emit("""<div class="note">此份记录的正文完整性未知</div>""")
        }
        emit("</header><main>")
        var missing=0
        var overLimit=0
        var fallback=0
        var embedded=0L
        fun endChapter() = emit("""<div class="back"><a href="#contents">回到目录 ↑</a></div></section>""")
        var chapterIndex = 0
        for((index,part) in clip.blocks.withIndex()) {
            active()
            val chapter = clip.chapters.getOrNull(chapterIndex)
            if (chapter != null && chapter.start == index) {
                if (chapterIndex > 0) endChapter()
                chapterIndex++
                val author = esc(chapter.author.ifBlank { "未记录作者" })
                emit("""<section class="chapter" id="answer-$chapterIndex"><h2>$author</h2>""")
                emit("""<div class="chapter-meta">第 $chapterIndex 篇 · <a href="${esc(chapter.source)}" rel="noreferrer noopener">查看知乎原文 ↗</a>""")
                if (chapter.body == ZhihuBody.UNKNOWN) emit(" · 正文完整性未知")
                emit("</div>")
            }
            when(part){
                is AnswerClip.Paragraph -> {
                    val tag=when(part.kind){
                        AnswerClip.Kind.HEADING->"h2"
                        AnswerClip.Kind.QUOTE->"blockquote"
                        AnswerClip.Kind.CODE->"pre"
                        else->"p"
                    }
                    val extra=when(part.kind){
                        AnswerClip.Kind.NOTE->" class=\"note\""
                        AnswerClip.Kind.EQUATION->" class=\"equation\""
                        else->""
                    }
                    emit("<$tag$extra>")
                    for(run in part.runs){
                        val text=esc(run.value)
                        if(run.math){
                            val image=equation(run.value,part.kind==AnswerClip.Kind.EQUATION)
                            if(image!=null && embedded+image.bytes.size<=64L*1024*1024){
                                embedded+=image.bytes.size
                                emit("""<img class="math" width="${image.width}" alt="$text" src="data:image/png;base64,${Base64.getEncoder().encodeToString(image.bytes)}">""")
                            }else{fallback++;emit("<code>$text</code>")}
                        }else if(run.bold)emit("<strong>$text</strong>") else emit(text)
                    }
                    emit("</$tag>\n")
                }
                is AnswerClip.Photo -> {
                    if (part.url !in clip.imageUrls) {
                        overLimit++
                        emit("""<p class="note">${AnswerClip.PHOTO_LIMIT_NOTICE}</p>""")
                        continue
                    }
                    val file=images[part.url]
                    val type=file?.let(mime)
                    if(file!=null && type in setOf("image/jpeg","image/png","image/gif","image/webp") &&
                        embedded+file.length()<=64L*1024*1024){
                        embedded+=file.length()
                        val caption=part.caption.trim().takeUnless { it.contains("://") }.orEmpty()
                        emit("<figure><img alt=\"${esc(caption)}\" src=\"data:$type;base64,")
                        base64(out,file)
                        emit("\">")
                        if(caption.isNotBlank()&&caption!="图片")emit("<figcaption>${esc(caption)}</figcaption>")
                        emit("</figure>\n")
                    }else{
                        missing++
                        emit("""<p class="note">〔配图未能加载〕</p>""")
                    }
                }
                AnswerClip.Rule->emit("<hr>")
            }
        }
        if (clip.isBook) {
            require(chapterIndex == clip.chapters.size)
            endChapter()
        }
        emit("</main>")
        if(clip.source.matches(Regex("https://www[.]zhihu[.]com/answer/[0-9]{1,25}")))
            emit("""<footer>来源　<a href="${esc(clip.source)}" rel="noreferrer noopener">查看知乎原文 ↗</a></footer>""")
        emit("</article></body></html>")
        return Counts(missing,fallback,overLimit)
    }
}
