package com.melonhu.indexrecord.search

import com.melonhu.indexrecord.data.model.MyObjectBox
import com.melonhu.indexrecord.data.model.UniversalRecord
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ColdStartIndexTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun record(n: Int, type: String = "article") = UniversalRecord(
        platform = "zhihu", platformId = "cold-$n", recordType = type, content = "record $n"
    )

    @Test fun checksIdsEvenWhenCountsMatchAndKeepsSpecialRefresh() {
        MyObjectBox.builder().directory(tmp.newFolder()).build().use { db ->
            val box = db.boxFor(UniversalRecord::class.java)
            val rows = listOf(record(1), record(2), record(3, "question"), record(4, "subject"))
            box.put(rows)
            val indexed = rows.mapTo(hashSetOf()) { it.id }
            box.remove(rows[1].id)
            val inserted = box.put(record(5))
            assertEquals(indexed.size.toLong(), box.count())
            val found = pendingTextIndexIds(box, indexed)
            assertArrayEquals(longArrayOf(inserted, rows[3].id, rows[2].id), found)
            // A record can be evicted while the next batch is pending.
            box.remove(rows[3].id)
            assertEquals(listOf(inserted, rows[2].id), box.get(found).filterNotNull().map { it.id })
        }
    }

    @Test fun readsOnlyMissingRowsAcrossManyPagesAndHandlesAnEmptyIndex() {
        MyObjectBox.builder().directory(tmp.newFolder()).build().use { db ->
            val box = db.boxFor(UniversalRecord::class.java)
            val all = (1..1251).map { record(it) }
            box.put(all)
            val ids = all.map { it.id }
            val missing = ids.filterIndexed { i, _ -> i % 3 == 1 }
            assertArrayEquals(missing.reversed().toLongArray(),
                pendingTextIndexIds(box, ids.toHashSet().apply { removeAll(missing.toSet()) }))
            assertTrue(pendingTextIndexIds(box, ids.toSet()).isEmpty())
            assertArrayEquals(ids.reversed().toLongArray(), pendingTextIndexIds(box, emptySet()))
        }
    }

    @Test fun noVectorJniForColdStartOrClosingAnUnusedExistingIndex() {
        // No Android JNI library is available on the host JVM.
        val graph = tmp.newFile("saved.usearch")
        val before = byteArrayOf(7, 8, 9)
        graph.writeBytes(before)
        VectorIndexStore(graph).use { index ->
            index.flushIfDirty()
            assertEquals(0, index.removeRawKeys(longArrayOf()))
            assertTrue(index.searchImageTopK(floatArrayOf(), 1).isEmpty())
        }
        assertArrayEquals(before, graph.readBytes())
    }

    @Test fun emptyOrClearedIndexDoesNotOpenOrRecreateNativeGraph() {
        val graph = File(tmp.root, "missing.usearch")
        VectorIndexStore(graph).use { index ->
            assertEquals(0L, index.size())
            assertFalse(index.removeTextVector(5))
            assertTrue(index.searchTextTopK(FloatArray(768)).isEmpty())
            assertTrue(index.searchImageInKeys(FloatArray(768), longArrayOf(1)).isEmpty())
        }
        assertFalse(graph.exists())
        graph.writeText("deferred")
        VectorIndexStore(graph).use { index ->
            index.clearAndReleaseDisk()
            assertEquals(0L, index.size())
            assertEquals(0, index.removeRawKeys(longArrayOf(2)))
            index.flushIfDirty()
        }
        assertFalse(graph.exists())
    }
}
