package com.melonhu.indexrecord.reading

import com.melonhu.indexrecord.data.model.RecordIdentity
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CollectionStoreTest {
    @get:Rule val folder = TemporaryFolder()
    private val demo=CollectionEntry(ShelfKey("libraryA",RecordIdentity.of("twitter","twitter_comment_12")),"帖","作者")
    private fun openDb()=CollectionStore(File(folder.root,"saved.sqlite"))

    @Test fun unacknowledgedFieldsSurviveRestartAndDoNotLeakIntoAnotherLibrary(){
        val b=demo.key.copy(archive="libraryB")
        openDb().use { c->
            c.edit(demo,CollectionEntry.LATER,now=11)
            c.edit(demo,CollectionEntry.TAGS,listOf("技术"),12)
            c.edit(demo.copy(key=b),CollectionEntry.STAR,now=13)
        }
        openDb().use { c->
            val mark=c.entries("libraryA",true).single()
            assertEquals("twitter_status_12",mark.key.identity.contentId)
            assertEquals(setOf("later","tags"),mark.pending.keys)
            val body=mark.request(CollectionEntry.LATER)
            assertFalse(body.has("tags"))
            assertFalse(body.has("title"))
            assertEquals(11L,body["changedAt"].asLong)
            assertTrue(c.item(b)!!.starred)
            assertFalse(c.item(b)!!.later)
            assertFalse(mark.starred)
        }
    }

    @Test fun slowReceiptDoesNotUnstarARapidlyReopenedItem(){
        openDb().use { c->
            val a=c.edit(demo,CollectionEntry.STAR,now=1)
            c.edit(demo,CollectionEntry.STAR,now=1)
            c.reconcile(a.copy(pending=emptyMap(),tags=listOf("网页")),CollectionEntry.STAR to 1L)
            assertFalse(c.item(demo.key)!!.starred)
            assertEquals(2L,c.item(demo.key)!!.pending.getValue(CollectionEntry.STAR))
            assertEquals(listOf("网页"),c.item(demo.key)!!.tags)
            c.reconcile(demo.copy(later=true,modified=3L),CollectionEntry.STAR to 2L)
            assertTrue(c.item(demo.key)!!.later)
            assertTrue(c.entries("libraryA",true).isEmpty())
        }
    }

    @Test fun pageRefreshRemovesRemoteUnstarsButNeverDropsOfflineChanges(){
        openDb().use { c ->
            c.reconcile(demo.copy(starred=true,modified=1))
            c.reconcileAll("libraryA",emptyList(),3)
            assertNull(c.item(demo.key))
            c.edit(demo,CollectionEntry.LATER,now=5)
            c.reconcileAll("libraryA",emptyList(),8)
            assertTrue(c.item(demo.key)!!.later)
            c.reconcileAll("libraryA",listOf(demo.copy(starred=true,modified=4)),9)
            assertTrue(c.item(demo.key)!!.later)
            assertTrue(c.item(demo.key)!!.starred)
        }
    }

    @Test fun localShelfNeverQueuesAndTagsStayWithinProtocol(){
        val only=demo.copy(key=demo.key.copy(archive=DEVICE_SHELF))
        openDb().use { c->
            c.edit(only,CollectionEntry.LATER,now=6)
            assertTrue(c.entries(DEVICE_SHELF,true).isEmpty())
            assertTrue(c.item(only.key)!!.later)
            c.edit(only,CollectionEntry.LATER,now=7)
            assertNull(c.item(only.key))
        }
        assertEquals(listOf("A","图","B"),CollectionEntry.labels(" A, A，图\nB "))
    }
}
