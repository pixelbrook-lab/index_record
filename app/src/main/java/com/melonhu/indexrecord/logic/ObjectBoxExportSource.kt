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
import io.objectbox.Box
import io.objectbox.BoxStore
import io.objectbox.Property
import java.util.concurrent.Callable

/**
 * 把 ObjectBox 的内容投影成导出层的 ExportRecord。
 *
 * 这一层是唯一知道 ObjectBox 的地方：导出逻辑本身不认识实体，所以桌面端换掉这里即可复用。
 */
internal class ObjectBoxExportSource(
    private val store: BoxStore = ObjectBox.store
) : ExportSource {

    override fun <T> readTx(block: () -> T): T = store.callInReadTx(Callable { block() })

    override fun forEachRecord(consumer: (ExportRecord) -> Unit) = streamById(
        box = store.boxFor(UniversalRecord::class.java),
        idProp = UniversalRecord_.id,
        idOf = { it.id }
    ) { consumer(it.toExportRecord()) }

    override fun forEachSnapshot(consumer: (ExportSnapshot) -> Unit) = streamById(
        box = store.boxFor(RecordSnapshot::class.java),
        idProp = RecordSnapshot_.id,
        idOf = { it.id }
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

    override fun forEachRawData(consumer: (ExportRawData) -> Unit) = streamById(
        box = store.boxFor(RawData::class.java),
        idProp = RawData_.id,
        idOf = { it.id }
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

    override fun countSnapshots(): Long = store.boxFor(RecordSnapshot::class.java).count()

    override fun countRawData(): Long = store.boxFor(RawData::class.java).count()

    /** 基于主键游标分块遍历（O(N)），避免 find(offset, limit) 在十万级数据下的 O(N^2) 退化。 */
    private inline fun <T> streamById(
        box: Box<T>,
        idProp: Property<T>,
        crossinline idOf: (T) -> Long,
        crossinline consume: (T) -> Unit
    ) {
        val query = box.query().greater(idProp, 0L).order(idProp).build()
        try {
            var lastId = 0L
            while (true) {
                query.setParameter(idProp, lastId)
                val chunk = query.find(0L, STREAM_CHUNK_SIZE)
                if (chunk.isEmpty()) break
                for (item in chunk) consume(item)
                lastId = idOf(chunk.last())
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
