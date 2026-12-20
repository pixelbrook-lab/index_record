package com.melonhu.indexrecord.data.repository

import com.melonhu.indexrecord.ObjectBox
import com.melonhu.indexrecord.data.model.DetailRecord
import com.melonhu.indexrecord.data.model.DiscussionFilter
import com.melonhu.indexrecord.data.model.DiscussionPage
import com.melonhu.indexrecord.data.model.DiscussionView
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.UniversalRecord_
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
    @Volatile private var verifiedSource: NasConfigSnapshot? = null

    fun observe(seed: DetailRecord): Flow<Result<LocalDiscussion>> = observeRecordSnapshots(store) {
        val source = DiscussionQueries(store.boxFor(UniversalRecord::class.java), seed.platform)
        assembleLocalDiscussion(seed, source::find, source::members, source::comments)
    }

    suspend fun fetchPage(
        config: NasConfigSnapshot, identity: RecordIdentity, filter: DiscussionFilter, page: Int,
        topicId: String?
    ): DiscussionPage? = withContext(Dispatchers.IO) {
        if (!config.isConfigured || !config.detailFallbackEnabled) return@withContext null
        val api = NasSyncManager.apiClient
        if (verifiedSource != config) {
            if (api.fetchCapabilities(config, forceRefresh = false).discussionTopology < 1) throw OldTopicServer()
            verifiedSource = config
        }
        currentCoroutineContext().ensureActive()
        val direct = api.fetchDiscussion(config, identity, filter, page)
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

    fun find(id: String): DetailRecord? = scoped().equal(UniversalRecord_.platformId, id, CASE_SENSITIVE)
        .records().firstOrNull()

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
            "stage1st" -> rows().startsWith(UniversalRecord_.platformId, "stage1st_comment_${number}_", CASE_SENSITIVE).records()
            "nga" -> rows().contains(UniversalRecord_.extraMetadata, number, CASE_SENSITIVE).records() +
                rows().equal(UniversalRecord_.parentId, topicId, CASE_SENSITIVE).records()
            "zhihu", "tieba" -> rows().equal(UniversalRecord_.parentId, topicId, CASE_SENSITIVE).records() +
                rows().equal(UniversalRecord_.parentId, "", CASE_SENSITIVE)
                    .contains(UniversalRecord_.extraMetadata, number, CASE_SENSITIVE).records()
            else -> emptyList()
        }
    }

    fun comments(parents: Set<String>): List<DetailRecord> = parents.chunked(200).flatMap { ids ->
        scoped().equal(UniversalRecord_.recordType, "comment", CASE_SENSITIVE)
            .`in`(UniversalRecord_.parentId, ids.toTypedArray(), CASE_SENSITIVE).records()
    }
}
