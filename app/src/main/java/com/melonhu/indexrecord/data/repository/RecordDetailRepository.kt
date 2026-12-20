package com.melonhu.indexrecord.data.repository

import io.objectbox.Box
import io.objectbox.BoxStore
import io.objectbox.query.QueryBuilder.StringOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.withContext
import com.melonhu.indexrecord.ObjectBox
import com.melonhu.indexrecord.nas.NasDetailFallback
import com.melonhu.indexrecord.nas.NasDetailFetchResult
import com.melonhu.indexrecord.nas.NasRemoteDetail
import com.melonhu.indexrecord.data.model.DetailRecord
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.data.model.RecordRelation
import com.melonhu.indexrecord.data.model.RelatedTargetState
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.UniversalRecord_
import com.melonhu.indexrecord.data.model.bilibiliTopic
import com.melonhu.indexrecord.data.model.directRelation
import com.melonhu.indexrecord.data.model.neteaseThread
import com.melonhu.indexrecord.data.model.stage1stThread
import com.melonhu.indexrecord.data.model.xiaohongshuNote
import com.melonhu.indexrecord.data.model.zhihuContextHints

import com.melonhu.indexrecord.data.model.identity
import com.melonhu.indexrecord.data.model.inCaptureRole
import com.melonhu.indexrecord.data.model.refreshCaptureRoles
import com.melonhu.indexrecord.data.model.immutableList
import com.melonhu.indexrecord.data.model.resolveRecordIdentity
import com.melonhu.indexrecord.data.model.toDetailRecord
import com.melonhu.indexrecord.presentation.PlatformMetadataAdapters
import com.melonhu.indexrecord.presentation.doubanSubjectReference

internal data class RelatedContent(
    val relation: RecordRelation,
    val record: DetailRecord?,
    val isReference: Boolean = false
) {
    val targetState: RelatedTargetState
        get() = when {
            record == null -> RelatedTargetState.MISSING
            isReference -> RelatedTargetState.REFERENCE_ONLY
            else -> RelatedTargetState.RECORDED
        }
}

internal class RecordDetailSnapshot(
    val record: DetailRecord,
    comments: List<DetailRecord> = emptyList(),
    val related: RelatedContent? = null,
    val rootRecord: DetailRecord? = null
) {
    val comments: List<DetailRecord> = immutableList(comments)
}

internal class NasDetailFallbackException(
    message: String,
    cause: Throwable? = null
) : RuntimeException(message, cause)

/** Strategies differ, but each publishes one complete, transaction-consistent snapshot. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class RecordDetailRepository(private val store: BoxStore = ObjectBox.store) {
    fun observe(record: UniversalRecord): Flow<Result<RecordDetailSnapshot>> {
        val seed = record.copy()
        return observeRecordSnapshots(store) {
            val source = RecordDetailQueries(store.boxFor(UniversalRecord::class.java), seed.platform)
            val localRecord = source.find(seed.identity)
            val localHit = localRecord != null
            val localSnapshot = assembleRecordDetailSnapshot(seed, source::find, source::comments)
            Triple(localHit, localSnapshot, source)
        }.transformLatest { result ->
            if (result.isFailure) {
                emit(Result.failure(result.exceptionOrNull()!!))
                return@transformLatest
            }
            val (localHit, localSnapshot, source) = result.getOrThrow()
            if (localHit) {
                // Zero-latency local emit first
                emit(Result.success(localSnapshot))
                if (!NasDetailFallback.isEnabled()) return@transformLatest

                // Background supplement for pruned older comments or pruned parent record
                val remoteRes = withContext(Dispatchers.IO) {
                    NasDetailFallback.fetchDetailed(seed.identity)
                }
                if (remoteRes is NasDetailFetchResult.Found) {
                    val merged = withContext(Dispatchers.IO) {
                        assembleMergedDetailSnapshot(
                            seed = seed,
                            localFind = source::find,
                            localComments = source::comments,
                            remote = remoteRes.detail
                        )
                    }
                    if (hasMeaningfulDetailSupplement(localSnapshot, merged)) {
                        emit(Result.success(merged))
                    }
                }
            } else {
                if (!NasDetailFallback.isEnabled()) {
                    emit(Result.success(localSnapshot))
                    return@transformLatest
                }
                val remoteRes = withContext(Dispatchers.IO) {
                    NasDetailFallback.fetchDetailed(seed.identity)
                }
                when (remoteRes) {
                    is NasDetailFetchResult.Found -> {
                        val merged = withContext(Dispatchers.IO) {
                            assembleMergedDetailSnapshot(
                                seed = seed,
                                localFind = source::find,
                                localComments = source::comments,
                                remote = remoteRes.detail
                            )
                        }
                        emit(Result.success(merged))
                    }
                    NasDetailFetchResult.NotFound -> {
                        emit(Result.success(localSnapshot))
                    }
                    is NasDetailFetchResult.Error -> {
                        emit(
                            Result.failure(
                                NasDetailFallbackException(
                                    "无法从 NAS 拉取冷数据详情（${remoteRes.message}），请点击重试",
                                    remoteRes.cause
                                )
                            )
                        )
                    }
                }
            }
        }
    }
}

internal fun assembleMergedDetailSnapshot(
    seed: UniversalRecord,
    localFind: (RecordIdentity) -> UniversalRecord?,
    localComments: (UniversalRecord) -> List<UniversalRecord>,
    remote: NasRemoteDetail
): RecordDetailSnapshot {
    fun findRemote(id: RecordIdentity): UniversalRecord? = when {
        remote.record.identity == id -> remote.record
        remote.relatedParent?.identity == id -> remote.relatedParent
        else -> remote.comments.firstOrNull { it.identity == id }
    }

    val mergedFind: (RecordIdentity) -> UniversalRecord? = { id ->
        val localRec = localFind(id)
        val remoteRec = findRemote(id)
        when {
            localRec != null && remoteRec != null -> resolveRecordIdentity(listOf(localRec, remoteRec)) ?: localRec
            localRec != null -> localRec
            else -> remoteRec
        }
    }

    val mergedComments: (UniversalRecord) -> List<UniversalRecord> = { target ->
        mergeLocalAndRemoteComments(
            target = target,
            localComments = localComments(target),
            remoteComments = remote.comments
        )
    }

    return assembleRecordDetailSnapshot(
        seed = seed,
        find = mergedFind,
        comments = mergedComments
    )
}

internal fun mergeLocalAndRemoteComments(
    target: UniversalRecord,
    localComments: List<UniversalRecord>,
    remoteComments: List<UniversalRecord>
): List<UniversalRecord> {
    // Older NAS versions can return a question's answers as children of the question.
    // Keep answers in the directory and never let them enter the reply tree.
    val candidates = remoteComments.filter {
        it.platform == target.platform && (target.platform != "zhihu" || it.recordType == "comment")
    }
    if (localComments.isEmpty() && target.platform != "zhihu") return candidates.filter { it.identity != target.identity }
    if (remoteComments.isEmpty() && target.platform != "zhihu") return localComments

    val grouped = LinkedHashMap<RecordIdentity, MutableList<UniversalRecord>>()
    for (c in localComments) {
        if (c.identity == target.identity) continue
        grouped.getOrPut(c.identity) { ArrayList(2) }.add(c)
    }
    for (c in candidates) {
        if (c.identity == target.identity) continue
        grouped.getOrPut(c.identity) { ArrayList(2) }.add(c)
    }

    val merged = ArrayList<UniversalRecord>(grouped.size)
    for (candidates in grouped.values) {
        if (candidates.size == 1) {
            merged.add(candidates[0])
        } else {
            val winner = resolveRecordIdentity(candidates) ?: candidates[0]
            merged.add(winner)
        }
    }
    if (target.platform != "zhihu") return merged
    // Legacy /records may flatten answers AND their children into a question detail.
    // Only include descendants whose branch can be traced back to the requested identity.
    val byId = merged.filter { it.recordType == "comment" }.associateBy { it.platformId }
    val children = byId.values.groupBy { row ->
        val direct = row.parentId
        if (direct == target.platformId || direct in byId || !direct.startsWith("zhihu_comment_")) direct
        else row.zhihuContextHints().firstOrNull { it == target.platformId || it in byId }
    }
    val reached = hashSetOf(target.platformId)
    val pending = java.util.ArrayDeque<String>().apply { addLast(target.platformId) }
    while (pending.isNotEmpty()) {
        for (child in children[pending.removeFirst()].orEmpty()) {
            if (reached.add(child.platformId)) pending.addLast(child.platformId)
        }
    }
    return byId.values.filter { it.platformId in reached }
}

private fun hasMeaningfulDetailSupplement(
    local: RecordDetailSnapshot,
    merged: RecordDetailSnapshot
): Boolean {
    if (merged.comments.size > local.comments.size) return true
    if (local.related?.record == null && merged.related?.record != null) return true
    if (local.rootRecord == null && merged.rootRecord != null) return true
    if (merged.record.captureTime > local.record.captureTime) return true
    val localCommentIds = local.comments.mapTo(HashSet()) { it.identity }
    return merged.comments.any { it.identity !in localCommentIds }
}

internal fun assembleRecordDetailSnapshot(
    seed: UniversalRecord,
    find: (RecordIdentity) -> UniversalRecord?,
    comments: (UniversalRecord) -> List<UniversalRecord>
): RecordDetailSnapshot {
    val captured = find(seed.identity) ?: seed
    // Preserve the entry's capture role for routing while taking content/statistics from the newest capture.
    val current = if (seed.platform == "twitter") captured.inCaptureRole(seed)
        else captured.copy()
    val relation = current.directRelation()
    val related = relation?.let {
        val target = find(it.target)
        val reference = if (target == null && it is RecordRelation.BelongsToSubject) doubanSubjectReference(current) else null
        RelatedContent(it, (target ?: reference)?.toDetailRecord(), isReference = reference != null)
    }
    val rootRecord = resolveRootRecord(current, related, find)
    return RecordDetailSnapshot(current.toDetailRecord(), comments(current).map { it.toDetailRecord() }, related, rootRecord)
}

private fun resolveRootRecord(
    current: UniversalRecord,
    related: RelatedContent?,
    find: (RecordIdentity) -> UniversalRecord?
): DetailRecord? {
    if (current.recordType != "comment") return related?.record

    val platformRootId = when (current.platform) {
        "bilibili" -> current.bilibiliTopic()?.parentId
        "netease" -> current.neteaseThread()?.parentId
        "xiaohongshu" -> current.xiaohongshuNote()?.parentId
        "stage1st" -> current.stage1stThread()?.parentId
        "reddit" -> PlatformMetadataAdapters(current.extraMetadata, "reddit").reddit?.postId?.takeIf { it.isNotBlank() }
        else -> null
    }
    if (!platformRootId.isNullOrBlank()) {
        find(RecordIdentity.of(current.platform, platformRootId))?.let { return it.toDetailRecord() }
    }

    var cursor: DetailRecord? = related?.record
    val visited = HashSet<RecordIdentity>().apply { add(current.identity) }
    var depth = 0
    while (cursor != null && depth < 16) {
        if (cursor.recordType != "comment") return cursor
        if (!visited.add(cursor.identity)) return null
        val nextTarget = cursor.directRelation()?.target ?: return null
        cursor = find(nextTarget)?.toDetailRecord()
        depth++
    }
    return cursor?.takeIf { it.recordType != "comment" }
}

private class RecordDetailQueries(private val box: Box<UniversalRecord>, private val platform: String) {
    fun find(identity: RecordIdentity): UniversalRecord? {
        val query = box.query().equal(UniversalRecord_.platform, platform, StringOrder.CASE_SENSITIVE)
            .`in`(UniversalRecord_.platformId, identity.storageIds().toTypedArray(), StringOrder.CASE_SENSITIVE).build()
        return try { resolveRecordIdentity(query.find()) } finally { query.close() }
    }

    fun comments(record: UniversalRecord): List<UniversalRecord> {
        if (platform == "bilibili") {
            val topic = record.bilibiliTopic() ?: return emptyList()
            val query = box.query().equal(UniversalRecord_.platform, platform, StringOrder.CASE_SENSITIVE)
                .equal(UniversalRecord_.recordType, "comment", StringOrder.CASE_SENSITIVE)
                .startsWith(UniversalRecord_.platformId, topic.commentPrefix, StringOrder.CASE_SENSITIVE).build()
            return try { selectBilibiliComments(record, topic, query.find()) } finally { query.close() }
        }
        if (platform == "netease") {
            val thread = record.neteaseThread() ?: return emptyList()
            val query = box.query().equal(UniversalRecord_.platform, platform, StringOrder.CASE_SENSITIVE)
                .equal(UniversalRecord_.recordType, "comment", StringOrder.CASE_SENSITIVE)
                .startsWith(UniversalRecord_.platformId, thread.commentPrefix, StringOrder.CASE_SENSITIVE).build()
            return try { selectNeteaseComments(record, thread, query.find()) } finally { query.close() }
        }
        if (platform == "xiaohongshu") {
            val note = record.xiaohongshuNote() ?: return emptyList()
            val query = box.query().equal(UniversalRecord_.platform, platform, StringOrder.CASE_SENSITIVE)
                .equal(UniversalRecord_.recordType, "comment", StringOrder.CASE_SENSITIVE)
                .startsWith(UniversalRecord_.platformId, note.commentPrefix, StringOrder.CASE_SENSITIVE).build()
            return try { selectXiaohongshuComments(record, note, query.find()) } finally { query.close() }
        }
        if (platform == "stage1st") {
            val thread = record.stage1stThread() ?: return emptyList()
            val query = box.query().equal(UniversalRecord_.platform, platform, StringOrder.CASE_SENSITIVE)
                .equal(UniversalRecord_.recordType, "comment", StringOrder.CASE_SENSITIVE)
                .startsWith(UniversalRecord_.platformId, thread.commentPrefix, StringOrder.CASE_SENSITIVE).build()
            return try { selectStage1stComments(record, thread, query.find()) } finally { query.close() }
        }
        if (platform == "reddit") {
            // Disconnected Reddit branches may identify their post only through post_id.
            val query = box.query().equal(UniversalRecord_.platform, platform, StringOrder.CASE_SENSITIVE)
                .equal(UniversalRecord_.recordType, "comment", StringOrder.CASE_SENSITIVE).build()
            return try { selectRedditComments(record, query.find()) } finally { query.close() }
        }
        return collectRecordComments(record) { parents ->
            val ids = parents.flatMap { it.storageIds() }.distinct().toTypedArray()
            val query = box.query().equal(UniversalRecord_.platform, platform, StringOrder.CASE_SENSITIVE)
                .equal(UniversalRecord_.recordType, "comment", StringOrder.CASE_SENSITIVE)
                .`in`(UniversalRecord_.parentId, ids, StringOrder.CASE_SENSITIVE).build()
            val members = try { query.find() } finally { query.close() }
            if (platform != "twitter" || members.isEmpty()) members else {
                // Membership and reply edges come from comment captures; values may be newer in tweet captures.
                val roleIds = members.flatMap { it.identity.storageIds() }.distinct().toTypedArray()
                val roles = box.query().equal(UniversalRecord_.platform, platform, StringOrder.CASE_SENSITIVE)
                    .`in`(UniversalRecord_.platformId, roleIds, StringOrder.CASE_SENSITIVE).build()
                try { refreshCaptureRoles(members, roles.find()) } finally { roles.close() }
            }
        }
    }
}
