package com.melonhu.indexrecord.data.repository

import com.melonhu.indexrecord.ObjectBox
import com.melonhu.indexrecord.data.model.DetailRecord
import com.melonhu.indexrecord.data.model.DiscussionFilter
import com.melonhu.indexrecord.data.model.DiscussionPage
import com.melonhu.indexrecord.data.model.DiscussionView
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.UniversalRecord_
import com.melonhu.indexrecord.data.model.bilibiliDiscussionSubject
import com.melonhu.indexrecord.data.model.resolveDiscussionStatus
import com.melonhu.indexrecord.data.model.toDetailRecord
import com.melonhu.indexrecord.nas.NasConfigSnapshot
import com.melonhu.indexrecord.nas.NasDetailFallback
import com.melonhu.indexrecord.nas.NasDetailFetchResult
import com.melonhu.indexrecord.nas.NasSyncManager
import io.objectbox.Box
import io.objectbox.BoxStore
import io.objectbox.query.QueryBuilder
import io.objectbox.query.QueryBuilder.StringOrder.CASE_SENSITIVE
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

internal class DiscussionRepository(private val store: BoxStore = ObjectBox.store) {
    @Volatile private var verifiedSource: Pair<NasConfigSnapshot, Int>? = null

    fun observe(seed: DetailRecord): Flow<Result<LocalDiscussion>> = observeRecordSnapshots(store) {
        val source = DiscussionQueries(store.boxFor(UniversalRecord::class.java), seed.platform)
        assembleLocalDiscussion(seed, source::find, source::members, source::comments)
    }

    suspend fun fetchPage(
        config: NasConfigSnapshot, identity: RecordIdentity, filter: DiscussionFilter, page: Int,
        topicId: String?,
        locate: Boolean = false
    ): DiscussionPage? = withContext(Dispatchers.IO) {
        if (!config.isConfigured || !config.detailFallbackEnabled) return@withContext null
        val api = NasSyncManager.apiClient
        val minimum = if (identity.platform == "twitter" || identity.platform == "bilibili" || filter.sinceMillis != null) 2 else 1
        if (verifiedSource != (config to minimum)) {
            if (api.fetchCapabilities(config, forceRefresh = false).discussionTopology < minimum) throw OldTopicServer()
            verifiedSource = config to minimum
        }
        currentCoroutineContext().ensureActive()
        val direct = api.fetchDiscussion(config, identity, filter, page, locate)
        if (direct != null || filter.view != DiscussionView.MEMBERS || topicId == null ||
            topicId == identity.contentId) return@withContext direct
        // A newly read answer may not have synced yet. Its already archived siblings still count.
        currentCoroutineContext().ensureActive()
        api.fetchDiscussion(config, RecordIdentity.of(identity.platform, topicId), filter, page)
    }

    suspend fun resolve(id: RecordIdentity): DetailRecord? = withContext(Dispatchers.IO) {
        val local = DiscussionQueries(store.boxFor(UniversalRecord::class.java), id.platform).find(id.contentId)
        val remote = NasDetailFallback.fetchDetailed(id) as? NasDetailFetchResult.Found
        val stored = remote?.detail?.record?.toDetailRecord()?.takeIf { it.identity == id }
        if (stored == null || local != null && local.captureTime >= stored.captureTime) local else stored
    }
}

internal class OldTopicServer : Exception()

internal class DiscussionQueries(private val box: Box<UniversalRecord>, private val platform: String) {
    private fun scoped() = box.query().equal(UniversalRecord_.platform, platform, CASE_SENSITIVE)

    private fun QueryBuilder<UniversalRecord>.records(): List<DetailRecord> {
        val q = build()
        return try { q.find().map { it.toDetailRecord() } } finally { q.close() }
    }

    fun find(id: String): DetailRecord? {
        if (platform != "twitter") return scoped().equal(UniversalRecord_.platformId, id, CASE_SENSITIVE)
            .records().firstOrNull()
        val ids = RecordIdentity.of(platform, id).storageIds()
        return resolveDiscussionStatus(scoped().`in`(UniversalRecord_.platformId, ids.toTypedArray(), CASE_SENSITIVE).records())
    }

    /** Load alternate X roles in batches so the newest body can inherit an earlier explicit reply. */
    private fun refreshStatuses(rows: List<DetailRecord>): List<DetailRecord> {
        val ids = rows.flatMapTo(linkedSetOf()) { it.identity.storageIds() }
        return ids.chunked(300).flatMap { batch ->
            scoped().`in`(UniversalRecord_.platformId, batch.toTypedArray(), CASE_SENSITIVE).records()
        }.groupBy { it.identity }.values.mapNotNull(::resolveDiscussionStatus)
    }

    fun members(topicId: String): List<DetailRecord> {
        val kind = when (platform) {
            "zhihu" -> "answer"
            "tieba" -> "floor"
            else -> "comment"
        }
        fun rows() = scoped().equal(UniversalRecord_.recordType, kind, CASE_SENSITIVE)
        val number = topicId.substringAfterLast('_')
        // Narrow the candidate set in ObjectBox. Decoded topic id equality is checked again
        // by assembleLocalDiscussion (a substring hit is never sufficient evidence).
        return when (platform) {
            "bilibili" -> bilibiliDiscussionSubject(topicId)?.let { owner ->
                rows().startsWith(UniversalRecord_.platformId, owner.commentPrefix, CASE_SENSITIVE).records()
            }.orEmpty()
            "twitter" -> refreshStatuses(scoped().contains(UniversalRecord_.extraMetadata, number, CASE_SENSITIVE).records())
            "stage1st" -> rows().startsWith(UniversalRecord_.platformId, "stage1st_comment_${number}_", CASE_SENSITIVE).records()
            "nga" -> rows().contains(UniversalRecord_.extraMetadata, number, CASE_SENSITIVE).records() +
                rows().equal(UniversalRecord_.parentId, topicId, CASE_SENSITIVE).records()
            "zhihu", "tieba" -> rows().equal(UniversalRecord_.parentId, topicId, CASE_SENSITIVE).records() +
                rows().equal(UniversalRecord_.parentId, "", CASE_SENSITIVE)
                    .contains(UniversalRecord_.extraMetadata, number, CASE_SENSITIVE).records()
            else -> emptyList()
        }
    }

    fun comments(parents: Set<String>): List<DetailRecord> {
        val ids = if (platform == "twitter") parents.flatMapTo(linkedSetOf()) {
            RecordIdentity.of(platform, it).storageIds() + it
        } else parents
        val rows = ids.chunked(200).flatMap { batch ->
            val q = scoped()
            if (platform != "twitter") q.equal(UniversalRecord_.recordType, "comment", CASE_SENSITIVE)
            q.`in`(UniversalRecord_.parentId, batch.toTypedArray(), CASE_SENSITIVE).records()
        }
        return if (platform == "twitter") refreshStatuses(rows) else rows
    }
}
