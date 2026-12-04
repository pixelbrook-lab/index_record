package com.melonhu.indexrecord.logic.export

internal class FakeExportSource(
    val records: MutableList<ExportRecord> = mutableListOf(),
    val snapshots: MutableList<ExportSnapshot> = mutableListOf(),
    val rawData: MutableList<ExportRawData> = mutableListOf()
) : ExportSource {
    var readTxDepth: Int = 0
        private set
    var readTxCalls: Int = 0
        private set
    var sawOutsideTx: Boolean = false
        private set

    override fun <T> readTx(block: () -> T): T {
        readTxCalls++
        readTxDepth++
        return try {
            block()
        } finally {
            readTxDepth--
        }
    }

    override fun forEachRecord(consumer: (ExportRecord) -> Unit) {
        if (readTxDepth == 0) sawOutsideTx = true
        records.forEach(consumer)
    }

    override fun forEachSnapshot(consumer: (ExportSnapshot) -> Unit) {
        if (readTxDepth == 0) sawOutsideTx = true
        snapshots.forEach(consumer)
    }

    override fun forEachRawData(consumer: (ExportRawData) -> Unit) {
        if (readTxDepth == 0) sawOutsideTx = true
        rawData.forEach(consumer)
    }

    override fun countRecords(): Long = records.size.toLong()
    override fun countSnapshots(): Long = snapshots.size.toLong()
    override fun countRawData(): Long = rawData.size.toLong()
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
