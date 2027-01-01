package com.melonhu.indexrecord.share

import com.melonhu.indexrecord.data.PlatformCatalog
import com.melonhu.indexrecord.data.model.*
import com.melonhu.indexrecord.markdown.*
import com.melonhu.indexrecord.presentation.SourceLinkMode
import com.melonhu.indexrecord.presentation.recordBodyPresentation
import com.melonhu.indexrecord.presentation.recordHeaderPresentation
import com.melonhu.indexrecord.presentation.resolveRecordSourceLink
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.Jsoup

/** Build a public permalink, never copy the captured request's query or redirect target. */
internal object ArchiveUrlSanitizer {
    private val hosts = setOf(
        "saraba1st.com", "stage1st.com", "nga.cn", "ngabbs.com", "178.com", "tieba.baidu.com",
        "zhihu.com", "bilibili.com", "weibo.cn", "weibo.com", "xiaohongshu.com", "x.com",
        "twitter.com", "reddit.com", "douban.com", "coolapk.com", "hupu.com", "xiaoheihe.cn",
        "threads.net", "threads.com", "bsky.app", "music.163.com"
    )
    private val location = Regex("[0-9]{1,24}")
    private val controls = Regex("""[\u0000-\u0008\u000b-\u001f\u007f\u202a-\u202e\u2066-\u2069]""")
    private val urls = Regex("""(?i)(?:https?://|//(?=[a-z0-9.-]+\.)|www\.)[^\s<>"'，。！？；、【】（）]+""")
    private val authLine = Regex("""(?im)\b(?:authorization|proxy-authorization|cookie|set-cookie)\s*[:=][^\n]*""")
    private val secret = Regex("""(?i)\b(?:bearer\s+|(?:\w*token|password|passwd|api_key|sessionid|cookie|secret|sid)\s*=\s*)[^\s&，。；]+""")
    private val privateQuery = Regex("""(?i)(?:\?|%3f)[^?\s，。！？；、]{0,160}?(?:=|%3d)[^\s，。！？；、]*""")
    private val badPath = Regex("""(?i)(?:^|/)(?:api|graphql|oauth|auth|login|session|account|appview|token|redirect)(?:/|$)|[%;@\\?=]""")

    private fun parse(raw: String): HttpUrl? {
        if (raw.length !in 1..4096 || raw.any { it <= ' ' || it == '\\' || it == '\u007f' }) return null
        val u = (if (raw.startsWith("//")) "https:$raw" else raw).toHttpUrlOrNull() ?: return null
        return u.takeIf { u.username.isEmpty() && u.password.isEmpty() }
    }

    /** Keep signed keys internal to cache lookup. Nothing from a media URL is emitted. */
    fun imageKey(raw: String) = parse(raw.trim())?.newBuilder()?.fragment(null)?.build()?.toString()

    fun sanitize(raw: String, source: Boolean = false): String? {
        val url = parse(raw.trim()) ?: return null
        val host = url.host
        if (host.startsWith("api.") || host.startsWith("grpc.") || host.startsWith("frodo.") ||
            !host.contains('.') || host.last().isDigit() || host.endsWith(".local") || host.endsWith(".lan") ||
            url.port != HttpUrl.defaultPort(url.scheme) || badPath.containsMatchIn(url.encodedPath)) return null
        if (source && hosts.none { host == it || host.endsWith(".$it") }) return null
        val clean = url.newBuilder().query(null).fragment(null)
        fun keep(vararg names: String) {
            for (name in names) url.queryParameter(name)?.takeIf(location::matches)?.let {
                clean.addQueryParameter(name, it)
            }
        }
        when {
            url.encodedPath.endsWith("/forum.php") && (host.endsWith(".saraba1st.com") || host.endsWith(".stage1st.com")) -> {
                val mod = url.queryParameter("mod")
                if (mod == "redirect" && url.queryParameter("goto") == "findpost") {
                    clean.addQueryParameter("mod", mod).addQueryParameter("goto", "findpost")
                } else if (mod == "viewthread") clean.addQueryParameter("mod", mod)
                keep("tid", "ptid", "pid")
            }
            url.encodedPath == "/read.php" &&
                (host == "nga.cn" || host.endsWith(".nga.cn") || host == "ngabbs.com" || host.endsWith(".ngabbs.com") ||
                 host == "nga.178.com") -> keep("tid", "pid")
            host == "tieba.baidu.com" && url.encodedPath.startsWith("/p/") -> {
                keep("pid", "cid")
                clean.fragment(url.fragment?.takeIf(location::matches))
            }
            host == "m.weibo.cn" && url.encodedPath.startsWith("/detail/") -> keep("cid")
            host == "music.163.com" -> keep("id")
        }
        return clean.build().toString()
    }

    fun publicSource(record: RecordContent): String {
        val link = resolveRecordSourceLink(record)
        val raw = if (link?.mode == SourceLinkMode.APP_SCHEME) link.fallbackBrowserUrl else link?.url
        return raw?.let { sanitize(it, source = true) }.orEmpty()
    }

    /** URLs can also appear as visible link labels, code, titles and footnotes. */
    fun text(value: String): String {
        val plain = controls.replace(value, "")
        val stripped = urls.replace(plain) {
            val url = it.value.let { raw -> if (raw.startsWith("www.", true)) "https://$raw" else raw }
            sanitize(url)?.substringBefore('?') ?: "[链接已省略]"
        }
        return secret.replace(authLine.replace(privateQuery.replace(stripped, ""), "[已隐藏]"), "[已隐藏]")
    }
}

internal data class ArchiveShareDoc(
    val platformLabel: String, val typeLabel: String, val floorLabel: String?,
    val title: String, val author: String, val sourceUrl: String, val captureTime: Long, val publishTime: Long,
    val document: MdDocument, val imageUrls: List<String>, val totalImageSlots: Int, val textLength: Int,
    val fileName: String, val notice: String, val historical: Boolean
) {
    companion object {
        const val MAX_IMAGES = 60
        private const val REMOVE = "script,style,iframe,object,embed,applet,svg,canvas,audio,video,source,track," +
            "noscript,template,button,input,textarea,select,form,nav,aside,footer,header," +
            ".Comments,.CommentList,.ContentItem-actions,.Recommendations,.Adblock,.AuthorInfo,[hidden]"
        private val invalidName = Regex("""[\p{Cntrl}\p{Cf}\\/:*?"<>|\s]+""")

        fun hasShareableContent(record: RecordContent): Boolean = record.content.isNotBlank() ||
            record.title.isNotBlank() || recordHeaderPresentation(record).titleImage.isNotBlank() ||
            (RecordBodyFormat.entries.any { it.storageValue == record.contentFormat } &&
                recordBodyPresentation(record).images.any(String::isNotBlank))

        fun fromRecord(record: RecordContent, historical: Boolean = false): ArchiveShareDoc {
            require(record.content.length <= 3_145_728 && record.content.toByteArray().size <= 3_145_728) {
                "正文超过 3 MiB，无法导出"
            }
            val label = ArchiveUrlSanitizer.text(PlatformCatalog.displayName(record.platform)).take(60)
            val type = ArchiveUrlSanitizer.text(PlatformCatalog.typeLabel(record.platform, record.recordType)).take(60)
            val tieba = if (record.platform == "tieba") TiebaMetadata(record.extraMetadata) else null
            val floor = record.floorNumber()?.let {
                val sub = tieba?.subFloorNumber?.takeIf { n -> n > 0 }
                when {
                    record.platform == "nga" && it == 0L -> "主楼"
                    tieba != null && record.recordType == "comment" -> "第 $it 楼 · 楼中楼" + (sub?.let { n -> " #$n" } ?: "")
                    else -> "第 $it 楼"
                }
            }
            val fallback = tieba?.threadTitle.orEmpty().ifBlank { "$label · $type" } + (floor?.let { "（$it）" } ?: "")
            fun caption(s: String) = ArchiveUrlSanitizer.text(s).replace(Regex("\\s+"), " ").trim()
            val title = caption(record.title).ifBlank { caption(fallback) }.take(320)
            val author = caption(record.authorName).take(100).ifBlank { "作者未知" }
            val body = if (RecordBodyFormat.entries.any { it.storageValue == record.contentFormat })
                recordBodyPresentation(record) else null
            val doc = when (body?.contentFormat) {
                null -> contentToMdAst(record.content, MarkdownContentFormat.PLAIN_TEXT)
                MarkdownContentFormat.HTML -> {
                    val root = Jsoup.parseBodyFragment(body.content).body()
                    root.select(REMOVE).remove()
                    val elements = root.allElements
                    require(elements.size <= 12_000 && elements.all { it.parents().size <= 96 }) { "内容层级过深，无法导出" }
                    htmlToMdAst(root.html())
                }
                else -> contentToMdAst(body.content, body.contentFormat, body.enableMath)
            }
            val cover = recordHeaderPresentation(record).titleImage.trim()
            val media = mutableListOf<String>()
            var remaining = 12_000
            fun visit(node: MdNode, depth: Int) {
                require(depth <= 96 && --remaining >= 0) { "内容结构过大，无法导出" }
                if (node is MdImage) media.add(node.url)
                if (node is MdGif) media.add(node.url)
                node.children.forEach { visit(it, depth + 1) }
            }
            visit(doc, 0)
            val seen = media.toMutableSet()
            val extras = body?.images.orEmpty()
            if (cover.isNotEmpty() && cover !in extras && seen.add(cover)) {
                doc.children.add(0, MdImage(cover))
                media.add(0, cover)
            }
            extras.forEach { if (it.isNotBlank() && seen.add(it)) {
                doc.appendChild(MdImage(it))
                media.add(it)
            } }
            val text = doc.toPlainText()
            require(text.isNotBlank() || media.isNotEmpty() || record.title.isNotBlank()) { "未收录可分享的正文或配图" }
            val notice = if (record.platform == "zhihu" && record.recordType == "answer") when (record.zhihuBody()) {
                ZhihuBody.EXCERPT -> "本次仅收录了回答摘要"
                ZhihuBody.PARTIAL -> "本次收录的回答未展开完整"
                ZhihuBody.UNKNOWN -> "回答完整性未知，仅展示此次收录"
                ZhihuBody.BODY -> ""
            } else ""
            val images = media.mapNotNull(ArchiveUrlSanitizer::imageKey).distinct().take(MAX_IMAGES)
            val base = invalidName.replace(title.replace("..", ""), " ").trim(' ', '.').ifBlank { "小茵分享" }
            val end = base.offsetByCodePoints(0, minOf(48, base.codePointCount(0, base.length)))
            return ArchiveShareDoc(
                label, type, floor, title, author, ArchiveUrlSanitizer.publicSource(record),
                record.captureTime, record.publishTime, doc, images, media.size, text.length,
                base.substring(0, end).trim(' ', '.') + ".html", notice, historical
            )
        }
    }
}
