package com.melonhu.indexrecord.logic.export

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.StringReader

internal data class BackupManifest(
    val format: String,
    val version: Int,
    val exportedAt: Long,
    val appVersionName: String,
    val appVersionCode: Int,
    val recordsCount: Long,
    val snapshotsCount: Long,
    val rawDataCount: Long
)

/**
 * 备份归档（全量/增量导出与导入）共享的格式常量与编解码契约。
 * 保持纯 JVM 依赖，供 logic/export 与 DatabaseBackup 共用。
 */
internal object BackupArchiveFormat {
    const val ARCHIVE_FORMAT = "index_record_backup"
    const val ARCHIVE_VERSION = 1
    const val ENTRY_MANIFEST = "manifest.json"
    const val ENTRY_RECORDS = "records.jsonl"
    const val ENTRY_SNAPSHOTS = "snapshots.jsonl"
    const val ENTRY_RAW_DATA = "raw_data.jsonl"

    fun isDataEntry(name: String): Boolean =
        name == ENTRY_RECORDS || name == ENTRY_SNAPSHOTS || name == ENTRY_RAW_DATA

    fun encodeManifest(
        exportedAt: Long,
        appVersionName: String,
        appVersionCode: Int,
        recordsCount: Long,
        snapshotsCount: Long,
        rawDataCount: Long,
        incremental: Boolean? = null,
        base: BackupCursor? = null,
        archiveId: String? = null
    ): String = JsonObject().apply {
        addProperty("format", ARCHIVE_FORMAT)
        addProperty("version", ARCHIVE_VERSION)
        addProperty("exportedAt", exportedAt)
        addProperty("appVersionName", appVersionName)
        addProperty("appVersionCode", appVersionCode)
        addProperty("recordsCount", recordsCount)
        addProperty("snapshotsCount", snapshotsCount)
        addProperty("rawDataCount", rawDataCount)
        if (incremental != null) {
            addProperty("mode", if (incremental) "incremental" else "full")
        }
        if (archiveId != null) addProperty("archiveId", archiveId)
        if (base != null) {
            if (base.archiveId.isNotBlank()) addProperty("previousArchiveId", base.archiveId)
            addProperty("baseRecordMark", base.recordMark)
            addProperty("baseSnapshotMark", base.snapshotMark)
            addProperty("previousExportAt", base.lastExportAt)
        }
    }.toString()

    fun parseManifest(text: String): BackupManifest {
        val json = JsonParser.parseString(text).asJsonObject
        return BackupManifest(
            format = json.get("format")?.asString.orEmpty(),
            version = json.get("version")?.asInt ?: -1,
            exportedAt = json.get("exportedAt")?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L,
            appVersionName = json.get("appVersionName")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty(),
            appVersionCode = json.get("appVersionCode")?.takeIf { it.isJsonPrimitive }?.asInt ?: 0,
            recordsCount = json.get("recordsCount")?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L,
            snapshotsCount = json.get("snapshotsCount")?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L,
            rawDataCount = json.get("rawDataCount")?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L
        )
    }

    /** 字段集合与 data/model/RecordSnapshot.encodeSnapshotRecord 逐字对应，导入端可直接解码。 */
    fun encodeRecord(record: ExportRecord): String = JsonObject().apply {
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

    fun encodeSnapshot(snapshot: ExportSnapshot): String = JsonObject().apply {
        addProperty("version", 1)
        addProperty("key", snapshot.key)
        addProperty("platform", snapshot.platform)
        addProperty("identityId", snapshot.identityId)
        addProperty("captureTime", snapshot.captureTime)
        addProperty("legacy", snapshot.legacy)
        addProperty("recordJson", snapshot.recordJson)
    }.toString()

    fun encodeRawData(raw: ExportRawData): String = JsonObject().apply {
        addProperty("version", 1)
        addProperty("url", raw.url)
        addProperty("json", raw.json)
        addProperty("hostApp", raw.hostApp)
        addProperty("timestamp", raw.timestamp)
        addProperty("isParsed", raw.isParsed)
    }.toString()

    /**
     * 流式校验快照内嵌的 recordJson（检查 version 与 contentFormat），避免为每条快照构建完整的
     * Gson DOM 树与 UniversalRecord 实体。
     */
    fun validateSnapshotRecordJson(recordJson: String) {
        var version: Int? = null
        var contentFormat: String? = null
        JsonReader(StringReader(recordJson)).use { reader ->
            reader.beginObject()
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "version" -> version = if (reader.peek() == JsonToken.NULL) {
                        reader.nextNull()
                        null
                    } else {
                        reader.nextInt()
                    }
                    "contentFormat" -> contentFormat = if (reader.peek() == JsonToken.NULL) {
                        reader.nextNull()
                        null
                    } else {
                        reader.nextString()
                    }
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
        }
        require(version == 1) { "Unsupported record snapshot version" }
        val format = requireNotNull(contentFormat) { "Snapshot record missing contentFormat" }
        require(RecordBodyFormats.isKnown(format)) { "Unsupported record body format: '$format'" }
    }
}
