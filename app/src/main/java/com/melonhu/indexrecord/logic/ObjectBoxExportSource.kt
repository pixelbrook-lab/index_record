package com.melonhu.indexrecord.logic

import com.melonhu.indexrecord.ObjectBox
import com.melonhu.indexrecord.data.model.RawData
import com.melonhu.indexrecord.data.model.RawData_
import com.melonhu.indexrecord.data.model.RecordSnapshot
import com.melonhu.indexrecord.data.model.RecordSnapshot_
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.UniversalRecord_
import com.melonhu.indexrecord.logic.export.ExportRawData
import com.melonhu.indexrecord.logic.export.ExportRecord
import com.melonhu.indexrecord.logic.export.ExportSnapshot
import com.melonhu.indexrecord.logic.export.ExportSource
import io.objectbox.BoxStore

/**
 * 把 ObjectBox 的内容投影成导出层的 ExportRecord。
 *
 * 这一层是唯一知道 ObjectBox 的地方：导出逻辑本身不认识实体，所以桌面端换掉这里即可复用。
 */
internal class ObjectBoxExportSource(
    private val store: BoxStore = ObjectBox.store
) : ExportSource {

    override fun forEachRecord(consumer: (ExportRecord) -> Unit) = stream(
        store.boxFor(UniversalRecord::class.java).query().order(UniversalRecord_.id).build()
    ) { consumer(it.toExportRecord()) }

    override fun forEachSnapshot(consumer: (ExportSnapshot) -> Unit) = stream(
        store.boxFor(RecordSnapshot::class.java).query().order(RecordSnapshot_.id).build()
    ) { record ->
        consumer(
            ExportSnapshot(
                id = record.id,
                key = record.key,
                platform = record.platform,
                identityId = record.identityId,
                captureTime = record.captureTime,
                legacy = record.legacy,
                recordJson = record.recordJson
            )
        )
    }

    override fun forEachRawData(consumer: (ExportRawData) -> Unit) = stream(
        store.boxFor(RawData::class.java).query().order(RawData_.id).build()
    ) { record ->
        consumer(
            ExportRawData(
                id = record.id,
                url = record.url,
                json = record.json,
                hostApp = record.hostApp,
                timestamp = record.timestamp,
                isParsed = record.isParsed
            )
        )
    }

    override fun countRecords(): Long = store.boxFor(UniversalRecord::class.java).count()

    /** 分块遍历，避免一次性把整库读进内存。 */
    private inline fun <T> stream(query: io.objectbox.query.Query<T>, crossinline consume: (T) -> Unit) {
        try {
            var offset = 0L
            while (true) {
                val chunk = query.find(offset, STREAM_CHUNK_SIZE)
                if (chunk.isEmpty()) break
                for (item in chunk) consume(item)
                offset += chunk.size
            }
        } finally {
            query.close()
        }
    }

    private fun UniversalRecord.toExportRecord(): ExportRecord = ExportRecord(
        id = id,
        platform = platform,
        recordType = recordType,
        sourceApp = sourceApp,
        platformId = platformId,
        title = title,
        content = content,
        authorId = authorId,
        authorName = authorName,
        authorAvatar = authorAvatar,
        sourceUrl = sourceUrl,
        parentId = parentId,
        publishTime = publishTime,
        captureTime = captureTime,
        extraMetadata = extraMetadata,
        contentFormat = contentFormat
    )

    private companion object {
        const val STREAM_CHUNK_SIZE = 500L
    }
}
