package com.melonhu.indexrecord.ui.search

import com.google.gson.JsonObject
import com.melonhu.indexrecord.ObjectBox
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.data.model.RecordSnapshot
import com.melonhu.indexrecord.data.model.RecordSnapshot_
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.UniversalRecord_
import com.melonhu.indexrecord.data.model.bodyPlainText
import com.melonhu.indexrecord.data.model.toRecord
import com.melonhu.indexrecord.nas.NasConfigSnapshot
import com.melonhu.indexrecord.nas.NasSearchAccess
import com.melonhu.indexrecord.nas.NasSettings
import com.melonhu.indexrecord.nas.NasSyncManager
import com.melonhu.indexrecord.nas.sameArchiveConfig
import io.objectbox.query.QueryBuilder.StringOrder.CASE_INSENSITIVE
import io.objectbox.query.QueryBuilder.StringOrder.CASE_SENSITIVE
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal data class HistoricalHit(
    val id: Long,
    val key: String,
    val local: Boolean
)

internal data class LookupHit(
    val platform: String,
    val platformId: String,
    val title: String,
    val label: String,
    val time: Long,
    val excerpt: String,
    val author: String = "",
    val record: UniversalRecord? = null,
    val history: HistoricalHit? = null,
    val preview: ByteArray? = null
)

internal data class LookupPage(
    val rows: List<LookupHit>,
    val more: Boolean = false,
    val notice: String = "",
    val nextLocalId: Long = 0L
)

internal data class TextVersion(
    val hit: LookupHit,
    val title: String,
    val text: String,
    val offset: Int? = null
)

private fun JsonObject.str(key: String) = get(key)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()

private fun JsonObject.hit(label: String, history: HistoricalHit? = null) = LookupHit(
    str("platform"), str("platformId"), str("title"), label,
    str("time").toLongOrNull() ?: 0L, str("excerpt"), str("author"), history = history
)

internal fun parseLookupPage(obj: JsonObject, mode: LookupMode): LookupPage {
    val rows = buildList {
        for (member in obj.getAsJsonArray("items")?.toList().orEmpty()) {
            val item = member.asJsonObject
            when (mode) {
                LookupMode.IMAGE -> {
                    val label = when (item.str("kind")) {
                        "exact" -> "相同文件"
                        "near" -> "近似图片"
                        "visual" -> "相似画面"
                        else -> continue
                    }
                    val bytes = item.str("preview").takeIf { it.length in 1..65_536 }?.let {
                        runCatching { Base64.getDecoder().decode(it) }.getOrNull()
                    }
                    for (src in item.getAsJsonArray("sources")?.toList().orEmpty()) {
                        add(src.asJsonObject.hit(label).copy(preview = bytes))
                    }
                }
                LookupMode.VERSIONS -> {
                    val version = HistoricalHit(item["id"].asLong, item.str("digest"), local = false)
                    add(item.hit("NAS 历史正文", version))
                }
                LookupMode.POST -> add(item.hit(when (item.str("kind")) {
                    "mention" -> "提到此链接"
                    "repository" -> "提到这个仓库"
                    else -> "原帖链接"
                }))
            }
        }
    }.filter { it.platform.isNotBlank() && it.platformId.isNotBlank() }
    return LookupPage(
        rows.distinctBy { Triple(it.platform, it.platformId, it.history) },
        obj["more"]?.asBoolean ?: false,
        obj.str("notice")
    )
}

/** Enforce the library that was in use when this results list was created, including pagination. */
internal class LookupRemote(private val cfg: NasConfigSnapshot, private val archive: String) {
    private fun checkLibrary() {
        val current = NasSettings.current()
        check(current.usesRemoteSearch && current.sameArchiveConfig(cfg) &&
            NasSearchAccess.allowed(cfg) && NasSearchAccess.header(cfg) == archive)
    }

    suspend fun search(
        mode: LookupMode, query: String, photo: LookupPhoto? = null, offset: Int = 0, visual: Boolean = false
    ): LookupPage {
        checkLibrary()
        val client = NasSyncManager.apiClient
        val response = when (mode) {
            LookupMode.VERSIONS -> client.archiveLookup(cfg, "history", JsonObject().apply {
                addProperty("query", query)
                addProperty("offset", offset)
            })
            LookupMode.POST -> client.archiveLookup(cfg, "url", JsonObject().apply {
                addProperty("url", requireNotNull(PublicLink.from(query)).url)
            })
            LookupMode.IMAGE -> client.archiveLookup(
                cfg, "pictures?visual=$visual", preview = requireNotNull(photo).preview, sha = photo.sha256
            )
        }
        checkLibrary()
        return parseLookupPage(response, mode)
    }

    suspend fun version(hit: LookupHit, offset: Int): TextVersion {
        checkLibrary()
        val version = requireNotNull(hit.history)
        val response = NasSyncManager.apiClient.archiveLookup(cfg, "history/read", JsonObject().apply {
            addProperty("platform", hit.platform)
            addProperty("platformId", hit.platformId)
            addProperty("id", version.id)
            addProperty("digest", version.key)
            addProperty("offset", offset)
        })
        checkLibrary()
        return TextVersion(hit, response.str("title"), response.str("body"),
            response["nextOffset"]?.takeIf { it.isJsonPrimitive }?.asInt)
    }

    suspend fun current(hit: LookupHit): UniversalRecord? = withContext(Dispatchers.IO) {
        checkLibrary()
        val detail = NasSyncManager.apiClient.fetchDetailByIdentity(cfg, hit.platform, hit.platformId)
        ensureActive()
        checkLibrary()
        detail?.record
    }
}

private fun recordFor(key: String, platform: String): UniversalRecord? =
    ObjectBox.store.boxFor(UniversalRecord::class.java).query()
        .equal(UniversalRecord_.platformId, key, CASE_SENSITIVE)
        .equal(UniversalRecord_.platform, platform, CASE_SENSITIVE)
        .build().use { it.findFirst() }

internal suspend fun localRecord(hit: LookupHit): UniversalRecord? = withContext(Dispatchers.IO) {
    recordFor(hit.platformId, hit.platform)
}

internal suspend fun localLink(link: PublicLink): List<LookupHit> = withContext(Dispatchers.IO) {
    val match = if (link.id != null && link.platform != null) {
        RecordIdentity.of(link.platform, link.id).storageIds().firstNotNullOfOrNull { recordFor(it, link.platform) }
    } else null
    val repository = link.repo
    if (repository != null) {
        val box = ObjectBox.store.boxFor(UniversalRecord::class.java)
        val ids = box.query().contains(UniversalRecord_.content, repository, CASE_INSENSITIVE)
            .orderDesc(UniversalRecord_.id).build().use { it.findIds(0L, 96L) }
        return@withContext buildList {
            for (id in ids) {
                ensureActive()
                val r = box.get(id) ?: continue
                if (!link.refersToRepo(r.content)) continue
                add(LookupHit(r.platform, r.platformId, r.title, "提到这个仓库", r.captureTime,
                    r.bodyPlainText().take(160), r.authorName))
                if (size == 30) break
            }
        }
    }
    val rows = if (match != null) listOf(match) else {
        val stem = link.url.substringBefore('?').substringAfter("://")
        ObjectBox.store.boxFor(UniversalRecord::class.java).query()
            .contains(UniversalRecord_.sourceUrl, stem, CASE_SENSITIVE).orderDesc(UniversalRecord_.id)
            .build().use { query ->
                query.find(0L, 48L).filter { row ->
                    PublicLink.from(row.sourceUrl)?.url?.substringAfter("://") == link.url.substringAfter("://")
                }
            }
    }
    rows.map { r ->
        LookupHit(r.platform, r.platformId, r.title, "本机原帖", r.captureTime,
            r.bodyPlainText().take(160), r.authorName, r)
    }
}

/** Explicit lookup only. Read small pages and confirm body matches instead of exposing metadata. */
internal suspend fun localVersions(term: String, before: Long = 0L): LookupPage = withContext(Dispatchers.IO) {
    val rows = mutableListOf<LookupHit>()
    val box = ObjectBox.store.boxFor(RecordSnapshot::class.java)
    val builder = box.query()
        .contains(RecordSnapshot_.recordJson, term, CASE_INSENSITIVE)
    if (before > 0L) builder.less(RecordSnapshot_.id, before)
    // A term such as "title" can match metadata on every row. Fetch the IDs once, cap the
    // number of bodies to inspect and page by ID even if none of them contain a visible hit.
    val ids = builder.orderDesc(RecordSnapshot_.id).build().use { it.findIds(0L, 241L) }
    var scanned = 0
    while (scanned < minOf(240, ids.size) && rows.size < 30) {
        ensureActive()
        val snap = box.get(ids[scanned++]) ?: continue
        val r = runCatching { snap.toRecord() }.getOrNull() ?: continue
        val plain = runCatching { r.bodyPlainText() }.getOrNull() ?: continue
        val index = plain.indexOf(term, ignoreCase = true)
        if (index < 0 && !r.title.contains(term, ignoreCase = true)) continue
        val start = (index - 45).coerceAtLeast(0)
        rows.add(LookupHit(
            r.platform, r.platformId, r.title.take(180), "本机快照", snap.captureTime,
            plain.substring(start, minOf(start + 160, plain.length)), r.authorName,
            history = HistoricalHit(snap.id, snap.key, local = true)
        ))
    }
    LookupPage(rows, more = scanned < ids.size, nextLocalId = ids.getOrNull(scanned - 1) ?: 0L)
}

internal suspend fun localVersion(hit: LookupHit): TextVersion = withContext(Dispatchers.IO) {
    val reference = requireNotNull(hit.history)
    val snapshot = requireNotNull(ObjectBox.store.boxFor(RecordSnapshot::class.java).get(reference.id))
    require(snapshot.key == reference.key)
    val source = snapshot.toRecord()
    require(source.platform == hit.platform && source.platformId == hit.platformId)
    TextVersion(hit, source.title, source.bodyPlainText())
}
