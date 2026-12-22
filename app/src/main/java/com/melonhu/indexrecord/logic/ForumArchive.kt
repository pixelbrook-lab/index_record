package com.melonhu.indexrecord.logic

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.melonhu.indexrecord.data.model.ArchiveNotice
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.archiveNotice
import com.melonhu.indexrecord.parser.tieba.TiebaRelations

/** Changes to visibility and changes to a readable body are independent clocks.
 * The raw snapshot has already been frozen. Only the current index is merged here. */
internal object ForumArchive : PlatformPersistence {
    private fun UniversalRecord.bodyTime(notice: ArchiveNotice?): Long? =
        when {
            content.isBlank() -> null
            notice == null -> captureTime
            else -> notice.bodyTime?.takeIf { it <= captureTime }
        }

    private fun UniversalRecord.withObservation(status: ArchiveNotice?, bodyAt: Long?) {
        val meta = runCatching { JsonParser.parseString(extraMetadata).asJsonObject }.getOrNull() ?: JsonObject()
        meta.addProperty("archive_visibility", status?.state?.wire ?: "visible")
        if (status != null && bodyAt != null) meta.addProperty("archive_body_time", bodyAt)
        else meta.remove("archive_body_time")
        extraMetadata = meta.toString()
    }

    /** No earlier readable row was found. Do not index a platform notice as the post. */
    override fun complete(record: UniversalRecord, repository: RecordRepository) {
        val status = record.archiveNotice() ?: return
        if (record.bodyTime(status) == null) {
            record.content = ""
            record.withObservation(status, null)
        }
    }

    override fun mergeBody(existing: UniversalRecord, incoming: UniversalRecord) {
        val newer = if (incoming.captureTime >= existing.captureTime) incoming else existing
        val earlier = if (newer === incoming) existing else incoming
        val newNotice = newer.archiveNotice()
        val oldNotice = earlier.archiveNotice()

        if (incoming.platform == "tieba" && newNotice == null && oldNotice == null) {
            // Preserve the explicit preview/full ordering and union of partial page data.
            val body = TiebaRelations.mergeRecordContent(earlier, newer)
            val meta = TiebaRelations.mergeExtra(earlier.extraMetadata, newer.extraMetadata)
            val latest = if (newer.captureTime > earlier.captureTime && newer.content.isNotBlank())
                runCatching { JsonParser.parseString(newer.extraMetadata).asJsonObject }.getOrNull()
            else null
            if (newer !== incoming) incoming.copyDisplayFrom(newer)
            if (latest?.get("is_preview")?.takeIf { it.isJsonPrimitive }?.asString == "false") {
                // An explicitly complete new edition may shorten or remove attachments.
                // Keep pagination counters, but do not mix two editions' body parts.
                val next = JsonParser.parseString(meta).asJsonObject
                for (key in listOf("content_segments", "image_urls", "video_urls")) {
                    if (latest.has(key)) next.add(key, latest[key]) else next.remove(key)
                }
                latest["floor"]?.takeIf { it.isJsonPrimitive && (it.asString.toLongOrNull() ?: 0) > 0 }
                    ?.let { next.add("floor", it) }
                incoming.extraMetadata = next.toString()
                return
            }
            incoming.content = body.content
            incoming.contentFormat = body.contentFormat
            incoming.extraMetadata = meta
            return
        }

        val latestAt = newer.bodyTime(newNotice)
        val priorAt = earlier.bodyTime(oldNotice)
        val usePrior = priorAt != null && (latestAt == null || priorAt > latestAt)
        val display = if (usePrior) earlier else newer
        // No body and no visibility flag is an incomplete page, not a recovery.
        val observed = newNotice ?: oldNotice?.takeIf { newer.content.isBlank() }
        if (display !== incoming) incoming.copyDisplayFrom(display)
        if (newNotice != null || oldNotice != null) {
            val bodyAt = if (usePrior) priorAt else latestAt
            if (observed != null && bodyAt == null) incoming.content = ""
            incoming.withObservation(observed, bodyAt)
        }
    }

    private fun UniversalRecord.copyDisplayFrom(source: UniversalRecord) {
        title = source.title
        content = source.content
        contentFormat = source.contentFormat
        parentId = source.parentId
        sourceUrl = source.sourceUrl
        authorId = source.authorId
        authorName = source.authorName
        authorAvatar = source.authorAvatar
        extraMetadata = source.extraMetadata
        publishTime = source.publishTime
    }
}
