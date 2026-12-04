package com.melonhu.indexrecord.logic.export

internal class FakeExportSource(
    val records: MutableList<ExportRecord> = mutableListOf(),
    val snapshots: MutableList<ExportSnapshot> = mutableListOf(),
    val rawData: MutableList<ExportRawData> = mutableListOf()
) : ExportSource {
    override fun forEachRecord(consumer: (ExportRecord) -> Unit) = records.forEach(consumer)
    override fun forEachSnapshot(consumer: (ExportSnapshot) -> Unit) = snapshots.forEach(consumer)
    override fun forEachRawData(consumer: (ExportRawData) -> Unit) = rawData.forEach(consumer)
    override fun countRecords(): Long = records.size.toLong()
}

internal fun testRecord(
    id: Long = 1,
    platform: String = "zhihu",
    recordType: String = "answer",
    sourceApp: String? = "com.zhihu.android",
    platformId: String = "answer-100",
    title: String = "如何评价这种做法",
    content: String = "正文内容",
    authorName: String = "张三",
    authorId: String = "u-1",
    sourceUrl: String = "https://www.zhihu.com/answer/100",
    parentId: String = "",
    publishTime: Long = 1_700_000_000_000,
    captureTime: Long = 1_700_000_100_000,
    contentFormat: String = RecordBodyFormats.MARKDOWN
): ExportRecord = ExportRecord(
    id = id,
    platform = platform,
    recordType = recordType,
    sourceApp = sourceApp,
    platformId = platformId,
    title = title,
    content = content,
    authorId = authorId,
    authorName = authorName,
    authorAvatar = "https://pic.example/avatar.jpg",
    sourceUrl = sourceUrl,
    parentId = parentId,
    publishTime = publishTime,
    captureTime = captureTime,
    extraMetadata = """{"vote":12}""",
    contentFormat = contentFormat
)
