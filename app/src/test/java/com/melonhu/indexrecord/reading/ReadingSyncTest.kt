package com.melonhu.indexrecord.reading

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.nas.NasConfigSnapshot
import com.melonhu.indexrecord.nas.SearchHttpFailure
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class ReadingSyncTest {
    @get:Rule val tmp = TemporaryFolder()
    private val file get() = File(tmp.root, "records.sqlite")
    private val cfg = NasConfigSnapshot(true, "https://nas.example", bearerToken = "test")
    private fun mark(n: Int = 1, topic: Int = 42) = ReadingMark.opened("one",
        UniversalRecord(platform = "stage1st", platformId = "stage1st_comment_${topic}_$n",
            recordType = "comment", captureTime = 100L + n, title = "主题 $topic"), null, 500L + n, true)!!
    private fun success(body: JsonObject?) = JsonObject().apply {
        addProperty("ok", true)
        add("progress", body)
    }

    @Test fun retryAfterNetworkFailureAndProcessRestartIsIsolatedByArchive() = runBlocking {
        val a = mark()
        val b = a.copy(key = a.key.copy(archive = "two"), title = "Other library")
        ReadingStore(file).use { db ->
            db.merge(a, local = true)
            db.merge(b, local = true)
            val sync = ReadingSync(db, {}) { _, _, _, _, _ -> throw IOException("offline") }
            assertTrue(runCatching { sync.flush(cfg, "one") }.isFailure)
            assertEquals(a, db.progress(a.key))
        }
        ReadingStore(file).use { db ->
            var count = 0
            val sync = ReadingSync(db, {}) { _, archive, path, params, payload ->
                assertEquals("one", archive)
                assertEquals("progress", path)
                assertTrue(params.isEmpty())
                count++
                success(payload)
            }
            sync.flush(cfg.copy(detailFallbackEnabled = false), "one")
            sync.flush(cfg.copy(enabled = false), "one")
            assertEquals(0, count)
            sync.flush(cfg, "one")
            sync.flush(cfg, "one")
            assertEquals(1, count)
            assertEquals(a.copy(dirty = false), db.progress(a.key))
            assertEquals(listOf(b), db.recent("two", dirtyOnly = true))
        }
    }

    @Test fun latePutOrGetCannotAcknowledgeANewerOpen() = runBlocking {
        ReadingStore(file).use { db ->
            db.merge(mark(), local = true)
            val newer = mark(2)
            val sync = ReadingSync(db, {}) { _, _, _, _, payload ->
                if (payload != null) db.merge(newer, local = true)
                success(mark().payload())
            }
            sync.flush(cfg, "one")
            sync.pull(cfg, newer.key)
            assertEquals(listOf(newer), db.recent("one", dirtyOnly = true))
            val winning = mark(9)
            ReadingSync(db, {}) { _, _, _, _, _ -> success(winning.payload()) }.flush(cfg, "one")
            assertEquals(winning.copy(dirty = false), db.progress(newer.key))
        }
    }

    @Test fun aRemotePositionOnANewPhoneOutranksOpeningOnlyTheRoot() = runBlocking {
        val prior = mark()
        val main = prior.copy(platformId = prior.key.identity.contentId, openedAt = 900)
        ReadingStore(file).use { db ->
            db.merge(main, local = true)
            var count = 0
            val sync = ReadingSync(db, {}) { _, _, _, params, payload ->
                count++
                assertNull(payload)
                assertEquals("stage1st_post_42", params["topicId"])
                success(prior.payload())
            }
            sync.flush(cfg, "one")
            assertEquals(1, count)
            assertEquals(prior.copy(dirty = false), db.progress(prior.key))
        }
    }

    @Test fun recentIsCachedAndWrongTopicResponsesAreIgnored() = runBlocking {
        val recent = mark()
        val other = mark(topic = 43)
        ReadingStore(file).use { db ->
            val sync = ReadingSync(db, {}) { _, _, path, params, _ ->
                if (path == "progress/recent") {
                    assertEquals("20", params["limit"])
                    success(null).apply {
                        add("items", JsonArray().apply {
                            add(recent.payload().apply { addProperty("title", "服务端标题") })
                            add(JsonObject())
                        })
                    }
                } else success(other.payload())
            }
            sync.recent(cfg, "one")
            sync.pull(cfg, recent.key)
            assertNull(db.progress(other.key))
        }
        ReadingStore(file).use { db ->
            assertEquals("服务端标题", db.recent("one").single().title)
            assertTrue(db.recent("two").isEmpty())
        }
    }

    @Test fun legacyServiceDoesNotSpinButUpgradeCanRetry() = runBlocking {
        ReadingStore(file).use { db ->
            val a = mark()
            db.merge(a, local = true)
            var count = 0
            var time = 5000L
            val sync = ReadingSync(db, {}, { time }) { _, _, _, _, payload ->
                count++
                if (count == 1) throw SearchHttpFailure(404)
                success(payload)
            }
            repeat(5) {
                sync.flush(cfg, "one")
                sync.recent(cfg, "one")
                sync.pull(cfg, a.key)
            }
            assertEquals(1, count)
            assertTrue(db.progress(a.key)!!.dirty)
            time += 3_600_001L
            sync.flush(cfg, "one")
            assertEquals(2, count)
            assertFalse(db.progress(a.key)!!.dirty)
        }
    }

    @Test fun rejectionOfOneTargetDoesNotStarveOtherTopics() = runBlocking {
        ReadingStore(file).use { db ->
            repeat(21) { db.merge(mark(it + 1, 100 + it), local = true) }
            var count = 0
            val sync = ReadingSync(db, {}) { _, _, _, _, payload ->
                if (++count == 1) throw SearchHttpFailure(422)
                success(payload)
            }
            assertTrue(sync.flush(cfg, "one"))
            assertFalse(sync.flush(cfg, "one"))
            assertEquals(21, count)
            assertEquals(21, db.recent("one").size)
            assertTrue(db.recent("one", dirtyOnly = true).isEmpty())
        }
    }

    @Test fun missingAndWrongAcknowledgementsLeaveTheMarkPending() = runBlocking {
        ReadingStore(file).use { db ->
            db.merge(mark(), local = true)
            for (body in listOf(null, mark(topic = 55).payload(), mark().copy(openedAt = 1).payload())) {
                val sync = ReadingSync(db, {}) { _, _, _, _, _ -> success(body) }
                assertTrue(runCatching { sync.flush(cfg, "one") }.isFailure)
                assertEquals(listOf(mark()), db.recent("one", dirtyOnly = true))
            }
        }
    }

    @Test fun changingUploadConditionsStopsBetweenTwoPositionsWithoutLosingTheRest() = runBlocking {
        ReadingStore(file).use { db ->
            db.merge(mark(), local = true)
            db.merge(mark(2, topic = 99), local = true)
            var allowed = false
            var calls = 0
            val sync = ReadingSync(db, {}) { _, _, _, _, body ->
                calls++
                allowed = false
                success(body)
            }
            sync.flush(cfg, "one") { allowed }
            assertEquals(0, calls)
            allowed = true
            sync.flush(cfg, "one") { allowed }
            assertEquals(1, calls)
            assertEquals(listOf(mark()), db.recent("one", dirtyOnly = true))
            allowed = true
            sync.flush(cfg, "one") { allowed }
            assertEquals(2, calls)
            assertTrue(db.recent("one", dirtyOnly = true).isEmpty())
        }
    }
}
