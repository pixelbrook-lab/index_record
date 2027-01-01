package com.melonhu.indexrecord.ui.research

import com.google.gson.JsonObject
import java.net.URI

internal enum class ProjectState(val wire: String, val label: String) {
    NONE("none", "未标记"), TRY("try", "待体验"), DEPLOYED("deployed", "已部署"),
    USING("using", "长期使用"), RETIRED("retired", "已弃用"), ALTERNATIVE("alternative", "有替代品")
}

internal enum class AssetCategory(val wire: String, val label: String) {
    GITHUB("github", "GitHub"), CODE("code", "其他代码"), DOCKER("docker", "容器"),
    MODEL("model", "模型"), PAPER("paper", "论文"), FILE("file", "文件"), CLOUD("cloud", "网盘"),
    VIDEO("video", "视频"), WEB("web", "其他网页")
}

internal data class ResearchRef(
    val platform: String, val platformId: String, val title: String, val author: String,
    val excerpt: String, val captureTime: Long, val opens: Int, val days: Int
) {
    val canOpen get() = platform.isNotBlank() && platformId.isNotBlank()
}

internal data class ResearchProject(
    val repo: String, val url: String, val state: String, val purpose: String,
    val firstSeen: Long, val lastSeen: Long, val sourceCount: Int, val sources: List<ResearchRef>
)

internal data class ResearchCollection(
    val id: Long, val name: String, val keyword: String, val pinned: Int, val mcpAllowed: Boolean
)

internal fun JsonObject.str(k: String) = get(k)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
internal fun JsonObject.num(k: String) = str(k).toIntOrNull() ?: 0
internal fun JsonObject.flag(k: String) = str(k) == "true"
internal fun JsonObject.rows(k: String = "items"): List<JsonObject> =
    getAsJsonArray(k).map { it.asJsonObject }

internal object ResearchJson {
    fun source(o: JsonObject) = ResearchRef(
        o.str("platform"), o.str("platformId"), o.str("title"), o.str("author"),
        o.str("excerpt"), o.str("captureTime").toLongOrNull() ?: 0L, o.num("opens"), o.num("days")
    )
    fun project(o: JsonObject) = ResearchProject(
        o.str("repo"), o.str("url"), o.str("state"), o.str("purpose"),
        o.str("firstSeen").toLongOrNull() ?: 0L, o.str("lastSeen").toLongOrNull() ?: 0L,
        o.num("sourceCount"), o.rows("sources").map(::source)
    )
    fun folder(o: JsonObject) = ResearchCollection(
        o.str("id").toLong().also { require(it > 0) }, o.str("name"), o.str("keyword"),
        o.num("pinned"), o.flag("mcpAllowed")
    )
    fun upsert(current: ResearchCollection?, name: String, keyword: String, allow: Boolean) = JsonObject().apply {
        require(name.isNotBlank() && name.length <= 48 && validKeywords(keyword))
        current?.let { addProperty("id", it.id) }
        addProperty("name", name.trim())
        addProperty("keyword", keyword.trim())
        // Preserve a concurrent permission change on another device when only the name changed.
        if (current?.mcpAllowed != allow) addProperty("mcpAllowed", allow)
    }
    fun pin(platform: String, platformId: String, pinned: Boolean) = JsonObject().apply {
        require(platform.isNotBlank() && platformId.isNotBlank())
        addProperty("platform", platform)
        addProperty("platformId", platformId)
        addProperty("pinned", pinned)
    }
    fun validKeywords(s: String) = s.length <= 120 && (s.isBlank() ||
        s.split(',', '，', '、').map { it.trim() }.filter { it.isNotBlank() }.distinct().size in 1..5)

    fun browserUrl(value: String): String? = runCatching {
        val u = URI(value)
        value.takeIf { u.scheme in setOf("https", "http") && !u.host.isNullOrBlank() && u.rawUserInfo == null }
    }.getOrNull()
}
