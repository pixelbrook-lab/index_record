package com.melonhu.indexrecord.ui.search

import com.melonhu.indexrecord.search.SearchMatchSource
import java.net.URI
import java.util.Locale

private val link = Regex("""https?://[^\s<>"'，。；、（）「」《》]+""", RegexOption.IGNORE_CASE)
private val publicKeys = setOf(
    "id", "p", "pid", "tid", "ptid", "mid", "bvid", "aid", "v", "mod", "goto", "status_id", "kz"
)
private val publicValue = Regex("[A-Za-z0-9_-]{1,64}")
private val credentialPath = Regex("""(?i)(?:irread_|irnas_|ird_|github_pat_|ghp_)[a-z0-9_-]{15,}""")

/** No network resolution. Drop account, signature and tracking arguments before even showing a link. */
internal data class PublicLink(val url: String, val platform: String?, val id: String?) {
    val repo: String?
        get() = github.matchEntire(url)?.groupValues?.get(1)?.lowercase(Locale.ROOT)?.removeSuffix(".git")

    fun refersToRepo(content: String): Boolean {
        val expected = repo ?: return false
        return link.findAll(content).any { mention ->
            val path = from(mention.value)?.url?.substringAfter("://")?.lowercase(Locale.ROOT)
                ?.removePrefix("www.")?.substringBefore('?') ?: return@any false
            path == expected || path == "$expected.git" || path.startsWith("$expected/")
        }
    }

    companion object {
        private val github = Regex("""https?://(?:www\.)?(github\.com/[\w-]+/[\w.-]+)""", RegexOption.IGNORE_CASE)
        fun from(text: String): PublicLink? {
            val raw = link.find(text)?.value?.trimEnd('.', ',', ';', ':', '!', '?', ')', ']', '}') ?: return null
            if (raw.length > 2048 || credentialPath.containsMatchIn(raw)) return null
            val uri = runCatching { URI(raw) }.getOrNull() ?: return null
            val host = when (val name = uri.host?.lowercase(Locale.ROOT) ?: return null) {
                "m.bilibili.com", "bilibili.com" -> "www.bilibili.com"
                else -> name
            }
            if (uri.userInfo != null || '.' !in host || host.endsWith(".local") || host.endsWith(".lan")) return null
            val path = uri.rawPath.orEmpty().trimEnd('/')
            val params = uri.rawQuery.orEmpty().split('&').mapNotNull { pair ->
                val key = pair.substringBefore('=')
                val value = pair.substringAfter('=', "")
                if (key in publicKeys && publicValue.matches(value)) key to value else null
            }.toMap().toSortedMap()
            if (path.isEmpty() && params.isEmpty()) return null
            val base = uri.scheme.lowercase(Locale.ROOT) + "://" + host +
                (if (uri.port >= 0) ":${uri.port}" else "") + path
            val query = params.entries.joinToString("&") { "${it.key}=${it.value}" }
            val url = base + if (query.isEmpty()) "" else "?$query"
            val numeric = params.filterValues { value -> value.all { it in '0'..'9' } && value.length <= 24 }
            fun thread(id: String, kind: String) = PublicLink(url, kind, id)
            when (host) {
                "x.com", "twitter.com", "www.x.com", "www.twitter.com", "mobile.twitter.com" ->
                    Regex("""/(?:i/web|[A-Za-z0-9_]+)/status/(\d+)(?:/(?:photo|video)/\d+)?""")
                        .matchEntire(path)?.groupValues?.get(1)?.let { return thread("twitter_status_$it", "twitter") }
                "www.bilibili.com" -> {
                    Regex("""/video/av(\d+)""").matchEntire(path)?.groupValues?.get(1)?.let {
                        return thread("bilibili_video_$it", "bilibili")
                    }
                    if (path.startsWith("/video/") || path.startsWith("/opus/")) return PublicLink(base, null, null)
                }
                "zhihu.com", "www.zhihu.com", "zhuanlan.zhihu.com", "api.zhihu.com" ->
                    Regex("""/(?:question/\d+/|api/v4/|v4/)?(answer|answers|question|pin|p)/(\d+)""")
                        .matchEntire(path)?.destructured?.let { (name, id) ->
                            val role = when (name) {
                                "answers" -> "answer"
                                "p" -> "article"
                                else -> name
                            }
                            return thread("zhihu_${role}_$id", "zhihu")
                        }
                "bbs.saraba1st.com", "stage1st.com", "www.stage1st.com", "bbs.stage1st.com" -> {
                    val tid = Regex("""/(?:2b/)?thread-(\d+)(?:-\d+-\d+)?\.html""")
                        .matchEntire(path)?.groupValues?.get(1) ?: numeric["ptid"] ?: numeric["tid"]
                    if (tid != null) {
                        val pid = numeric["pid"]
                        return thread(if (pid == null) "stage1st_post_$tid" else "stage1st_comment_${tid}_$pid", "stage1st")
                    }
                }
                "tieba.baidu.com", "tieba.baidu.cn" ->
                    Regex("""/p/(\d+)""").matchEntire(path)?.groupValues?.get(1)?.let { tid ->
                        return thread(numeric["pid"]?.let { "tieba_post_$it" } ?: "tieba_thread_$tid", "tieba")
                    }
                "nga.178.com", "bbs.nga.cn", "ngabbs.com" -> {
                    numeric["pid"]?.takeUnless { it == "0" }?.let { return thread("nga_comment_$it", "nga") }
                    numeric["tid"]?.let { return thread("nga_post_$it", "nga") }
                }
                "www.xiaohongshu.com", "xiaohongshu.com" ->
                    Regex("""/(?:explore|discovery/item)/([a-fA-F0-9]{24})""").matchEntire(path)
                        ?.groupValues?.get(1)?.let { return thread("xiaohongshu_note_${it.lowercase()}", "xiaohongshu") }
            }
            return PublicLink(url, null, null)
        }
    }
}

internal fun safeLookupText(raw: String): String =
    credentialPath.replace(link.replace(raw.take(8192)) { PublicLink.from(it.value)?.url.orEmpty() }, "").trim().take(256)

internal fun lookupLines(raw: String): List<String> =
    raw.lineSequence().map { safeLookupText(it).take(80) }.filter { it.count(Char::isLetterOrDigit) >= 3 }
        .distinct().take(8).toList()

/** Keep long versions selectable without breaking a paragraph or a UTF-16 character at the edge. */
internal fun versionBlocks(text: String): List<String> = buildList {
    var start = 0
    while (start < text.length) {
        var end = minOf(start + 1500, text.length)
        if (end < text.length) {
            for (i in end - 1 downTo start + 750) {
                if (text[i] == '\n') {
                    end = i + 1
                    break
                }
            }
            if (text[end - 1].isHighSurrogate()) end--
        }
        add(text.substring(start, end))
        start = end
    }
}

internal fun warmSources(
    selected: Set<SearchMatchSource>, allowed: Set<String>?, localOnly: Boolean, remote: Boolean,
    supported: Boolean, foregroundOnline: Boolean = true
): List<String> {
    if (localOnly || !remote || !supported || !foregroundOnline) return emptyList()
    return listOf(SearchMatchSource.TEXT_SEMANTIC, SearchMatchSource.IMAGE_VISUAL)
        .filter { it in selected && (allowed == null || it.name in allowed) }
        .map { it.name }
}
