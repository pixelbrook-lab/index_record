package com.melonhu.indexrecord.reading

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.melonhu.indexrecord.data.model.DetailRecord
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.nas.NasConfigSnapshot
import com.melonhu.indexrecord.nas.NasHttpFailure
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class FocusSyncTest {
    @get:Rule val tmp = TemporaryFolder()
    private val path get() = File(tmp.root, "focus.sqlite")
    private val cfg = NasConfigSnapshot(enabled = true, lanBaseUrl = "https://nas.example", bearerToken = "local")
    private val ref = TopicRef(ShelfKey("shelf", RecordIdentity("stage1st", "stage1st_post_5")),
        "stage1st_comment_5_7", "讨论")
    private fun response(archive: String = "shelf") = JsonObject().apply {
        addProperty("ok", true)
        addProperty("archiveId", archive)
    }
    private fun item() = ref.payload().apply {
        addProperty("state", "followed"); addProperty("changedAt", 100L)
        addProperty("title", "归档"); addProperty("stored", true)
    }

    @Test fun onlyExactReceiptOfOriginalArchiveConfirmsEvents() = runBlocking {
        FocusStore(path).use { store ->
            val visit = Visit(ref, 4000)
            store.note(visit, true)
            var attempt = 0
            val sync = FocusSync(store, {}) { _, id, route, _, body ->
                assertEquals("visits", route); assertEquals("shelf", id)
                val wire = body!!.getAsJsonArray("visits").single().asJsonObject
                assertEquals(visit.id, wire["eventId"].asString)
                assertFalse(wire.has("title"))
                attempt++
                when (attempt) {
                    1 -> throw IOException("connection interrupted")
                    2 -> response("different").apply { add("accepted", JsonArray().apply { add(visit.id) }) }
                    3 -> response().apply { add("accepted", JsonArray()) }
                    else -> response().apply { add("accepted", JsonArray().apply { add(visit.id) }) }
                }
            }
            assertFalse(sync.flush(cfg, "shelf") { false })
            assertEquals(0, attempt)
            repeat(3) {
                assertTrue(runCatching { sync.flush(cfg, "shelf") { true } }.isFailure)
                assertEquals(listOf(visit), store.pendingVisits("shelf"))
            }
            assertFalse(sync.flush(cfg, "shelf") { true })
            assertTrue(store.pendingVisits("shelf").isEmpty())
        }
    }

    @Test fun incorrectMembershipDoesNotLoseUnrelatedVisitsOrRetryForever() = runBlocking {
        FocusStore(path).use { store ->
            val rejected = Visit(ref, 1000)
            store.note(rejected, true)
            store.note(Visit(ref.copy(platformId = "stage1st_comment_5_8"), 2000), true)
            var ok = 0
            val sync = FocusSync(store, {}) { _, _, _, _, body ->
                val ids = body!!.getAsJsonArray("visits").map { it.asJsonObject["eventId"].asString }
                if (rejected.id in ids) throw NasHttpFailure(422)
                ok++
                response().apply { add("accepted", JsonArray().also { a -> ids.forEach(a::add) }) }
            }
            assertFalse(sync.flush(cfg, "shelf") { true })
            assertTrue(store.pendingVisits("shelf").isEmpty())
            assertEquals(1, ok)
            assertEquals(2, store.opened(ref.key, 0).size)
        }
    }

    @Test fun delayedFollowUsesClientClockButCannotOverwriteAnInterveningTap() = runBlocking {
        FocusStore(path).use { store ->
            store.select(ref, FocusState.FOLLOWED, 100, 55L, true)
            val sync = FocusSync(store, {}, { 10_000L }) { _, _, route, _, body ->
                assertEquals("focus", route)
                assertTrue(body!!["offline"].asBoolean)
                assertEquals("followed", body["state"].asString)
                store.select(ref, FocusState.MUTED, 500, null, true)
                response().apply { add("item", item()) }
            }
            assertFalse(sync.flush(cfg, "shelf") { true })
            assertEquals(FocusState.MUTED, store.pendingTopics("shelf").single().state)
        }
    }

    @Test fun currentListAndNewOnlyAreReadOnlyAndDropOnlyTheVisitedItem() = runBlocking {
        FocusStore(path).use { store ->
            store.note(Visit(ref, 900), true)
            val sync = FocusSync(store, {}) { _, _, route, params, body ->
                assertNull(body)
                response().apply {
                    addProperty("page", 0)
                    if (route == "focus/list") {
                        assertEquals("followed", params["scope"])
                        addProperty("total", 1)
                        add("items", JsonArray().apply { add(item()) })
                    } else {
                        assertEquals("changes", route)
                        assertEquals(ref.topicId, params["topicId"])
                        addProperty("total", 2)
                        add("items", JsonArray().apply {
                            for (id in listOf("7", "8")) add(JsonObject().apply {
                                addProperty("platform", ref.platform)
                                addProperty("topicId", ref.topicId)
                                addProperty("platformId", "stage1st_comment_5_$id")
                                addProperty("captureTime", 500)
                                addProperty("kind", "late")
                            })
                        })
                    }
                }
            }
            sync.refresh(cfg, "shelf", FocusSection.FOLLOWED)
            val focus = store.list("shelf", FocusSection.FOLLOWED, 1000).single()
            val row = sync.changes(cfg, focus, 0).items.single()
            assertEquals("stage1st_comment_5_8", row.ref.platformId)
            assertTrue(row.late)
            assertTrue(store.pendingTopics("shelf").isEmpty())
            assertEquals(1, store.pendingVisits("shelf").size)
        }
    }

    @Test fun arrivalUsesIdNotClockAndDeduplicatesRoles() {
        val prior = DetailRecord(id = 5, platform = "twitter", platformId = "twitter_tweet_1", captureTime = 10)
        val late = prior.copy(id = 9, platformId = "twitter_comment_2", captureTime = 2)
        val rows = listOf(prior, prior.copy(id = 8, platformId = "twitter_comment_1"), late)
        assertEquals(listOf(late), localArrivals(rows, 6, emptySet()))
        assertTrue(localArrivals(rows, 6, setOf(late.identity)).isEmpty())
    }
}
