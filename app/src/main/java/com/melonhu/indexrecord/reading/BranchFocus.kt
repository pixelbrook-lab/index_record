package com.melonhu.indexrecord.reading

import com.google.gson.JsonObject
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.nas.NasReadingTransport
import com.melonhu.indexrecord.nas.NasSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The remote index knows exact reply/quote edges. A listing never submits a visit. */
internal data class BranchQuery(
    val target: RecordIdentity? = null,
    val topic: Boolean = false,
    val mode: String = "all",
    val filter: String = "all",
    val since: Long = 0,
    val page: Int = 0
) {
    val path get() = if (target == null) "branches" else "branches/view"
    val params get() = buildMap {
        put("page", page.toString())
        put("size", "30")
        if (target != null) {
            put("platform", target.platform)
            put("platformId", target.contentId)
            put("scope", if (topic) "topic" else "branch")
            put("mode", mode)
            put("filterBy", filter)
            put("since", since.toString())
        }
    }
}

internal data class BranchRow(
    val identity: RecordIdentity,
    val title: String,
    val author: String,
    val excerpt: String,
    val floor: Long?,
    val stamp: Long,
    val followedAt: Long,
    val stored: Boolean,
    val fresh: Int,
    val late: Int,
    val kind: String,
    val relation: String,
    val owner: Boolean,
    val images: Boolean,
    val links: Boolean,
    val versions: Boolean
)

internal data class BranchSummary(
    val followedAt: Long,
    val text: String,
    val ownerKnown: Boolean,
    val count: Int,
    val fresh: Int,
    val late: Int,
    val images: Int,
    val links: Int,
    val owner: Int,
    val versions: Int,
    val anchorVersions: Boolean
)

internal data class BranchPage(
    val items: List<BranchRow>, val summary: BranchSummary?, val total: Int, val size: Int
)

internal object BranchFocus {
    private fun JsonObject.text(field: String) = get(field)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
    private fun JsonObject.flag(field: String) = get(field)?.asBoolean == true
    private fun JsonObject.count(field: String) = get(field)?.asInt ?: 0
    private fun JsonObject.time(field: String) = get(field)?.asLong ?: 0L
    private fun JsonObject.key(): RecordIdentity {
        val platform = text("platform")
        val id = text("platformId")
        require(platform in setOf("stage1st", "nga", "tieba", "zhihu", "bilibili", "twitter") &&
            TopicRef.idFor(platform, id))
        return RecordIdentity.of(platform, id)
    }

    internal fun parse(archive: String, query: BranchQuery, data: JsonObject): BranchPage {
        require(archive.isNotBlank() && archive != DEVICE_SHELF &&
            data.flag("ok") && data.text("archiveId") == archive && data.count("page") == query.page)
        val summary = query.target?.let { key ->
            require(data.key() == key && data.text("scope") == query.params["scope"])
            val anchor = data.getAsJsonObject("anchor")
            val stats = data.getAsJsonObject("summary")
            BranchSummary(
                data.time("followedAt"), anchor.text("excerpt").ifBlank { anchor.text("title") },
                data.flag("ownerKnown"), stats.count("count"), stats.count("new"), stats.count("late"),
                stats.count("images"), stats.count("links"), stats.count("author"),
                stats.count("versions"), stats.flag("anchorVersions")
            )
        }
        val size = data.count("size")
        val items = data.getAsJsonArray("items")
        require(size in 1..80 && items.size() <= size)
        val rows = items.map {
            val row = it.asJsonObject
            val identity = row.key()
            require(query.target == null || query.target.platform == identity.platform)
            BranchRow(
                identity, row.text("title"), row.text("author"), row.text("excerpt"),
                row["floor"]?.takeIf { floor -> floor.isJsonPrimitive }?.asLong,
                row.time("captureTime"), row.time("followedAt"), query.target != null || row.flag("stored"),
                row.count("newCount"), row.count("lateCount"), row.text("kind"), row.text("relation"),
                row.flag("owner"), row.flag("images"), row.flag("links"), row.flag("versions")
            )
        }
        require(rows.distinctBy { it.identity }.size == rows.size)
        return BranchPage(rows, summary, data.count("total"), size)
    }

    suspend fun read(access: ShelfAccess, query: BranchQuery) = withContext(Dispatchers.IO) {
        require(access.connected && access.branches)
        val data = NasReadingTransport.get(NasSettings.current(), query.path, query.params, access.archive)
        parse(access.archive, query, data)
    }

    suspend fun toggle(access: ShelfAccess, identity: RecordIdentity, followedAt: Long) {
        require(access.connected && access.branches)
        val payload = JsonObject().apply {
            addProperty("platform", identity.platform)
            addProperty("platformId", identity.contentId)
            addProperty("followed", followedAt == 0L)
            addProperty("expectedFollowedAt", followedAt)
        }
        val data = NasReadingTransport.put(NasSettings.current(), "branches", payload, access.archive)
        require(data.flag("ok") && data.text("archiveId") == access.archive &&
            data.flag("followed") == (followedAt == 0L))
    }
}
