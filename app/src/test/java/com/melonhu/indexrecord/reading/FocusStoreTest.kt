package com.melonhu.indexrecord.reading

import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.data.model.UniversalRecord
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FocusStoreTest {
    @get:Rule val tmp = TemporaryFolder()
    private val db get() = File(tmp.root, "interests.sqlite")
    private val minute = 60_000L
    private val day = 24 * 60 * minute
    private val now = 1_800_000_000_000L
    private val ref = TopicRef(ShelfKey("one", RecordIdentity("stage1st", "stage1st_post_42")),
        "stage1st_comment_42_998", "讨论标题")
    private val other = ref.copy(key = ref.key.copy(archive = "two"))

    @Test fun relativeActivityIsNotAnAutomaticPinnedFollow() {
        FocusStore(db).use { store ->
            val first = Visit(ref, now - 2 * day)
            assertTrue(store.note(first, true))
            assertFalse(store.note(first, true))
            store.note(Visit(ref, first.openedAt + 20 * minute), true)
            store.note(Visit(ref, first.openedAt + 40 * minute), true)
            store.note(Visit(ref, now - day), true)
            assertTrue(store.list("one", FocusSection.REPEATED, now).isEmpty())
            store.note(Visit(ref, now - day + 30 * minute), true)
            val candidate = store.list("one", FocusSection.REPEATED, now).single()
            assertEquals(3, candidate.sessions)
            assertEquals(2, candidate.days)
            assertTrue(store.list("one", FocusSection.FOLLOWED, now).isEmpty())
            assertTrue(store.list("one", FocusSection.REPEATED, now + 31 * day).isEmpty())
            store.select(ref, FocusState.MUTED, now, null, true)
            assertTrue(store.list("one", FocusSection.REPEATED, now).isEmpty())
            assertEquals(ref, store.list("one", FocusSection.MUTED, now).single().ref)
            store.select(ref, FocusState.FOLLOWED, now + 1, 222L, true)
            assertTrue(store.list("one", FocusSection.MUTED, now).isEmpty())
            assertEquals(222L, store.list("one", FocusSection.FOLLOWED, now + 40 * day).single().baseline)
        }
    }

    @Test fun queueSurvivesProcessDeathAndNeverCrossesArchives() {
        val a = Visit(ref, now)
        val b = Visit(other, now + minute)
        FocusStore(db).use { store ->
            store.note(a, true); store.note(b, true)
            store.note(Visit(ref.copy(key = ref.key.copy(archive = DEVICE_SHELF)), now), true)
            store.select(ref, FocusState.FOLLOWED, now, 42, true)
            store.select(other, FocusState.MUTED, now, null, true)
        }
        FocusStore(db).use { store ->
            assertEquals(listOf(a), store.pendingVisits("one"))
            assertEquals(listOf(b), store.pendingVisits("two"))
            assertTrue(store.pendingVisits(DEVICE_SHELF).isEmpty())
            store.acknowledge("two", listOf(a.id))
            assertEquals(listOf(a), store.pendingVisits("one"))
            store.acknowledge("one", listOf(a.id))
            assertTrue(store.pendingVisits("one").isEmpty())
            assertFalse(store.note(a, true))
            assertEquals(listOf(b), store.pendingVisits("two"))
            assertEquals(FocusState.MUTED, store.pendingTopics("two").single().state)
            assertEquals(FocusState.FOLLOWED, store.pendingTopics("one").single().state)
        }
    }

    @Test fun openingOneReplyDoesNotConsumeTheEntireThread() {
        FocusStore(db).use { store ->
            store.note(Visit(ref, now), true)
            val opened = store.opened(ref.key, now)
            assertTrue(ref.target in opened)
            assertFalse(ref.key.identity in opened)
            assertFalse(RecordIdentity("stage1st", "stage1st_comment_42_999") in opened)
            assertTrue(store.opened(other.key, now).isEmpty())
            assertTrue(store.opened(ref.key, now + 1).isEmpty())
        }
    }

    @Test fun staleAckOrRefreshDoesNotUndoAnOfflineEdit() {
        FocusStore(db).use { store ->
            val a = store.select(ref, FocusState.FOLLOWED, now, 22L, true)
            val b = store.select(ref, FocusState.DEFAULT, now, null, true)
            assertTrue(b.changedAt > a.changedAt)
            assertFalse(store.merge(a.copy(dirty = false), a))
            assertFalse(store.merge(a.copy(dirty = false)))
            assertEquals(b, store.pendingTopics("one").single())
            assertTrue(store.merge(b.copy(dirty = false), b))
            assertTrue(store.pendingTopics("one").isEmpty())
            assertFalse(store.merge(a.copy(dirty = false)))
            assertTrue(store.list("one", FocusSection.FOLLOWED, now).isEmpty())
        }
    }

    @Test fun onlyOwnerEvidenceCanJoinAnAnswerOrReply() {
        val answer = UniversalRecord(platform = "zhihu", platformId = "zhihu_answer_25", recordType = "answer",
            parentId = "zhihu_question_8", title = "问题")
        assertEquals("zhihu_question_8", TopicRef.from("one", answer)!!.topicId)
        val note = UniversalRecord(platform = "xiaohongshu", platformId = "xiaohongshu_comment_69cb363d00000000220276cd_88",
            recordType = "comment")
        assertEquals("xiaohongshu_note_69cb363d00000000220276cd", TopicRef.from("one", note)!!.topicId)
        assertNull(TopicRef.from("one", answer.copy(platformId = "zhihu_comment_9", recordType = "comment", parentId = "")))
        val payload = Visit(ref, now).payload()
        assertEquals(setOf("platform", "platformId", "topicId", "eventId", "openedAt", "source"), payload.keySet())
    }
}
