package com.melonhu.indexrecord.presentation

import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.RecordContent
import com.melonhu.indexrecord.markdown.MarkdownContentFormat
import com.melonhu.indexrecord.data.model.bodyFormat
import com.melonhu.indexrecord.data.model.bodyPlainText

internal data class RecordHeaderPresentation(
    val title: String,
    val titleImage: String,
    val author: String,
    val authorHeadline: String,
    val starCount: Double
)

internal fun recordHeaderPresentation(record: RecordContent): RecordHeaderPresentation {
    val metadata = PlatformMetadataAdapters(record.extraMetadata, record.platform)
    val authorHeadline = metadata.zhihu?.authorHeadline
        ?: metadata.coolapk?.let {
            listOfNotNull(
                it.deviceTitle.takeIf { d -> d.isNotBlank() }?.let { d -> "来自 $d" },
                it.ttitle.takeIf { t -> t.isNotBlank() }?.let { t -> "#$t#" }
            ).joinToString(" · ")
        }.orEmpty()
    val starCount = metadata.douban?.starCount
        ?: (metadata.coolapk?.ratingScore?.let { it / 2.0 } ?: 0.0)
    return RecordHeaderPresentation(
        title = record.title,
        titleImage = metadata.zhihu?.titleImage
            ?: metadata.coolapk?.messageCover
            ?: metadata.bilibili?.cover
            ?: metadata.netease?.cover
            ?: metadata.xiaohongshu?.takeIf { record.recordType == "video_note" }?.cover.orEmpty(),
        author = record.authorName.ifBlank { "作者未知" },
        authorHeadline = authorHeadline,
        starCount = starCount
    )
}

internal data class RecordBodyPresentation(
    val content: String,
    val contentFormat: MarkdownContentFormat,
    val enableMath: Boolean,
    val images: List<String> = emptyList(),
    val fullWidthImages: Boolean = false
)

private val XHS_TOPIC_SYNTAX_REGEX = Regex("#([^#\\r\\n]+?)\\[话题\\]#")

internal fun recordBodyPresentation(record: RecordContent): RecordBodyPresentation {
    val format = record.bodyFormat()
    val metadata = PlatformMetadataAdapters(record.extraMetadata, record.platform)
    val images = when (record.platform) {
        "bilibili" -> metadata.bilibili?.images.orEmpty()
        "netease" -> metadata.netease?.images.orEmpty()
        "xiaohongshu" -> if (record.recordType == "video_note") emptyList() else metadata.xiaohongshu?.images.orEmpty()
        else -> emptyList()
    }
    val content = if (record.platform == "xiaohongshu") {
        XHS_TOPIC_SYNTAX_REGEX.replace(record.content) { "#${it.groupValues[1].trim()}" }
    } else {
        record.content
    }
    val fullWidthImages = record.platform == "xiaohongshu" && record.recordType == "image_note"
    return RecordBodyPresentation(content, format.renderingFormat, format.enableMath, images, fullWidthImages)
}

internal fun commentPlainText(record: RecordContent): String = record.bodyPlainText()

/** A reference, not an invented captured subject; retained for the related-record navigation fallback. */
internal fun doubanSubjectReference(record: RecordContent): UniversalRecord? {
    val metadata = PlatformMetadataAdapters(record.extraMetadata, record.platform).douban ?: return null
    if (metadata.subjectId.isBlank() || metadata.subjectTitle.isBlank()) return null
    return UniversalRecord(
        platform = "douban",
        recordType = "subject",
        sourceApp = record.sourceApp,
        platformId = record.parentId,
        title = metadata.subjectTitle,
        content = metadata.subjectTitle,
        extraMetadata = record.extraMetadata
    )
}
