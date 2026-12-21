package com.melonhu.indexrecord.reading

import com.melonhu.indexrecord.data.model.RecordIdentity
import com.google.gson.JsonObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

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

    @Test fun lateReadCannotInvertWhatTheUserTappedOrClearExistingTags(){
        openDb().use { db ->
            val remote=demo.copy(starred=true,later=true,tags=listOf("网页旧标签"),modified=10)
            db.reconcile(remote)
            // The user still sees an empty local snapshot from before the GET.
            assertTrue(db.edit(demo,CollectionEntry.STAR,selected=true).starred)
            assertTrue(db.edit(demo,CollectionEntry.LATER,selected=true).later)
            val edited=db.edit(demo,CollectionEntry.TAGS,listOf("手机添加"),now=11)
            assertEquals(listOf("网页旧标签","手机添加"),edited.tags)
            assertEquals(remote.tags,edited.tagBase)
            assertEquals(setOf(CollectionEntry.TAGS),edited.pending.keys)
        }
    }

    @Test fun offlineTagsRebaseAfterRestartAndPreserveRemoteChanges()=runBlocking {
        openDb().use { db ->
            db.reconcile(demo.copy(tags=listOf("保留","删除"),modified=10))
            db.edit(db.item(demo.key)!!,CollectionEntry.TAGS,listOf("保留","手机新增"),11)
        }
        openDb().use { db ->
            val edit=db.item(demo.key)!!
            val updated=demo.copy(tags=listOf("删除","网页新增"))
            assertTrue(syncCollectionField(db,edit,CollectionEntry.TAGS,11,{true},
                readTags={updated.json().apply {addProperty("tagsAt",25L)}},put={ body ->
                    assertEquals(listOf("网页新增","手机新增"),body.getAsJsonArray("tags").map {it.asString})
                    assertEquals(26L,body["changedAt"].asLong)
                    assertFalse(body.has("tagBase"))
                    updated.copy(tags=listOf("网页新增","手机新增")).json().apply {addProperty("tagsAt",26L)}
                },changed={}))
            val saved=db.item(demo.key)!!
            assertTrue(saved.pending.isEmpty())
            assertNull(saved.tagBase)
            assertEquals(listOf("网页新增","手机新增"),saved.tags)
        }
    }

    @Test fun tagReceiptsCannotReintroduceLabelsRemovedWhileUploading()=runBlocking {
        openDb().use { db ->
            val first=db.edit(demo,CollectionEntry.TAGS,listOf("第一版"),100)
            assertTrue(syncCollectionField(db,first,CollectionEntry.TAGS,100,{true},
                readTags={demo.json()},put={
                    db.edit(first,CollectionEntry.TAGS,listOf("第二版"),101)
                    first.json().apply {addProperty("tagsAt",100L)}
                },changed={}))
            val latest=db.item(demo.key)!!
            assertEquals(listOf("第二版"),latest.tags)
            assertEquals(listOf("第一版"),latest.tagBase)
            assertEquals(101L,latest.pending[CollectionEntry.TAGS])
        }
    }

    @Test fun deviceEntriesAreNeverSentAndOnlyTheirOwnShelfCanBeCleared()=runBlocking {
        openDb().use { db ->
            val device=demo.copy(key=demo.key.copy(archive=DEVICE_SHELF))
            db.edit(device,CollectionEntry.STAR,selected=true)
            db.edit(demo,CollectionEntry.STAR,selected=true)
            assertTrue(runCatching{db.removeDeviceEntry(demo.key)}.isFailure)
            assertTrue(runCatching{db.reconcileAll(DEVICE_SHELF,emptyList(),500)}.isFailure)
            assertTrue(runCatching{db.edit(demo.copy(key=demo.key.copy(archive="")),CollectionEntry.STAR)}.isFailure)
            assertTrue(runCatching{
                syncCollectionField(db,device,CollectionEntry.STAR,1,{true},{null},{JsonObject()},{})
            }.isFailure)
            db.removeDeviceEntry(device.key)
            assertNull(db.item(device.key))
            assertTrue(db.item(demo.key)!!.starred)
        }
    }

    @Test fun aRepeatedPageOrWrongShelfIsNotAnAuthoritativeSnapshot(){
        openDb().use { db ->
            db.reconcile(demo.copy(starred=true,modified=1))
            val second=demo.copy(key=demo.key.copy(identity=RecordIdentity.of("twitter","twitter_tweet_99")),later=true)
            assertTrue(runCatching{ db.reconcileAll("libraryA",listOf(second,second),3) }.isFailure)
            assertTrue(runCatching{ db.reconcileAll("libraryB",listOf(second),3) }.isFailure)
            assertTrue(db.item(demo.key)!!.starred)
        }
    }

    @Test fun uiTapOrderSurvivesSlowStorageAndARapidOfflineToggle(){
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        try {
            val writes=CollectionWrites(scope)
            val gate=CountDownLatch(1)
            val done=CountDownLatch(4)
            val actual=mutableListOf<Boolean>()
            openDb().use { db ->
                for (selected in listOf(true,false,true,false)) {
                    writes.enqueue(demo.key,{
                        gate.await(3,TimeUnit.SECONDS)
                        actual+=db.edit(demo,CollectionEntry.STAR,selected=selected).starred
                    }) { done.countDown() }
                }
                assertTrue(writes.busy(demo.key))
                gate.countDown()
                assertTrue(done.await(5,TimeUnit.SECONDS))
                assertFalse(writes.busy(demo.key))
                assertEquals(listOf(true,false,true,false),actual)
                assertFalse(db.item(demo.key)!!.starred)
            }
        } finally { scope.cancel() }
    }

    @Test fun aCommaInsideAnExistingWebTagIsNotANewSeparator(){
        assertEquals(listOf("1,2","图，文","新","另一个"),
            CollectionEntry.labels("1,2\n图，文\n新,另一个",listOf("1,2","图，文")))
    }
}
