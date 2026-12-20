package com.melonhu.indexrecord.share

import com.melonhu.indexrecord.data.model.RecordContent
import com.melonhu.indexrecord.data.model.XiaohongshuNote
import com.melonhu.indexrecord.data.model.xiaohongshuNote
import com.melonhu.indexrecord.presentation.recordBodyPresentation
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Explicit projection for sharing. Never pass raw metadata, comments or a signed note link to the reader. */
internal data class XhsNote(
    val identity: XiaohongshuNote,
    val title: String,
    val author: String,
    val text: String,
    val images: List<String>
) {
    init {
        require(images.size <= 100 && text.length <= 200_000) { "这篇笔记太大，暂时无法导出" }
        require(text.isNotBlank() || images.isNotEmpty()) { "还没有收录这篇笔记的正文或图片" }
    }

    val filename: String
        get() {
            val stem = title.replace(Regex("""[\p{Cntrl}\p{Cf}\\/:*?"<>|]"""), " ").trim().trim('.')
            val cut = stem.offsetByCodePoints(0, stem.codePointCount(0, stem.length).coerceAtMost(48))
            return stem.take(cut).trim().ifBlank { "小红书笔记" } + ".html"
        }

    companion object {
        fun from(record: RecordContent): XhsNote {
            require(record.platform == "xiaohongshu" && record.recordType == "image_note") {
                "目前只支持小红书图文笔记"
            }
            val id = requireNotNull(record.xiaohongshuNote()) { "笔记编号不一致，已停止排版" }
            val body = recordBodyPresentation(record)
            return XhsNote(
                id,
                record.title.trim().take(320).ifBlank { "小红书笔记" },
                record.authorName.trim().take(100),
                body.content,
                body.images.map { photoUrl(it).orEmpty() }
            )
        }

        // Signed image URLs stay in the phone's temporary workspace, never in the HTML.
        fun photoUrl(raw: String): String? {
            val url = webUrl(if (raw.startsWith("//")) "https:$raw" else raw) ?: return null
            if (url.host != "xhscdn.com" && !url.host.endsWith(".xhscdn.com") &&
                url.host != "ci.xiaohongshu.com") return null
            return url.toString()
        }
    }
}

private fun webUrl(raw: String): HttpUrl? {
    if (raw.length !in 1..4096 || raw.any { it <= ' ' || it == '\\' }) return null
    val url = raw.toHttpUrlOrNull() ?: return null
    if (url.username.isNotEmpty() || url.password.isNotEmpty() ||
        url.port != (if (url.isHttps) 443 else 80)) return null
    return url.newBuilder().scheme("https").port(443).fragment(null).build()
}

/** Match the shared URL, never a title or the most recently seen feed item. */
internal sealed interface XhsLink {
    data class Direct(val note: XiaohongshuNote) : XhsLink
    data class Short(val url: String) : XhsLink

    companion object {
        private val urlInText = Regex("""https?://[^\s\p{Z}<>"'，。！？；、）】》]+""", RegexOption.IGNORE_CASE)
        private val shortCode = Regex("""/(?:[oa]/)?[a-zA-Z0-9_-]{3,100}/?""")
        private val notePath = Regex("""/(?:explore|discovery/item|user/profile/[a-zA-Z0-9-]+)/([a-zA-Z0-9-]{1,80})/?""")

        fun fromText(text: String): XhsLink? {
            if (text.length !in 1..16_384) return null
            val links = urlInText.findAll(text).mapNotNull {
                fromUrl(it.value.trimEnd('.', ',', '!', ';', ')', ']', '}'))
            }.distinct().take(2).toList()
            return links.singleOrNull()
        }

        fun fromUrl(raw: String): XhsLink? {
            val url = webUrl(raw) ?: return null
            return when (url.host) {
                "xhslink.com", "www.xhslink.com" ->
                    if (shortCode.matches(url.encodedPath)) Short(url.newBuilder().query(null).build().toString()) else null
                "www.xiaohongshu.com", "xiaohongshu.com", "m.xiaohongshu.com" -> {
                    val id = notePath.matchEntire(url.encodedPath)?.groupValues?.get(1) ?: return null
                    XiaohongshuNote.parse(id)?.let(::Direct)
                }
                else -> null
            }
        }
    }
}

internal enum class XhsQuality(val label: String, val maxWidth: Int, val maxPixels: Int, val jpeg: Int) {
    ORIGINAL("原图", 4096, 10_000_000, 96),
    HIGH("高清", 2160, 6_000_000, 90),
    COMPACT("适合转发", 1280, 2_500_000, 78);

    /** Long screenshots may be taller than a landscape image is wide. */
    fun size(width: Int, height: Int): Pair<Int, Int> {
        require(width > 0 && height > 0)
        val factor = minOf(
            1.0, maxWidth.toDouble() / width, 12288.0 / height,
            kotlin.math.sqrt(maxPixels.toDouble() / width / height)
        )
        return maxOf(1, (width * factor).toInt()) to maxOf(1, (height * factor).toInt())
    }
}

internal data class XhsOptions(
    val selected: Set<Int>,
    val includeText: Boolean,
    val quality: XhsQuality
) {
    fun positions(note: XhsNote) = note.images.indices.filter { it in selected }
    fun hasText(note: XhsNote) = includeText && note.text.isNotBlank()
    fun validFor(note: XhsNote) = hasText(note) || positions(note).isNotEmpty()

    companion object {
        fun all(note: XhsNote) = XhsOptions(note.images.indices.toSet(), note.text.isNotBlank(), XhsQuality.HIGH)
    }
}
