package com.melonhu.indexrecord.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 这个测试的价值在于「跨语言契约」：帧由宿主进程里的 Java 类生成，
 * 由应用进程里的 Kotlin 编解码器解析。两边一旦对不上，漏斗会静默归零。
 */
class HookCountersTest {

    @Test
    fun drainReportsAndResetsEveryCounter() {
        val counters = HookCounters()
        counters.onHit()
        counters.onHit()
        counters.onRejectedContentType()
        counters.onRejectedEmptyBody()
        counters.onEnqueue(true)
        counters.onEnqueue(false)

        val frame = DiagnosticsCodec.decode(counters.drainJson(1_763_000_000_000L, "com.zhihu.android"))
            as JournalEntry.Frame
        assertEquals(2L, frame.frame.hits)
        assertEquals(1L, frame.frame.rejectedContentType)
        assertEquals(1L, frame.frame.rejectedEmptyBody)
        assertEquals(1L, frame.frame.enqueued)
        assertEquals(1L, frame.frame.enqueueFailures)
        assertEquals("com.zhihu.android", frame.frame.hostApp)

        assertFalse(counters.hasData())
    }

    @Test
    fun shouldFlushWaitsForDataAndInterval() {
        val counters = HookCounters()
        assertFalse(counters.shouldFlush(1_000L, 60_000L))

        counters.onHit()
        assertTrue("first sample flushes immediately", counters.shouldFlush(1_000L, 60_000L))
        counters.drainJson(1_000L, "a.b")

        counters.onHit()
        assertFalse(counters.shouldFlush(60_999L, 60_000L))
        assertTrue(counters.shouldFlush(61_000L, 60_000L))
    }

    @Test
    fun shouldFlushAfterClockRollback() {
        val counters = HookCounters()
        counters.onHit()
        counters.drainJson(1_000_000L, "a.b")

        counters.onHit()
        assertTrue("clock moved backwards; do not stall forever", counters.shouldFlush(500_000L, 60_000L))
    }

    @Test
    fun escapesHostAppForJson() {
        val counters = HookCounters()
        counters.onHit()
        val raw = counters.drainJson(1L, "weird\"host\\name")
        val decoded = DiagnosticsCodec.decode(raw) as JournalEntry.Frame
        assertEquals("weird\"host\\name", decoded.frame.hostApp)
    }

    @Test
    fun diagnosticProtocolMatchesRecorderContract() {
        assertTrue(DiagnosticProtocol.isDiagnosticUrl(DiagnosticProtocol.URL_FUNNEL))
        assertTrue(DiagnosticProtocol.isDiagnosticUrl("index-record-diag://anything"))
        assertFalse(DiagnosticProtocol.isDiagnosticUrl("https://www.zhihu.com/api/v4/answers/1"))
        assertFalse(DiagnosticProtocol.isDiagnosticUrl(""))
    }
}
