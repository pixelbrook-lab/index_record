package com.melonhu.indexrecord.reading

import com.melonhu.indexrecord.data.model.RecordIdentity
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PassageStoreTest {
    @get:Rule val folder = TemporaryFolder()
    private val key = ShelfKey("first", RecordIdentity.of("zhihu","zhihu_answer_9876"))
    private val sample = Passage(key, "9b7cac5e-608f-4605-9a89-60ab71b9ac93", 4,
        "读到这一段", "前一段", "后一段", "某条回答", 1234, "备注", 1250)
    @Test fun acknowledgementDoesNotDiscardANewerAnchor() {
        val path = File(folder.root,"read.sqlite")
        val next = sample.copy(quote="新段落", changedAt=1300)
        PassageStore(path).use { db ->
            db.save(sample,true)
            db.save(next,true)
            assertFalse(db.save(sample,false))
            assertEquals(listOf(next),db.rows("first",pending=true))
            assertTrue(db.rows("other").isEmpty())
        }
        PassageStore(path).use { db ->
            assertEquals(next,db.rows("first").single())
            db.save(next,false)
            assertTrue(db.rows("first",pending=true).isEmpty())
            db.save(next.copy(removed=true),false)
            assertFalse(db.save(next,true))
            assertTrue(db.rows("first", key).isEmpty())
        }
    }
    @Test fun adjustedClockOnlyAcknowledgesTheSentValue() {
        PassageStore(File(folder.root,"clock.sqlite")).use { db ->
            db.save(sample,true)
            val corrected=sample.copy(changedAt=sample.changedAt-90)
            assertTrue(db.acknowledge(sample,corrected))
            assertTrue(db.rows("first",pending=true).isEmpty())
            assertEquals(corrected,db.rows("first").single())
            val next=sample.copy(note="后加的批注",changedAt=sample.changedAt+1)
            db.save(next,true)
            assertFalse(db.acknowledge(sample,corrected))
            assertEquals(next,db.rows("first",pending=true).single())
        }
    }
    @Test fun notebookDoesNotShowProgressOrDeletedText() {
        PassageStore(File(folder.root,"passages.sqlite")).use { db ->
            db.save(sample,true)
            val pos=sample.copy(slot="position",changedAt=1300)
            db.save(pos,false)
            assertEquals(sample,db.rows("first").single())
            assertEquals(listOf(pos,sample),db.rows("first",key))
            db.save(sample.copy(removed=true,changedAt=1310),true)
            assertTrue(db.rows("first").isEmpty())
            val tombstone=db.rows("first",pending=true).single()
            assertTrue(tombstone.quote.isEmpty() && tombstone.note.isEmpty() && tombstone.removed)
            assertEquals(pos,db.rows("first",key).single())
        }
    }
}
