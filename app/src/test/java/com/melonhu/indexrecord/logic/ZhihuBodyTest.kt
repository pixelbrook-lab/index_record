package com.melonhu.indexrecord.logic

import com.melonhu.indexrecord.data.model.RawData
import com.melonhu.indexrecord.data.model.ZhihuBody
import com.melonhu.indexrecord.data.model.zhihuBody
import com.melonhu.indexrecord.parser.ParserRegistry
import org.junit.Assert.*
import org.junit.Test

class ZhihuBodyTest {
    private fun answer(fields: String, stamp: Long = 1100L, api: Boolean = true) =
        ("https://" + (if (api) "api.zhihu.com/v4" else "www.zhihu.com/api/v4") + "/answers/77").let { url ->
            val response = """{"id":77,"question":{"id":123,"title":"题目"},"author":{"name":"作者"},$fields}"""
            ParserRegistry.parseResult(RawData(url=url, json=response, hostApp="com.zhihu.android",
                timestamp=stamp), url).records.single()
        }

    @Test fun snapshotPreservesOriginalWhileSummaryRefreshesOnlyCounters() {
        val storage = MemoryRecordRepository()
        val persistence = RecordPersistence(storage)
        val original = answer(""""content":"<p>有出处的正文</p>"""", 1000, false)
        val incoming = answer(""""excerpt":"较长的摘要也不能把正文替换掉","voteup_count":7""")
        assertEquals(ZhihuBody.EXCERPT, incoming.zhihuBody())
        assertFalse(incoming.zhihuBody().canShareAsAnswer)
        persistence.persist(original)
        persistence.persist(incoming)
        val row = storage.rows.values.single()
        assertEquals(ZhihuBody.BODY, row.zhihuBody())
        assertEquals(original.content, row.content)
        assertEquals(original.sourceUrl, row.sourceUrl)
        assertTrue(row.extraMetadata.contains("voteup_count"))
        assertEquals(1100L, row.captureTime)
        persistence.persist(answer(""""content":"已改短"""", 1200))
        assertEquals("已改短", storage.rows.values.single().content)
    }

    @Test fun oldUnknownIsNotGuessedFromLengthAndImportsRespectKnownPartials() {
        val storage = MemoryRecordRepository()
        val persistence = RecordPersistence(storage)
        persistence.persist(answer(""""content":"旧记录"""", 1000).copy(extraMetadata="{}"))
        val partial = answer(""""content":"部分正文","content_need_truncated":true""")
        assertEquals(ZhihuBody.PARTIAL,partial.zhihuBody())
        persistence.mergeImportedRecord(partial)
        assertEquals("旧记录", storage.rows.values.single().content)
        assertEquals(ZhihuBody.UNKNOWN, storage.rows.values.single().zhihuBody())
    }

    @Test fun oldFullImportCanFillNewerExcerpt() {
        val storage = MemoryRecordRepository()
        val persistence = RecordPersistence(storage)
        persistence.persist(answer(""""excerpt":"一段摘要，不能当作全文"""", 1200))
        persistence.mergeImportedRecord(answer(""""content":"正文"""", 1000))
        assertEquals("正文",storage.rows.values.single().content)
        assertEquals(ZhihuBody.BODY,storage.rows.values.single().zhihuBody())
    }
}
