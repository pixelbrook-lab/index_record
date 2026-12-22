package com.melonhu.indexrecord.data.repository

import com.melonhu.indexrecord.data.model.MyObjectBox
import com.melonhu.indexrecord.data.model.RawData
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.UniversalRecord_
import com.melonhu.indexrecord.presentation.HomeQueryFilter
import com.melonhu.indexrecord.presentation.HomeQueryPolicy
import com.melonhu.indexrecord.presentation.RecordContentPolicy
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HomeRecordRepositoryTest {
    @get:Rule val temp = TemporaryFolder()

    private fun row(id: Int, platform: String, type: String) = UniversalRecord(
        platform = platform, recordType = type, platformId = "record_$id", captureTime = 100L + id / 32
    )

    @Test fun scopedQueriesMatchTheFullOrderedPolicyIncludingTiesAndLegacyRows() = runBlocking {
        MyObjectBox.builder().directory(temp.newFolder()).build().use { store ->
            val box = store.boxFor(UniversalRecord::class.java)
            val repository = HomeRecordRepository(store)
            val sample = listOf(
                "zhihu" to "answer", "zhihu" to "comment", "tieba" to "floor", "tieba" to "comment",
                "reddit" to "post", "reddit" to "comment", "tieba" to "post", "future" to "unknown",
                "coolapk" to "feedArticle", "coolapk" to "feedarticle", "douban" to "feed", "" to "",
                "old" to "other:entry", "old:other" to "entry", "weibo" to "status", "stage1st" to "post"
            )
            box.put(List(2_048) { id ->
                val (platform, type) = sample[id % sample.size]
                row(id, platform, type)
            })
            val ordered = box.query().orderDesc(UniversalRecord_.captureTime).build().use { it.find() }
            val filters = listOf(
                HomeQueryFilter(), HomeQueryFilter(startMillis = 100), HomeQueryFilter(endMillis = 100),
                HomeQueryFilter(125, 125), HomeQueryFilter(160, 130),
                HomeQueryFilter(platforms = setOf("tieba", "future")),
                HomeQueryFilter(types = setOf("tieba:floor", "reddit:comment")),
                HomeQueryFilter(types = setOf("coolapk:feedArticle", "future:unknown")),
                HomeQueryFilter(types = setOf("old:other:entry", "answer")),
                HomeQueryFilter(120, 140, setOf("zhihu", "tieba"), setOf("zhihu:answer", "tieba:comment")),
                HomeQueryFilter(platforms = setOf("zhihu"), types = setOf("reddit:comment"))
            )
            for (filter in filters) {
                val expected = HomeQueryPolicy.apply(ordered, filter)
                val actual = withTimeout(5_000) { repository.records(filter).first() }
                assertEquals(filter.toString(), expected.map { it.id }, actual.map { it.id })
            }

            val defaults = repository.findCandidates(HomeQueryFilter())
            assertTrue(defaults.none { it.recordType == "comment" || it.recordType == "floor" })
            assertEquals(ordered, repository.findCandidates(HomeQueryFilter(startMillis = 100)))
            val comments = repository.findCandidates(HomeQueryFilter(types = setOf("reddit:comment")))
            assertEquals(ordered.filter { it.platform == "reddit" && it.recordType == "comment" }, comments)
        }
    }

    @Test fun filterOptionsPublishBothMenusTogetherAndFollowReplacements() = runBlocking {
        MyObjectBox.builder().directory(temp.newFolder()).build().use { store ->
            val box = store.boxFor(UniversalRecord::class.java)
            val repository = HomeRecordRepository(store)
            val rows = listOf(
                row(1, "reddit", "comment"), row(2, "zhihu", "comment"), row(3, "reddit", "comment"),
                row(4, "coolapk", "feedArticle"), row(5, "coolapk", "feedarticle"), row(7, "", "old")
            )
            val snapshots = withTimeout(5_000) {
                repository.filterOptions.onEach { options ->
                    when {
                        options.platforms.isEmpty() -> box.put(rows)
                        "reddit" in options.platforms -> store.runInTx {
                            box.removeAll()
                            box.put(row(6, "other", "future"))
                        }
                    }
                }.take(3).toList()
            }
            assertEquals(HomeFilterOptions(), snapshots.first())
            assertEquals(listOf("coolapk", "reddit", "zhihu"), snapshots[1].platforms)
            val keys = rows.map(RecordContentPolicy::filterTypeKey).distinct()
            assertEquals(keys.toSet(), snapshots[1].types.toSet())
            assertEquals(keys.size, snapshots[1].types.size)
            assertEquals(HomeFilterOptions(listOf("other"), listOf("other:future")), snapshots.last())
        }
    }

    @Test fun initialEmptyListThenWritesAndClearAreDeliveredWithoutPolling() = runBlocking {
        MyObjectBox.builder().directory(temp.newFolder()).build().use { store ->
            val box = store.boxFor(UniversalRecord::class.java)
            val repository = HomeRecordRepository(store)
            val record = row(1, "zhihu", "answer")
            var step = 0
            val snapshots = withTimeout(5_000) {
                repository.records(HomeQueryFilter()).onEach {
                    when (step++) {
                        0 -> box.put(record)
                        1 -> box.removeAll()
                    }
                }.take(3).toList()
            }
            assertEquals(listOf(emptyList(), listOf(record), emptyList()), snapshots)

            val raw = store.boxFor(RawData::class.java)
            step = 0
            val counts = withTimeout(5_000) {
                repository.rawPendingCount.onEach {
                    when (step++) {
                        0 -> raw.put(RawData(), RawData(isParsed = true))
                        1 -> raw.removeAll()
                    }
                }.take(3).toList()
            }
            assertEquals(listOf(0L, 1L, 0L), counts)
        }
    }
}
