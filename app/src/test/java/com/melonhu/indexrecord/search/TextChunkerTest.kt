package com.melonhu.indexrecord.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TextChunkerTest {

    @Test
    fun emptyAndShortTextProduceSingleChunk() {
        val empty = TextChunker.chunk("")
        assertEquals(1, empty.size)
        assertEquals(TextChunk(0, 0, 0, ""), empty[0])

        val shortText = "短文本不需要切分。".repeat(20) // 180 chars <= 500
        val shortChunks = TextChunker.chunk(shortText)
        assertEquals(1, shortChunks.size)
        assertEquals(0, shortChunks[0].charStart)
        assertEquals(shortText.length, shortChunks[0].charEnd)
        assertEquals(shortText, shortChunks[0].text)

        val exact500 = "字".repeat(500)
        val exactChunks = TextChunker.chunk(exact500)
        assertEquals(1, exactChunks.size)
        assertEquals(500, exactChunks[0].text.length)
    }

    @Test
    fun longTextSplitsInto500CharChunksWithOverlapAndExactOffsets() {
        val text = buildString {
            repeat(120) { idx ->
                append("这是第${idx}段测试文本，用于验证长内容按五百字分块并且保留上下文重叠。")
            }
        }
        assertTrue(text.length > 3000)

        val chunks = TextChunker.chunk(text)
        assertTrue(chunks.size >= 6)
        assertEquals(0, chunks.first().charStart)
        assertEquals(text.length, chunks.last().charEnd)

        chunks.forEachIndexed { i, chunk ->
            assertEquals(i, chunk.index)
            assertTrue(chunk.text.length <= TextChunker.CHUNK_SIZE)
            assertEquals(text.substring(chunk.charStart, chunk.charEnd), chunk.text)
            if (i > 0) {
                val prev = chunks[i - 1]
                assertTrue(chunk.charStart > prev.charStart)
                assertTrue(chunk.charStart < prev.charEnd)
                assertTrue(chunk.charEnd > prev.charEnd)
            }
        }
    }

    @Test
    fun prefersParagraphAndSentenceBoundariesOverMidDecimalOrHardCut() {
        val part1 = "前文介绍" + "a".repeat(360) + "，数值是3.14159。\n\n"
        val part2 = "第二段开始" + "b".repeat(300)
        val text = part1 + part2

        val chunks = TextChunker.chunk(text)
        assertTrue(chunks.size >= 2)
        assertEquals(part1.length, chunks[0].charEnd)
        assertFalse(chunks[0].text.endsWith("3."))
    }

    @Test
    fun doesNotSplitSurrogatePairsAcrossChunkBoundary() {
        val text = "😀".repeat(300) // 600 UTF-16 chars -> crosses 500-char boundary
        val chunks = TextChunker.chunk(text)
        assertTrue(chunks.size >= 2)
        for (chunk in chunks) {
            assertFalse(Character.isHighSurrogate(chunk.text.last()))
            assertFalse(Character.isLowSurrogate(chunk.text.first()))
        }
    }

    @Test
    fun respectsMaxChunksCap() {
        val huge = "x".repeat(40_000)
        val chunks = TextChunker.chunk(huge, maxChunks = 10)
        assertEquals(10, chunks.size)
    }

    @Test
    fun aggregateTextHitsDeduplicatesByRecordUsingMaxSimilarityAndPreservesLegacyHits() {
        val rawHits = listOf(
            TextVectorHit(id = 101L, isChunk = true, similarity = 0.88f),
            TextVectorHit(id = 102L, isChunk = true, similarity = 0.72f),
            TextVectorHit(id = 55L, isChunk = false, similarity = 0.81f), // legacy record 55
            TextVectorHit(id = 103L, isChunk = true, similarity = 0.93f)  // better chunk for same record
        )
        val chunkInfoMap = mapOf(
            101L to TextChunkInfo(chunkId = 101L, recordId = 10L, chunkIndex = 0, charStart = 0, charEnd = 500),
            102L to TextChunkInfo(chunkId = 102L, recordId = 10L, chunkIndex = 1, charStart = 420, charEnd = 920),
            103L to TextChunkInfo(chunkId = 103L, recordId = 10L, chunkIndex = 4, charStart = 1600, charEnd = 2100)
        )

        val aggregated = HybridSearchEngine.aggregateTextHits(rawHits, chunkInfoMap, limit = 10)
        assertEquals(listOf(10L, 55L), aggregated.hits.map { it.id })
        assertEquals(0.93f, aggregated.hits[0].similarity, 0.0001f)
        assertEquals(0.81f, aggregated.hits[1].similarity, 0.0001f)
        assertEquals(103L, aggregated.bestChunksByRecord[10L]?.chunkId)
        assertEquals(null, aggregated.bestChunksByRecord[55L])
    }
}
