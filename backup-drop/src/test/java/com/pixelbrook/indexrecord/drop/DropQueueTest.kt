package com.pixelbrook.indexrecord.drop

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.FileNotFoundException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class DropQueueTest {
    @get:Rule val tmp = TemporaryFolder()
    private val key = "ird_" + "z".repeat(43)
    private fun pair(url:String,token:String=key) = Pairing.parse("""{"url":"$url","token":"$token"}""")
    private fun example() = tmp.newFile().apply {
        ZipOutputStream(outputStream()).use { z ->
            z.putNextEntry(ZipEntry("manifest.json"))
            z.write("""{"format":"index_record_backup","version":1}""".toByteArray())
            z.putNextEntry(ZipEntry("records.jsonl"))
        }
    }

    @Test fun cleartextLimitedToPrivateIpv4AndLoopback() {
        for (url in listOf("http://example.org","http://10.0.0.1.example.org","http://127.1",
            "https://a:b@example.org","https://example.org/?url=x","ftp://example.org","http://172.32.0.1")) {
            assertThrows(IllegalArgumentException::class.java) { pair(url) }
        }
        assertEquals(32,pair("https://example.org/").scope.length)
        assertEquals(32,pair("http://127.0.0.1:8787").scope.length)
        assertThrows(IllegalArgumentException::class.java){pair("https://example.org","irnas_not_allowed")}
        assertThrows(IllegalArgumentException::class.java){pair("https://example.org").connect("../admin")}
    }

    @Test fun unpublishedAndInterruptedFilesNeverEnterDeliveryList() {
        val queue = DropQueue(tmp.root,pair("https://example.org").scope)
        val item = queue.create("backup.zip")
        assertFalse(item.zip.exists())
        item.begin().writeText("truncated")
        item.seal(true)
        assertFalse(item.zip.exists())
        assertThrows(Refused::class.java){item.recover()}
        assertFalse(item.zip.exists())
        assertThrows(FileNotFoundException::class.java){item.begin()}
    }

    @Test fun completedFileSurvivesRestartButCannotMoveToAnotherAccount() {
        val url = "https://example.org"
        val queue = DropQueue(tmp.root,pair(url).scope)
        val item = queue.create("example.zip")
        val original=example()
        original.copyTo(item.begin(),true)
        val restarted=DropQueue(tmp.root,pair(url).scope)
        val found=restarted.resolve(item.id)
        assertTrue(found.recover())
        assertEquals(archiveDigest(original),archiveDigest(found.zip))
        assertThrows(FileNotFoundException::class.java){found.begin()}
        val other=DropQueue(tmp.root,pair(url,"ird_"+"y".repeat(43)).scope)
        assertThrows(FileNotFoundException::class.java){other.resolve(found.id)}
        assertTrue(other.items().isEmpty())
        assertThrows(FileNotFoundException::class.java){queue.resolve(queue.root+":..")}
    }

    @Test fun sameNamesUseIndependentSpoolPaths() {
        val queue = DropQueue(tmp.root,pair("https://example.org").scope)
        val first=queue.create("same.zip")
        val other=queue.create("same.zip")
        assertNotEquals(first.id,other.id)
        example().copyTo(first.begin(),true)
        first.seal(false)
        assertTrue(first.zip.isFile)
        assertFalse(other.zip.isFile)
    }
}
