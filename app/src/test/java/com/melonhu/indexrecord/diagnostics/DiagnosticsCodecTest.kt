package com.melonhu.indexrecord.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticsCodecTest {

    @Test
    fun receivedRoundTrips() {
        val line = DiagnosticsCodec.encodeReceived(DiagnosticsFixtures.BASE_TIME, DiagnosticsFixtures.ZHIHU, "10.5.2")
        val entry = DiagnosticsCodec.decode(line) as JournalEntry.Received
        assertEquals(DiagnosticsFixtures.BASE_TIME, entry.timestamp)
        assertEquals(DiagnosticsFixtures.ZHIHU, entry.hostApp)
        assertEquals("10.5.2", entry.hostVersion)
    }

    @Test
    fun captureRoundTripsNotesAndOutcome() {
        val event = CaptureEvent(
            timestamp = DiagnosticsFixtures.BASE_TIME,
            hostApp = DiagnosticsFixtures.ZHIHU,
            hostVersion = "10.5.2",
            outcome = CaptureOutcome.PARTIAL,
            records = 4,
            notes = listOf(DiagnosticNote("capture.answer", "missing id for answer 123456789")),
            sampleUrl = "https://www.zhihu.com/question/123456/answer/987654?utm=x"
        )
        val decoded = DiagnosticsCodec.decode(DiagnosticsCodec.encodeCapture(event)) as JournalEntry.Capture
        assertEquals(CaptureOutcome.PARTIAL, decoded.event.outcome)
        assertEquals(4, decoded.event.records)
        assertEquals(1, decoded.event.notes.size)
        assertEquals("capture.answer", decoded.event.notes.first().stage)
        // 消息里的长数字 ID 与链接查询串都已在编码阶段抹掉。
        assertFalse(decoded.event.notes.first().message.contains("123456789"))
        assertFalse(decoded.event.sampleUrl.contains("utm"))
        assertTrue(decoded.event.sampleUrl.contains("zhihu.com"))
    }

    @Test
    fun frameRoundTripsCounts() {
        val frame = HookFrame(
            timestamp = DiagnosticsFixtures.BASE_TIME,
            hostApp = DiagnosticsFixtures.ZHIHU,
            hits = 20,
            enqueued = 17,
            rejectedContentType = 2,
            rejectedEmptyBody = 1,
            enqueueFailures = 0
        )
        val decoded = DiagnosticsCodec.decode(DiagnosticsCodec.encodeFrame(frame)) as JournalEntry.Frame
        assertEquals(20L, decoded.frame.hits)
        assertEquals(17L, decoded.frame.enqueued)
        assertEquals(2L, decoded.frame.rejectedContentType)
        assertEquals(1L, decoded.frame.rejectedEmptyBody)
    }

    @Test
    fun writtenRoundTripsPlatform() {
        val line = DiagnosticsCodec.encodeWritten(
            DiagnosticsFixtures.BASE_TIME,
            hostApp = "",
            platform = "douban",
            records = 7
        )
        val decoded = DiagnosticsCodec.decode(line) as JournalEntry.Written
        assertEquals("douban", decoded.platform)
        assertEquals(7, decoded.records)
        assertEquals("", decoded.hostApp)
    }

    @Test
    fun decodeRejectsIncompleteEnvelopes() {
        assertNull(DiagnosticsCodec.decode("{\"v\":1,\"k\":\"cap\",\"t\":1,\"h\":\"x\"}")) // 缺 outcome
        assertNull(DiagnosticsCodec.decode("{\"v\":1,\"k\":\"frame\",\"t\":1,\"h\":\"x\"}")) // 缺 counts
        assertNull(DiagnosticsCodec.decode("{\"v\":1,\"k\":\"nope\",\"t\":1,\"h\":\"x\"}"))
        assertNull(DiagnosticsCodec.decode("{\"v\":1,\"k\":\"recv\",\"h\":\"x\"}")) // 缺时间
        assertNull(DiagnosticsCodec.decode("{\"v\":1,\"k\":\"recv\",\"t\":0,\"h\":\"x\"}"))
    }

    @Test
    fun decodeToleratesExtraFields() {
        val line = "{\"v\":1,\"k\":\"recv\",\"t\":5,\"h\":\"a.b\",\"hv\":\"1.0\",\"future\":true}"
        val entry = DiagnosticsCodec.decode(line) as JournalEntry.Received
        assertEquals(5L, entry.timestamp)
        assertEquals("1.0", entry.hostVersion)
    }

    @Test
    fun encodedLineIsAlwaysSingleLine() {
        val line = DiagnosticsCodec.encodeCapture(
            CaptureEvent(
                timestamp = 1L,
                hostApp = "a.b",
                hostVersion = "1",
                outcome = CaptureOutcome.FAILED,
                records = 0,
                notes = listOf(DiagnosticNote("stage", "message\nwith\nnewlines"))
            )
        )
        assertFalse(line.contains("\n"))
    }
}
