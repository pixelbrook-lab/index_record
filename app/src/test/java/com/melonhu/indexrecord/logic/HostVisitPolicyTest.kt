package com.melonhu.indexrecord.logic

import com.melonhu.indexrecord.data.model.RawData
import com.melonhu.indexrecord.hook.Stage1stHook
import com.melonhu.indexrecord.hook.Stage1stVisits
import com.melonhu.indexrecord.parser.ParseResult
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class HostVisitPolicyTest {
    private val id = "12345678-1234-4234-9234-bfade86567f9"
    private val raw = RawData(id = 100, hostApp = Stage1stHook.HOST_APP, url = Stage1stVisits.EVENT,
        json = """{"tid":"245","eventId":"$id"}""", timestamp = 4000L)

    @Test fun explicitActivityQueueIsIndependentOfNetworkCaptures() {
        val visits = mutableListOf<String>()
        val p = HostVisitPolicy { tid, eventId, at ->
            assertEquals("245", tid)
            assertEquals(4000L, at)
            visits.add(eventId)
        }
        val pipeline = CaptureProcessing(listOf(p))
        val repo = MemoryRecordRepository()
        val writer = RecordPersistence(repo)
        assertFalse(p.canHandle(raw.copy(url = "https://bbs.saraba1st.com/2b/api/mobile/index.php?module=viewthread"), ""))
        assertFalse(p.canHandle(raw.copy(hostApp = "other"), ""))
        assertTrue(p.canHandle(raw, ""))
        val event = pipeline.parse(raw, writer) { throw it }
        assertTrue(event.result is ParseResult.Ignored)
        assertArrayEquals(longArrayOf(100), pipeline.persist(listOf(event), writer))
        assertTrue(repo.rows.isEmpty())
        assertEquals(listOf(id), visits)
        p.parse(raw.copy(json = "{}"), "")
        p.parse(raw.copy(json = raw.json.replace("245", "-3")), "")
        p.parse(raw.copy(json = raw.json.replace(id, "not-an-id")), "")
        assertEquals(1, visits.size)
    }

    @Test fun storageErrorLeavesRawVisitAvailableForRetry() {
        val pipeline = CaptureProcessing(listOf(HostVisitPolicy { _, _, _ -> throw IOException("full") }))
        val writer = RecordPersistence(MemoryRecordRepository())
        val event = pipeline.parse(raw, writer) { assertTrue(it is IOException) }
        assertTrue(event.result is ParseResult.Failure)
        assertTrue(pipeline.persist(listOf(event), writer).isEmpty())
    }
}
