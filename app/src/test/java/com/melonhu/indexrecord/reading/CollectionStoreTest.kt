package com.melonhu.indexrecord.reading

import androidx.sqlite.SQLiteConnection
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

    // total_changes() is connection-local. Check the actual DML, independently of
    // the value the store reports to the UI.
    private fun CollectionStore.connection() = CollectionStore::class.java.getDeclaredField("db").let {
        it.isAccessible = true
        it.get(this) as SQLiteConnection
    }

    private fun CollectionStore.assertWrites(expected: Long, action: () -> Boolean) {
        val connection = connection()
        fun count() = connection.prepare("SELECT total_changes()").use { check(it.step()); it.getLong(0) }
        val before = count()
        val changed = action()
        assertEquals(expected, count() - before)
        assertEquals(expected > 0, changed)
    }

    @Test fun refreshOf468EntriesOnlyWritesTheDifference() {
        val rows = MutableList(468) { index ->
            val identity = RecordIdentity.of("stage1st", "stage1st_comment_452_$index")
            CollectionEntry(ShelfKey("sample-unit", identity), "t$index", "a", starred = true,
                tags = listOf("demo"), modified = 1)
        }
        openDb().use { db ->
            db.assertWrites(468) { db.reconcileAll("sample-unit", rows, 10) }
        }
        openDb().use { db ->
            db.assertWrites(0) { db.reconcileAll("sample-unit", rows.reversed(), 11) }
            rows[63] = rows[63].copy(later = true, modified = 2)
            db.assertWrites(1) { db.reconcileAll("sample-unit", rows, 12) }
            // A corrected title can arrive without changing any mark timestamps.
            rows[63] = rows[63].copy(title = "更正后的标题")
            db.assertWrites(1) { db.reconcileAll("sample-unit", rows, 13) }
            db.assertWrites(0) { db.reconcile(rows[63]) }
            db.assertWrites(0) { db.reconcileAll("sample-unit", rows, 14) }
            assertEquals(rows.toSet(), db.entries("sample-unit").toSet())
            assertEquals(rows[63], db.entries("sample-unit").first())
        }
    }

    @Test fun repeatedSnapshotsRespectPendingFieldsTagBaselineAndExactReceipts() {
        openDb().use { db ->
            val initial = demo.copy(starred = true, tags = listOf("基础"), modified = 10)
            db.reconcile(initial)
            db.edit(initial, CollectionEntry.TAGS, listOf("基础", "手机"), 30)
            db.edit(initial, CollectionEntry.LATER, now = 31, selected = true)
            val web = demo.copy(tags = listOf("基础", "网页"), modified = 11)
            db.assertWrites(1) { db.reconcileAll("libraryA", listOf(web), 40) }
            val merged = db.item(demo.key)!!
            assertEquals(listOf("基础", "网页", "手机"), merged.tags)
            assertTrue(merged.later)
            assertFalse(merged.starred)
            assertEquals(mapOf(CollectionEntry.TAGS to 30L, CollectionEntry.LATER to 31L), merged.pending)
            assertEquals(web.tags, merged.tagBase)
            db.assertWrites(0) { db.reconcileAll("libraryA", listOf(web), 41) }
            db.assertWrites(0) { db.reconcileAll("libraryA", emptyList(), 42) }
            // A changed baseline still needs to be persisted when the visible tags agree.
            val updated = web.copy(tags = merged.tags)
            db.assertWrites(1) { db.reconcileAll("libraryA", listOf(updated), 43) }
            assertEquals(merged.copy(tagBase = updated.tags), db.item(demo.key))
            val ack = updated.copy(later = true, modified = 31)
            db.assertWrites(0) { db.reconcile(ack, CollectionEntry.LATER to 29L) }
            db.assertWrites(1) { db.reconcile(ack, CollectionEntry.LATER to 31L) }
            assertEquals(mapOf(CollectionEntry.TAGS to 30L), db.item(demo.key)!!.pending)
            db.assertWrites(1) { db.reconcile(ack, CollectionEntry.TAGS to 30L) }
            db.assertWrites(0) { db.reconcile(ack, CollectionEntry.TAGS to 30L) }
            db.assertWrites(0) { db.reconcile(web, CollectionEntry.LATER to 29L) }
            assertEquals(ack, db.item(demo.key))
        }
    }

    @Test fun missingRowsOnlyRemoveOlderCleanEntriesOfThisArchive() {
        openDb().use { db ->
            fun item(id: String, time: Long) = demo.copy(
                key = demo.key.copy(identity = RecordIdentity.of("twitter", "twitter_tweet_$id")),
                starred = true, modified = time
            )
            val removed = item("1", 7)
            val recent = item("2", 10)
            val offline = item("3", 8)
            val replacement = item("4", 12)
            val other = removed.copy(key = removed.key.copy(archive = "libraryB"))
            db.reconcileAll("libraryA", listOf(removed, recent, offline), 9)
            db.reconcile(other)
            db.edit(offline, CollectionEntry.STAR, now = 9, selected = false)
            db.assertWrites(2) { db.reconcileAll("libraryA", listOf(replacement), 10) }
            db.assertWrites(0) { db.reconcileAll("libraryA", listOf(replacement), 10) }
            assertNull(db.item(removed.key))
            assertEquals(recent, db.item(recent.key))
            assertEquals(replacement, db.item(replacement.key))
            assertEquals(other, db.item(other.key))
            assertEquals(9L, db.item(offline.key)!!.pending[CollectionEntry.STAR])
            db.assertWrites(1) { db.reconcileAll("libraryA", listOf(replacement), 11) }
            db.assertWrites(1) { db.reconcile(offline.copy(starred = false, modified = 9),
                CollectionEntry.STAR to 9L) }
            db.assertWrites(0) { db.reconcile(offline, CollectionEntry.STAR to 9L) }
            assertEquals(listOf(replacement), db.entries("libraryA"))
        }
    }

    @Test fun failedInsertRollsBackOtherUpdatesAndRemovals() {
        openDb().use { db ->
            val old = demo.copy(starred = true, modified = 1)
            val absent = old.copy(key = old.key.copy(identity = RecordIdentity.of("twitter", "twitter_tweet_21")))
            val added = old.copy(key = old.key.copy(identity = RecordIdentity.of("twitter", "twitter_tweet_99")))
            db.reconcileAll("libraryA", listOf(old, absent), 2)
            db.connection().prepare("""
                CREATE TEMP TRIGGER fail_one BEFORE INSERT ON saved WHEN NEW.key='twitter_status_99'
                BEGIN SELECT RAISE(ABORT, 'test'); END
            """).use { it.step() }
            val next = listOf(old.copy(later = true, modified = 3), added)
            assertTrue(runCatching { db.reconcileAll("libraryA", next, 4) }.isFailure)
            assertEquals(setOf(old, absent), db.entries("libraryA").toSet())
            db.connection().prepare("DROP TRIGGER fail_one").use { it.step() }
            db.assertWrites(3) { db.reconcileAll("libraryA", next, 5) }
            assertEquals(next.toSet(), db.entries("libraryA").toSet())
        }
    }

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
