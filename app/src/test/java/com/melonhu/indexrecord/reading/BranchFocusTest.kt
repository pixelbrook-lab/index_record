package com.melonhu.indexrecord.reading

import com.google.gson.JsonParser
import com.melonhu.indexrecord.data.model.RecordIdentity
import org.junit.Assert.*
import org.junit.Test

class BranchFocusTest {
    private val key = RecordIdentity.of("stage1st", "stage1st_comment_42_91")
    private val request = BranchQuery(key, filter = "images", mode = "updates", since = 777, page = 2)
    private fun sample() = JsonParser.parseString(
        """{
          "ok":true,"archiveId":"archive-1","page":2,"size":30,"total":61,
          "scope":"branch","platform":"stage1st","platformId":"stage1st_comment_42_91",
          "anchor":{"excerpt":"起始楼层"},"followedAt":1234,"ownerKnown":true,
          "summary":{"count":81,"new":56,"late":5,"images":64,"links":7,"versions":2},
          "items":[{"platform":"stage1st","platformId":"stage1st_comment_42_83",
                    "floor":12,"kind":"late","relation":"quote","images":true,
                    "excerpt":"有新图","captureTime":3456}]
        }"""
    ).asJsonObject

    @Test fun carriesEveryFilterAndPreservesTypeAndCounters() {
        assertEquals("branches/view", request.path)
        assertEquals(mapOf("platform" to "stage1st", "platformId" to key.contentId, "mode" to "updates",
            "page" to "2", "size" to "30", "scope" to "branch","filterBy" to "images", "since" to "777"), request.params)
        val result = BranchFocus.parse("archive-1", request, sample())
        assertEquals(61, result.total)
        assertEquals(81, result.summary?.count)
        assertEquals(56, result.summary?.fresh)
        assertEquals(5, result.summary?.late)
        val entry = result.items.single()
        assertEquals("quote", entry.relation)
        assertEquals("late", entry.kind)
        assertTrue(entry.images)
        assertEquals(12L, entry.floor)
    }

    @Test fun rejectsResponsesFromAnotherLibraryPageOrAnchor() {
        fun failed(request: BranchQuery, archive: String = "archive-1") =
            runCatching { BranchFocus.parse(archive, request, sample()) }.isFailure
        assertTrue(failed(request, "archive-2"))
        assertTrue(failed(request.copy(page = 1)))
        assertTrue(failed(request.copy(topic = true)))
        assertTrue(failed(request.copy(target = key.copy(contentId = "stage1st_comment_42_92"))))
        val unexpected = sample()
        unexpected["items"].asJsonArray[0].asJsonObject.addProperty("platform", "zhihu")
        assertTrue(runCatching { BranchFocus.parse("archive-1", request, unexpected) }.isFailure)
    }

    @Test fun staleFollowWithoutBodyCanStillBeRemoved() {
        val shelf = BranchQuery()
        assertEquals("branches", shelf.path)
        assertEquals(setOf("page", "size"), shelf.params.keys)
        val json = JsonParser.parseString("""{"ok":true,"archiveId":"one","page":0,"size":30,"total":1,
          "items":[{"platform":"zhihu","platformId":"zhihu_comment_73","followedAt":900,"stored":false}]}""")
        val result = BranchFocus.parse("one", shelf, json.asJsonObject)
        assertNull(result.summary)
        assertFalse(result.items.single().stored)
        assertEquals(900L, result.items.single().followedAt)
    }
}
