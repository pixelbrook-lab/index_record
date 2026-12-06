package com.melonhu.indexrecord.data.repository

import io.objectbox.Box
import io.objectbox.BoxStore
import io.objectbox.query.QueryBuilder.StringOrder
import kotlinx.coroutines.flow.Flow
import com.melonhu.indexrecord.ObjectBox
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

/** Strategies differ, but each publishes one complete, transaction-consistent snapshot. */
internal class RecordDetailRepository(private val store: BoxStore = ObjectBox.store) {
    fun observe(record: UniversalRecord): Flow<Result<RecordDetailSnapshot>> {
        val seed = record.copy()
        return observeRecordSnapshots(store) {
            val source = RecordDetailQueries(store.boxFor(UniversalRecord::class.java), seed.platform)
            assembleRecordDetailSnapshot(seed, source::find, source::comments)
        }
    }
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
