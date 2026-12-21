package com.melonhu.indexrecord.reading

import com.melonhu.indexrecord.data.model.RecordContent
import com.melonhu.indexrecord.markdown.MdDocument
import com.melonhu.indexrecord.markdown.MdGif
import com.melonhu.indexrecord.markdown.MdImage
import com.melonhu.indexrecord.markdown.MdNode
import com.melonhu.indexrecord.markdown.MdParagraph
import com.melonhu.indexrecord.markdown.MdText
import com.melonhu.indexrecord.markdown.collectImageUrls
import com.melonhu.indexrecord.markdown.contentToMdAst
import com.melonhu.indexrecord.presentation.recordBodyPresentation
import com.melonhu.indexrecord.presentation.recordHeaderPresentation
import java.io.File

/** Follow the exact detail presentation (including ordered, repeated attachments).
 * Do not accidentally include avatars, comment thumbnails, or the rest of a thread. */
private fun article(record: RecordContent): MdDocument {
    val body = recordBodyPresentation(record)
    val cover = recordHeaderPresentation(record).titleImage
    return contentToMdAst(body.content, body.contentFormat, body.enableMath).apply {
        if (cover.isNotBlank() && cover !in body.images && cover !in collectImageUrls()) {
            children.add(0, MdImage(cover))
        }
        body.images.filter { it.isNotBlank() }.forEach { appendChild(MdImage(it)) }
    }
}

internal fun offlineUrls(record: RecordContent): List<String> =
    article(record).collectImageUrls().map(String::trim).distinct()

/** Construct a fresh AST. The offline renderer receives only private files or placeholders,
 * never original addresses, cached HTTP thumbnails or untrusted local paths from a capture. */
internal fun offlineDocument(item: OfflineRecord, files: Map<String, File>): MdDocument {
    val doc = article(item.record)
    val missing = if (item.summary.withImages) "图片未能保存" else "仅保留正文"
    fun placeholder(parent: MdNode, label: String): MdNode {
        val text = MdText("〔$label〕")
        return if (parent is MdDocument) MdParagraph().apply { appendChild(text) } else text
    }
    fun replace(parent: MdNode) {
        for (i in parent.children.indices) {
            when (val node = parent.children[i]) {
                is MdImage -> {
                    val file = if (item.summary.withImages) files[node.url.trim()] else null
                    parent.children[i] = if (file == null) placeholder(parent, missing)
                    else MdImage(file.toURI().toString(), node.altText, node.width, node.height)
                }
                // Markdown may represent short MP4 clips as GIF nodes. They are not photos.
                is MdGif -> parent.children[i] = placeholder(parent, "视频未离线保存")
                else -> replace(node)
            }
        }
    }
    replace(doc)
    doc.footnoteDefinitions.values.forEach { replace(it) }
    return doc
}
