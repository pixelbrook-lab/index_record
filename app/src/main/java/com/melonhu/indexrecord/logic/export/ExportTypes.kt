package com.melonhu.indexrecord.logic.export

/**
 * 正文格式的存储值。与 RecordBodyFormat 保持同一组 wire value，但这里不引用它：
 * 导出层不能依赖 markdown/ 包，否则无法在 JVM 上独立编译与测试。
 */
internal object RecordBodyFormats {
    const val PLAIN_TEXT = "plain_text"
    const val HTML = "html"
    const val MARKDOWN = "markdown"
    const val MARKDOWN_MATH = "markdown_math"

    fun isKnown(value: String): Boolean =
        value == PLAIN_TEXT || value == HTML || value == MARKDOWN || value == MARKDOWN_MATH
}

/**
 * 与存储实现无关的记录投影。导出层只认识这个类型，不认识 ObjectBox 实体，
 * 因此同一份导出逻辑可以在桌面端复用，也能在纯 JVM 测试中直接构造数据。
 */
internal data class ExportRecord(
    val id: Long,
    val platform: String,
    val recordType: String,
    val sourceApp: String?,
    val platformId: String,
    val title: String,
    val content: String,
    val authorId: String,
    val authorName: String,
    val authorAvatar: String,
    val sourceUrl: String,
    val parentId: String,
    val publishTime: Long,
    val captureTime: Long,
    val extraMetadata: String,
    val contentFormat: String
) {
    /** 跨设备稳定的内容身份，用于生成可复现的文件名与增量索引键。 */
    val identityKey: String get() = "$platform:$recordType:$platformId"
}

internal data class ExportSnapshot(
    val id: Long,
    val key: String,
    val platform: String,
    val identityId: String,
    val captureTime: Long,
    val legacy: Boolean,
    val recordJson: String
)

internal data class ExportRawData(
    val id: Long,
    val url: String,
    val json: String,
    val hostApp: String,
    val timestamp: Long,
    val isParsed: Boolean
)

/** 导出层唯一的数据入口。Android 侧由 ObjectBox 实现，桌面端可由 SQLite 实现。 */
internal interface ExportSource {
    fun <T> readTx(block: () -> T): T = block()
    fun forEachRecord(consumer: (ExportRecord) -> Unit)
    fun forEachSnapshot(consumer: (ExportSnapshot) -> Unit)
    fun forEachRawData(consumer: (ExportRawData) -> Unit)
    fun countRecords(): Long
    fun countSnapshots(): Long = 0L
    fun countRawData(): Long = 0L
}
