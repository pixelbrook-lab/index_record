package com.melonhu.indexrecord.search

import com.melonhu.indexrecord.data.model.RecordContent
import com.melonhu.indexrecord.presentation.recordContext
import com.melonhu.indexrecord.presentation.recordPreviewText

internal data class TextChunk(
    val index: Int,
    val charStart: Int,
    val charEnd: Int,
    val text: String
)

internal fun buildSearchableBody(record: RecordContent): String {
    val contextText = recordContext(record)
    val preview = recordPreviewText(record)
    return buildString {
        if (contextText.isNotBlank()) append(contextText).append('\n')
        if (preview.isNotBlank()) append(preview)
    }.trim()
}

internal object TextChunker {
    const val CHUNK_SIZE = 500
    const val CHUNK_OVERLAP = 80
    const val MIN_SPLIT_SPAN = 250
    const val MAX_CHUNKS_PER_RECORD = 64

    fun chunk(
        text: String,
        chunkSize: Int = CHUNK_SIZE,
        overlap: Int = CHUNK_OVERLAP,
        maxChunks: Int = MAX_CHUNKS_PER_RECORD
    ): List<TextChunk> {
        require(chunkSize > 0) { "chunkSize must be positive" }
        require(overlap in 0 until chunkSize) { "overlap must be in [0, chunkSize)" }
        require(maxChunks > 0) { "maxChunks must be positive" }

        if (text.isEmpty()) {
            return listOf(TextChunk(index = 0, charStart = 0, charEnd = 0, text = ""))
        }
        if (text.length <= chunkSize) {
            return listOf(TextChunk(index = 0, charStart = 0, charEnd = text.length, text = text))
        }

        val minSpan = minOf(MIN_SPLIT_SPAN, chunkSize / 2).coerceAtLeast(overlap + 1).coerceAtMost(chunkSize)
        val chunks = ArrayList<TextChunk>()
        var start = 0

        while (start < text.length && chunks.size < maxChunks) {
            val hardEnd = (start + chunkSize).coerceAtMost(text.length)
            var end = if (hardEnd == text.length) {
                hardEnd
            } else {
                findSplitBoundary(text, start, start + minSpan, hardEnd)
            }
            if (end <= start) {
                end = hardEnd
            }
            if (end < text.length && end - 1 > start && Character.isHighSurrogate(text[end - 1])) {
                end--
            }

            val slice = text.substring(start, end)
            if (slice.isNotBlank() || chunks.isEmpty()) {
                chunks.add(
                    TextChunk(
                        index = chunks.size,
                        charStart = start,
                        charEnd = end,
                        text = slice
                    )
                )
            }

            if (end >= text.length || chunks.size >= maxChunks) {
                break
            }

            var nextStart = (end - overlap).coerceAtLeast(start + 1)
            if (nextStart < text.length && Character.isLowSurrogate(text[nextStart])) {
                nextStart++
            }
            start = nextStart
        }

        return chunks
    }

    private fun findSplitBoundary(text: String, start: Int, minEnd: Int, hardEnd: Int): Int {
        val searchFloor = minEnd.coerceAtLeast(start + 1)

        // 1. Paragraph break
        for (i in hardEnd - 1 downTo searchFloor) {
            if (text[i] == '\n' && i > searchFloor && text[i - 1] == '\n') {
                return i + 1
            }
        }

        // 2. Single line break
        for (i in hardEnd - 1 downTo searchFloor) {
            if (text[i] == '\n') {
                return i + 1
            }
        }

        // 3. Sentence ending punctuation
        for (i in hardEnd - 1 downTo searchFloor) {
            val ch = text[i]
            if (ch == '。' || ch == '！' || ch == '？' || ch == '!' || ch == '?' || ch == '；' || ch == ';') {
                return i + 1
            }
            if (ch == '.') {
                val next = if (i + 1 < text.length) text[i + 1] else ' '
                if (next.isWhitespace() || isCjkOrPunct(next)) {
                    return i + 1
                }
            }
        }

        // 4. Whitespace boundary
        for (i in hardEnd - 1 downTo searchFloor) {
            if (text[i] == ' ' || text[i] == '\t') {
                return i + 1
            }
        }

        return hardEnd
    }

    private fun isCjkOrPunct(ch: Char): Boolean {
        val code = ch.code
        return code in 0x4E00..0x9FFF || code in 0x3000..0x303F || code in 0xFF00..0xFFEF
    }
}
