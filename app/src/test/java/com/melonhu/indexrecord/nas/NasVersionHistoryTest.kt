package com.melonhu.indexrecord.nas

import com.google.gson.JsonParser
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.reading.ShelfKey
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.security.MessageDigest

class NasVersionHistoryTest {
    @get:Rule val tmp = TemporaryFolder()
    private val key = ShelfKey("one", RecordIdentity("stage1st", "stage1st_comment_44_1"))
    private val payload = "archived image fixture".encodeToByteArray()
    private val sha = MessageDigest.getInstance("SHA-256").digest(payload).joinToString("") { "%02x".format(it) }
    private val version = 4_503_599_627_370_496L

    private fun sample() = JsonParser.parseString(
        """{
            "archiveId":"one","platform":"stage1st","platformId":"stage1st_comment_44_1",
            "page":0,"total":2,"size":20,"status":"unavailable","complete":true,"lastReadableVersion":$version,
            "items":[{
              "version":$version,"capturedAt":200,"lastSeenAt":400,"observations":2,
              "title":"旧楼","preview":"原文…","status":"visible","body":"原文内容","floor":43,
              "references":["stage1st_comment_44_3"],"imageCount":2,"storedCount":1,
              "images":[{"state":"stored","position":0,"sha256":"$sha"},
                        {"state":"unverified","position":1,"sha256":null}]
            }]
        }""").asJsonObject

    @Test fun onlySelectedVersionGetsTheBodyAndItsOwnAttribution() {
        val v = NasVersionHistory.parse(key, sample(), version)
        assertEquals(version, v.lastReadable)
        assertEquals("unavailable", v.status)
        val item = v.items.single()
        assertEquals(43L, item.floor)
        assertEquals("原文内容", item.body)
        assertEquals("visible", item.status)
        assertEquals(sha, item.images.first().sha)
        assertEquals("unverified", item.images.last().state)
        assertEquals(listOf("stage1st_comment_44_3"), item.references)
        val list = sample()
        list.getAsJsonArray("items")[0].asJsonObject.remove("images")
        assertEquals("原文…", NasVersionHistory.parse(key, list, null).items.single().body)
    }

    @Test fun rejectsCrossLibraryVersionAndMissingImageIdentity() {
        assertTrue(runCatching { NasVersionHistory.parse(key.copy(archive = "other"), sample(), version) }.isFailure)
        assertTrue(runCatching { NasVersionHistory.parse(key, sample(), version - 1) }.isFailure)
        val other = sample().apply { addProperty("platformId", "stage1st_comment_44_2") }
        assertTrue(runCatching { NasVersionHistory.parse(key, other, version) }.isFailure)
        val invalid = sample()
        invalid.getAsJsonArray("items").first().asJsonObject
            .getAsJsonArray("images").first().asJsonObject.remove("sha256")
        assertTrue(runCatching { NasVersionHistory.parse(key, invalid, version) }.isFailure)
    }

    @Test fun historicalImageCannotBeReplacedByAnotherRevisionOrAnOversizedStream() {
        val file = File(tmp.root, "history.bin")
        NasVersionHistory.copyImage(payload.inputStream(), file, sha)
        assertArrayEquals(payload, file.readBytes())
        assertThrows(IOException::class.java) {
            NasVersionHistory.copyImage("later image".byteInputStream(), file, sha)
        }
        assertFalse(file.exists())
        assertThrows(IOException::class.java) {
            NasVersionHistory.copyImage(payload.inputStream(), file, sha, budget = 2)
        }
        assertFalse(file.exists())
    }
}
