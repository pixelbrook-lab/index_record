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

    override fun forEachRecord(consumer: (ExportRecord) -> Unit) =
        store.boxFor(UniversalRecord::class.java).streamById(UniversalRecord_.id, { it.id }) {
            consumer(it.toExportRecord())
        }

    override fun forEachSnapshot(consumer: (ExportSnapshot) -> Unit) =
        store.boxFor(RecordSnapshot::class.java).streamById(RecordSnapshot_.id, { it.id }) {
            consumer(it.toExportSnapshot())
        }

    override fun forEachRawData(consumer: (ExportRawData) -> Unit) =
        store.boxFor(RawData::class.java).streamById(RawData_.id, { it.id }) {
            consumer(it.toExportRawData())
        }

    override fun countRecords(): Long = store.boxFor(UniversalRecord::class.java).count()

    override fun countSnapshots(): Long = store.boxFor(RecordSnapshot::class.java).count()

    override fun countRawData(): Long = store.boxFor(RawData::class.java).count()
}

internal fun UniversalRecord.toExportRecord(): ExportRecord = ExportRecord(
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

internal fun RecordSnapshot.toExportSnapshot(): ExportSnapshot = ExportSnapshot(
    id = id,
    key = key,
    platform = platform,
    identityId = identityId,
    captureTime = captureTime,
    legacy = legacy,
    recordJson = recordJson
)

internal fun RawData.toExportRawData(): ExportRawData = ExportRawData(
    id = id,
    url = url,
    json = json,
    hostApp = hostApp,
    timestamp = timestamp,
    isParsed = isParsed
)
