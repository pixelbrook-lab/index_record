package com.melonhu.indexrecord.share

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream

class HtmlSaveTest {
    @get:Rule val temp = TemporaryFolder()
    private val busy = mutableListOf<Boolean>()
    private val results = mutableListOf<HtmlSaveResult>()
    private val request = HtmlSaveRequest({ busy += it }, { results += it })

    @Test fun savingBindsTheChosenFileAndClosesTheOutput() = runBlocking {
        val selected = temp.newFile("选段.html").apply { writeText("节选".repeat(3000)) }
        val other = temp.newFile("全文.html").apply { writeText("不应保存") }
        request.start(selected) { assertEquals(selected.name, it) }
        request.start(other) { fail("a second tap must not replace the selected preview") }
        val output = object : ByteArrayOutputStream() {
            var closed = false
            override fun close() { closed = true; super.close() }
        }
        request.finish { output }
        assertTrue(output.closed)
        assertArrayEquals(selected.readBytes(), output.toByteArray())
        assertEquals(listOf(HtmlSaveResult.SAVED), results)
        assertEquals(listOf(true, false), busy)
    }

    @Test fun cancellingOrFailingThePickerClearsTheRequestAndCannotWriteAStaleFile() = runBlocking {
        val file = temp.newFile()
        request.start(file) {}
        request.finish(null)
        assertTrue(results.isEmpty())
        request.start(file) { throw IllegalStateException() }
        request.finish { error("no pending source") }
        assertEquals(listOf(HtmlSaveResult.PICKER_FAILED, HtmlSaveResult.MISSING_SOURCE), results)
        assertEquals(listOf(true, false, true, false, false), busy)
    }

    @Test fun unavailableOutputChangedSourceAndCloseErrorsAreNotSuccesses() = runBlocking {
        val file = temp.newFile().apply { writeText("<html>") }
        request.start(file) {}
        request.finish { null }
        request.start(file) {}
        request.finish { file.appendText("changed"); ByteArrayOutputStream() }
        request.start(file) {}
        request.finish { object : ByteArrayOutputStream() {
            override fun close() { throw IOException("flush failed") }
        } }
        assertEquals(List(3) { HtmlSaveResult.WRITE_FAILED }, results)
        assertEquals(List(6) { it % 2 == 0 }, busy)
    }

    @Test fun cancellationPropagatesClosesTheStreamAndAllowsAnotherSave() = runBlocking {
        val file = temp.newFile().apply { writeText("<html>") }
        var closed = false
        request.start(file) {}
        val cancelled = runCatching {
            request.finish { object : OutputStream() {
                override fun write(value: Int) { throw CancellationException() }
                override fun close() { closed = true }
            } }
        }
        assertTrue(cancelled.exceptionOrNull() is CancellationException)
        assertTrue(closed)
        assertTrue(results.isEmpty())
        request.start(file) {}
        request.finish { ByteArrayOutputStream() }
        assertEquals(listOf(HtmlSaveResult.SAVED), results)
        assertEquals(listOf(true, false, true, false), busy)
    }
}
