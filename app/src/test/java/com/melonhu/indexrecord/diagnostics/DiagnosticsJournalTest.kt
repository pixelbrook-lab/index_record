package com.melonhu.indexrecord.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class DiagnosticsJournalTest {

    private fun tempFile(): File {
        val dir = Files.createTempDirectory("diag-journal").toFile()
        return File(dir, DiagnosticsJournal.FILE_NAME)
    }

    @Test
    fun appendsAndReadsBackInOrder() {
        val journal = DiagnosticsJournal(tempFile())
        journal.append(DiagnosticsCodec.encodeReceived(3L, "a.b", "1"))
        journal.append(DiagnosticsCodec.encodeReceived(1L, "a.b", "1"))
        journal.append(DiagnosticsCodec.encodeWritten(2L, "", "zhihu", 5))

        val entries = journal.readEntries()
        assertEquals(3, entries.size)
        // 帧和事件来自不同进程，落盘顺序不保证有序；读出来必须按时间排好。
        assertEquals(listOf(1L, 2L, 3L), entries.map { it.timestamp })
    }

    @Test
    fun skipsCorruptLinesInsteadOfFailing() {
        val file = tempFile()
        val journal = DiagnosticsJournal(file)
        journal.append(DiagnosticsCodec.encodeReceived(1L, "a.b", "1"))
        file.appendText("{\"v\":1,\"k\":\"recv\" 半行损坏\n")
        journal.append(DiagnosticsCodec.encodeReceived(2L, "a.b", "1"))

        assertEquals(2, journal.readEntries().size)
    }

    @Test
    fun rotationKeepsNewestEntries() {
        val journal = DiagnosticsJournal(tempFile(), maxBytes = 300, maxLines = 10)
        (1L..40L).forEach { timestamp ->
            journal.append(DiagnosticsCodec.encodeReceived(timestamp, "a.b", "1"))
        }
        val lines = journal.rawLines()
        assertTrue("rotation should cap the file, was ${lines.size}", lines.size <= 10)
        assertEquals(40L, journal.readEntries().last().timestamp)
    }

    @Test
    fun sizeAndClearWork() {
        val file = tempFile()
        val journal = DiagnosticsJournal(file)
        assertEquals(0L, journal.sizeBytes())
        journal.append(DiagnosticsCodec.encodeReceived(1L, "a.b", "1"))
        assertTrue(journal.sizeBytes() > 0L)
        journal.clear()
        assertEquals(0L, journal.sizeBytes())
        assertTrue(journal.rawLines().isEmpty())
    }

    @Test
    fun appendIsIgnoredWhenLineIsBlank() {
        val journal = DiagnosticsJournal(tempFile())
        journal.append("   ")
        journal.append("")
        assertEquals(0, journal.rawLines().size)
    }

    @Test
    fun concurrentAppendsReadsAndRotationStayConsistent() {
        val journal = DiagnosticsJournal(tempFile(), maxBytes = 400, maxLines = 20)
        val writers = (0 until 4).map { worker ->
            Thread {
                for (i in 1..40) {
                    journal.append(DiagnosticsCodec.encodeReceived(worker * 100L + i, "a.b", "1"))
                }
            }
        }
        val readers = (0 until 2).map {
            Thread {
                repeat(40) {
                    journal.readEntries()
                    journal.sizeBytes()
                }
            }
        }
        (writers + readers).forEach { it.start() }
        (writers + readers).forEach { it.join() }
        assertTrue(journal.readEntries().isNotEmpty())
    }
}
