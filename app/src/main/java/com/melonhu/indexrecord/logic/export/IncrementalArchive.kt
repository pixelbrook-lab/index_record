package com.melonhu.indexrecord.logic.export

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.BufferedOutputStream
import java.io.BufferedWriter
import java.io.File
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 上次导出走到哪一行。三种 mark 各自单调递增，配合 lastExportAt 处理「旧行被重新捕获」。
 */
internal data class BackupCursor(
    val version: Int = CURRENT_VERSION,
    val lastExportAt: Long = 0,
    val recordMark: Long = 0,
    val snapshotMark: Long = 0,
    val rawMark: Long = 0
) {
    companion object {
        const val CURRENT_VERSION = 1
    }
}

/** 游标落盘。损坏或缺失都当作「首次导出」，不阻断备份。 */
internal class BackupCursorStore(private val file: File) {
    fun load(): BackupCursor? {
        if (!file.isFile) return null
        val json = runCatching { JsonParser.parseString(file.readText(Charsets.UTF_8)).asJsonObject }.getOrNull() ?: return null
        if (json.get("version")?.takeIf { it.isJsonPrimitive }?.asInt != BackupCursor.CURRENT_VERSION) return null
        return BackupCursor(
            lastExportAt = json.longOrZero("lastExportAt"),
            recordMark = json.longOrZero("recordMark"),
            snapshotMark = json.longOrZero("snapshotMark"),
            rawMark = json.longOrZero("rawMark")
        )
    }

    fun save(cursor: BackupCursor) {
        val payload = JsonObject().apply {
            addProperty("version", BackupCursor.CURRENT_VERSION)
            addProperty("lastExportAt", cursor.lastExportAt)
            addProperty("recordMark", cursor.recordMark)
            addProperty("snapshotMark", cursor.snapshotMark)
            addProperty("rawMark", cursor.rawMark)
        }
        file.parentFile?.mkdirs()
        val temporary = File(file.parentFile, "${file.name}.tmp")
        temporary.writeText(payload.toString(), Charsets.UTF_8)
        if (file.exists()) file.delete()
        if (!temporary.renameTo(file)) temporary.delete()
    }

    fun clear() {
        if (file.exists()) file.delete()
    }

    private fun JsonObject.longOrZero(name: String): Long =
        get(name)?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L
}

internal data class ArchiveExportResult(
    val recordsWritten: Int,
    val snapshotsWritten: Int,
    val rawDataWritten: Int,
    val recordsSkipped: Int,
    val snapshotsSkipped: Int,
    val incremental: Boolean,
    val cursor: BackupCursor
)

/**
 * 写一个位置无关的备份归档（zip + manifest.json + 三份 jsonl）。
 *
 * 归档格式与 DatabaseBackup 的 v1 完全一致：只在 manifest 里追加几个旧版本会忽略的键，
 * 因此增量包仍能被旧版本导入，也不需要数据库迁移。manifest 最后写入——zip 条目顺序不影响读取。
 *
 * 增量判据是「captureTime 晚于上次导出」，不用内容哈希：RecordSnapshot 是 append-only 的，
 * 每次捕获都会新增一行快照并携带当时的完整记录 JSON，所以内容更新天然以新快照的形式进入增量包；
 * 同一行记录被重新捕获时 captureTime 会前进，因此也会被重新带出。
 */
internal class IncrementalArchiveWriter(private val source: ExportSource) {
    fun write(
        outputStream: OutputStream,
        base: BackupCursor?,
        includeRawData: Boolean,
        appVersionName: String,
        appVersionCode: Int,
        now: Long = System.currentTimeMillis(),
        onProgress: (processed: Int, total: Int) -> Unit = { _, _ -> }
    ): ArchiveExportResult {
        val incremental = base != null
        val captureFloor = base?.lastExportAt?.let { it - CAPTURE_MARGIN_MS } ?: Long.MIN_VALUE
        val recordMark = base?.recordMark ?: 0L
        val snapshotMark = base?.snapshotMark ?: 0L
        val rawMark = base?.rawMark ?: 0L

        var recordsWritten = 0
        var snapshotsWritten = 0
        var rawDataWritten = 0
        var recordsSkipped = 0
        var snapshotsSkipped = 0
        var maxRecordId = recordMark
        var maxSnapshotId = snapshotMark
        var maxRawId = rawMark
        var processed = 0

        ZipOutputStream(BufferedOutputStream(outputStream, 64 * 1024)).use { zip ->
            zip.setLevel(Deflater.BEST_SPEED)
            val writer = BufferedWriter(OutputStreamWriter(zip, Charsets.UTF_8))

            source.readTx {
                val expectedTotal = (
                    source.countRecords() +
                        source.countSnapshots() +
                        (if (includeRawData) source.countRawData() else 0L)
                    ).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                onProgress(0, expectedTotal)

                zip.putNextEntry(ZipEntry(ENTRY_RECORDS))
                source.forEachRecord { record ->
                    if (record.id > maxRecordId) maxRecordId = record.id
                    val included = !incremental || record.captureTime > captureFloor || record.id > recordMark
                    if (included) {
                        writer.write(encodeRecord(record))
                        writer.write("\n")
                        recordsWritten++
                    } else {
                        recordsSkipped++
                    }
                    processed++
                    onProgress(processed, maxOf(expectedTotal, processed))
                }
                writer.flush()
                zip.closeEntry()

                zip.putNextEntry(ZipEntry(ENTRY_SNAPSHOTS))
                source.forEachSnapshot { snapshot ->
                    if (snapshot.id > maxSnapshotId) maxSnapshotId = snapshot.id
                    val included = !incremental || snapshot.captureTime > captureFloor || snapshot.id > snapshotMark
                    if (included) {
                        writer.write(encodeSnapshot(snapshot))
                        writer.write("\n")
                        snapshotsWritten++
                    } else {
                        snapshotsSkipped++
                    }
                    processed++
                    onProgress(processed, maxOf(expectedTotal, processed))
                }
                writer.flush()
                zip.closeEntry()

                if (includeRawData) {
                    zip.putNextEntry(ZipEntry(ENTRY_RAW_DATA))
                    source.forEachRawData { raw ->
                        if (raw.id > maxRawId) maxRawId = raw.id
                        val included = !incremental || raw.timestamp > captureFloor || raw.id > rawMark
                        if (included) {
                            writer.write(encodeRawData(raw))
                            writer.write("\n")
                            rawDataWritten++
                        }
                        processed++
                        onProgress(processed, maxOf(expectedTotal, processed))
                    }
                    writer.flush()
                    zip.closeEntry()
                }
                onProgress(processed, maxOf(expectedTotal, processed))
            }

            zip.putNextEntry(ZipEntry(ENTRY_MANIFEST))
            writer.write(
                encodeManifest(
                    exportedAt = now,
                    appVersionName = appVersionName,
                    appVersionCode = appVersionCode,
                    records = recordsWritten,
                    snapshots = snapshotsWritten,
                    rawData = rawDataWritten,
                    incremental = incremental,
                    base = base
                )
            )
            writer.flush()
            zip.closeEntry()
        }

        return ArchiveExportResult(
            recordsWritten = recordsWritten,
            snapshotsWritten = snapshotsWritten,
            rawDataWritten = rawDataWritten,
            recordsSkipped = recordsSkipped,
            snapshotsSkipped = snapshotsSkipped,
            incremental = incremental,
            cursor = BackupCursor(
                lastExportAt = now,
                recordMark = maxRecordId,
                snapshotMark = maxSnapshotId,
                rawMark = maxRawId
            )
        )
    }

    private fun encodeManifest(
        exportedAt: Long,
        appVersionName: String,
        appVersionCode: Int,
        records: Int,
        snapshots: Int,
        rawData: Int,
        incremental: Boolean,
        base: BackupCursor?
    ): String = JsonObject().apply {
        addProperty("format", ARCHIVE_FORMAT)
        addProperty("version", ARCHIVE_VERSION)
        addProperty("exportedAt", exportedAt)
        addProperty("appVersionName", appVersionName)
        addProperty("appVersionCode", appVersionCode)
        addProperty("recordsCount", records.toLong())
        addProperty("snapshotsCount", snapshots.toLong())
        addProperty("rawDataCount", rawData.toLong())
        addProperty("mode", if (incremental) "incremental" else "full")
        if (base != null) {
            addProperty("baseRecordMark", base.recordMark)
            addProperty("baseSnapshotMark", base.snapshotMark)
            addProperty("previousExportAt", base.lastExportAt)
        }
    }.toString()

    /** 字段集合与 data/model/RecordSnapshot.encodeSnapshotRecord 逐字对应，导入端可直接解码。 */
    private fun encodeRecord(record: ExportRecord): String = JsonObject().apply {
        addProperty("version", 1)
        addProperty("id", record.id)
        addProperty("platform", record.platform)
        addProperty("recordType", record.recordType)
        addProperty("sourceApp", record.sourceApp)
        addProperty("platformId", record.platformId)
        addProperty("title", record.title)
        addProperty("content", record.content)
        addProperty("authorId", record.authorId)
        addProperty("authorName", record.authorName)
        addProperty("authorAvatar", record.authorAvatar)
        addProperty("sourceUrl", record.sourceUrl)
        addProperty("parentId", record.parentId)
        addProperty("publishTime", record.publishTime)
        addProperty("captureTime", record.captureTime)
        addProperty("extraMetadata", record.extraMetadata)
        addProperty("contentFormat", record.contentFormat)
    }.toString()

    private fun encodeSnapshot(snapshot: ExportSnapshot): String = JsonObject().apply {
        addProperty("version", 1)
        addProperty("key", snapshot.key)
        addProperty("platform", snapshot.platform)
        addProperty("identityId", snapshot.identityId)
        addProperty("captureTime", snapshot.captureTime)
        addProperty("legacy", snapshot.legacy)
        addProperty("recordJson", snapshot.recordJson)
    }.toString()

    private fun encodeRawData(raw: ExportRawData): String = JsonObject().apply {
        addProperty("version", 1)
        addProperty("url", raw.url)
        addProperty("json", raw.json)
        addProperty("hostApp", raw.hostApp)
        addProperty("timestamp", raw.timestamp)
        addProperty("isParsed", raw.isParsed)
    }.toString()

    companion object {
        const val ARCHIVE_FORMAT = "index_record_backup"
        const val ARCHIVE_VERSION = 1
        const val ENTRY_MANIFEST = "manifest.json"
        const val ENTRY_RECORDS = "records.jsonl"
        const val ENTRY_SNAPSHOTS = "snapshots.jsonl"
        const val ENTRY_RAW_DATA = "raw_data.jsonl"

        /** 扫描与写入之间可能落进新记录，留出 2s 余量避免漏读。 */
        private const val CAPTURE_MARGIN_MS = 2_000L
    }
}
