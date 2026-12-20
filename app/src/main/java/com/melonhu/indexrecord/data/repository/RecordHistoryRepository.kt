package com.melonhu.indexrecord.data.repository

import io.objectbox.Box
import io.objectbox.BoxStore
import io.objectbox.query.QueryBuilder.StringOrder.CASE_SENSITIVE
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.runBlocking
import com.melonhu.indexrecord.ObjectBox
import com.melonhu.indexrecord.data.model.DetailRecord
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.data.model.RecordSnapshot
import com.melonhu.indexrecord.data.model.RecordSnapshot_
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.UniversalRecord_
import com.melonhu.indexrecord.data.model.decodeSnapshotStatsEntry
import com.melonhu.indexrecord.data.model.identity
import com.melonhu.indexrecord.data.model.immutableList
import com.melonhu.indexrecord.data.model.legacySnapshotKey
import com.melonhu.indexrecord.data.model.toDetailRecord
import com.melonhu.indexrecord.data.model.toEntity
import com.melonhu.indexrecord.data.model.toRecord
import com.melonhu.indexrecord.logic.ComputedStatsBundle
import com.melonhu.indexrecord.logic.DualStatsAccumulator
import com.melonhu.indexrecord.logic.StatsWeekStart
import com.melonhu.indexrecord.logic.WordCountUtils
import com.melonhu.indexrecord.parser.zhihu.ZhihuQuestionParser
import java.time.ZoneId
import java.util.concurrent.Callable

private const val STATS_CHUNK_SIZE = 256

internal data class HistoricalRecord(val key: String, val record: DetailRecord, val legacy: Boolean)

internal class RecordHistoryRepository(private val store: BoxStore = ObjectBox.store) {
    fun observe(record: UniversalRecord): Flow<List<HistoricalRecord>> =
        observeResult(record).mapNotNull { it.getOrNull() }

    fun observeResult(record: UniversalRecord): Flow<Result<List<HistoricalRecord>>> {
        val identity = record.identity
        return observeHistory {
            assembleRecordHistory(snapshots(identity), indexes(identity), identity)
        }
    }

    /** All events, not distinct content: legacy fallback is replaced by its frozen backup, never dropped. */
    fun observeAll(): Flow<List<UniversalRecord>> = observeAllResult().mapNotNull { it.getOrNull() }

    fun observeAllResult(): Flow<Result<List<UniversalRecord>>> = observeHistory {
        assembleAllHistoricalRecords(snapshots(), indexes())
    }

    /** Stream snapshots and uncovered legacy indexes in bounded chunks without retaining payloads in heap. */
    fun observeStatsResult(
        zone: ZoneId = ZoneId.systemDefault(),
        weeks: Int = 52,
        weekStart: StatsWeekStart = StatsWeekStart.SUNDAY
    ): Flow<Result<ComputedStatsBundle>> = observeHistory {
        val builder = HistoricalStatsBuilder(weeks = weeks, zone = zone, weekStart = weekStart)
        val snapshotBox = store.boxFor(RecordSnapshot::class.java)
        val snapshotIds = snapshotBox.query().build().use { it.findIds() }

        if (snapshotIds.size <= STATS_CHUNK_SIZE) {
            if (snapshotIds.isNotEmpty()) {
                for (snapshot in snapshotBox.get(snapshotIds)) {
                    builder.addSnapshot(snapshot)
                }
            }
        } else {
            val workerCount = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
            runBlocking {
                val channel = Channel<List<RecordSnapshot>>(capacity = workerCount)
                val workers = List(workerCount) {
                    async(Dispatchers.Default) {
                        val local = HistoricalStatsBuilder(weeks = weeks, zone = zone, weekStart = weekStart)
                        for (chunk in channel) {
                            for (snapshot in chunk) {
                                local.addSnapshot(snapshot)
                            }
                        }
                        local
                    }
                }
                var sendError: Throwable? = null
                try {
                    var offset = 0
                    while (offset < snapshotIds.size) {
                        val count = minOf(STATS_CHUNK_SIZE, snapshotIds.size - offset)
                        val slice = snapshotIds.copyOfRange(offset, offset + count)
                        channel.send(snapshotBox.get(slice))
                        offset += count
                    }
                    channel.close()
                } catch (t: Throwable) {
                    sendError = t
                    channel.close(t)
                }
                val partials = workers.map { it.await() }
                sendError?.let { throw it }
                for (partial in partials) {
                    builder.merge(partial)
                }
            }
        }

        val indexBox = store.boxFor(UniversalRecord::class.java)
        forEachByIdChunks(indexBox) { record ->
            builder.addLegacyIndexIfUncovered(record)
        }
        builder.build()
    }

    private fun snapshots() = store.boxFor(RecordSnapshot::class.java).all
    private fun indexes() = store.boxFor(UniversalRecord::class.java).all

    private fun snapshots(identity: RecordIdentity): List<RecordSnapshot> {
        val query = store.boxFor(RecordSnapshot::class.java).query()
            .equal(RecordSnapshot_.platform, identity.platform, CASE_SENSITIVE)
            .equal(RecordSnapshot_.identityId, identity.contentId, CASE_SENSITIVE).build()
        return try { query.find() } finally { query.close() }
    }

    private fun indexes(identity: RecordIdentity): List<UniversalRecord> {
        val query = store.boxFor(UniversalRecord::class.java).query()
            .equal(UniversalRecord_.platform, identity.platform, CASE_SENSITIVE)
            .`in`(UniversalRecord_.platformId, identity.storageIds().toTypedArray(), CASE_SENSITIVE).build()
        return try { query.find() } finally { query.close() }
    }

    private fun <T : Any> observeHistory(read: () -> T): Flow<Result<T>> = callbackFlow {
        val captures = store.subscribe(RecordSnapshot::class.java).onlyChanges().observer { trySend(Unit) }
        val current = store.subscribe(UniversalRecord::class.java).onlyChanges().observer { trySend(Unit) }
        trySend(Unit)
        awaitClose { captures.cancel(); current.cancel() }
    }.conflate().readHistorySnapshots {
        store.callInReadTx(Callable { read() })
    }.flowOn(Dispatchers.IO)
}

/** Publish read errors without ending the subscription; the next invalidation can recover. */
internal fun <T : Any> Flow<Unit>.readHistorySnapshots(read: () -> T): Flow<Result<T>> = map {
    try {
        Result.success(read())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Result.failure(error)
    }
}

internal fun assembleRecordHistory(
    snapshots: List<RecordSnapshot>, indexes: List<UniversalRecord>, identity: RecordIdentity
): List<HistoricalRecord> = immutableList(historyEntries(
    snapshots.filter { it.platform == identity.platform && it.identityId == identity.contentId },
    indexes.filter { it.identity == identity }
).sortedWith(compareByDescending<HistoricalRecord> { it.record.captureTime }.thenBy { it.key }))

internal fun assembleAllHistoricalRecords(
    snapshots: List<RecordSnapshot>, indexes: List<UniversalRecord>
): List<UniversalRecord> = immutableList(historyEntries(snapshots, indexes)
    .sortedWith(compareByDescending<HistoricalRecord> { it.record.captureTime }.thenBy { it.key })
    .map { it.record.toEntity() })

private inline fun <T> forEachByIdChunks(
    box: Box<T>,
    consumer: (T) -> Unit
) {
    val ids = box.query().build().use { it.findIds() }
    if (ids.isEmpty()) return
    var offset = 0
    while (offset < ids.size) {
        val count = minOf(STATS_CHUNK_SIZE, ids.size - offset)
        val slice = ids.copyOfRange(offset, offset + count)
        for (item in box.get(slice)) {
            consumer(item)
        }
        offset += count
    }
}

private class HistoricalStatsBuilder(weeks: Int, zone: ZoneId, weekStart: StatsWeekStart) {
    private val accumulator = DualStatsAccumulator(weeks = weeks, zone = zone, weekStart = weekStart)
    private val coveredByPlatform = HashMap<String, HashSet<String>>()
    private val platformCache = HashMap<String, String>()

    private fun canonicalPlatform(platform: String): String =
        platformCache.getOrPut(platform) { platform }

    fun addSnapshot(snapshot: RecordSnapshot) {
        val entry = decodeSnapshotStatsEntry(snapshot.recordJson) ?: return
        val platform = canonicalPlatform(snapshot.platform)
        coveredByPlatform.getOrPut(platform) { HashSet() }.add(snapshot.identityId)
        accumulator.addPrecounted(
            platform = entry.platform,
            recordType = entry.recordType,
            sourceApp = entry.sourceApp,
            captureTime = entry.captureTime,
            wordCount = entry.wordCount
        )
    }

    fun addLegacyIndexIfUncovered(record: UniversalRecord) {
        val contentId = RecordIdentity.contentIdOf(record.platform, record.platformId)
        if (coveredByPlatform[record.platform]?.contains(contentId) == true) return
        if (ZhihuQuestionParser.isAuxiliaryQuestion(record)) return
        accumulator.addPrecounted(
            platform = record.platform,
            recordType = record.recordType,
            sourceApp = record.sourceApp,
            captureTime = record.captureTime,
            wordCount = WordCountUtils.countWords(record.title, record.content)
        )
    }

    fun merge(other: HistoricalStatsBuilder) {
        accumulator.merge(other.accumulator)
        for ((platform, ids) in other.coveredByPlatform) {
            coveredByPlatform.getOrPut(canonicalPlatform(platform)) { HashSet() }.addAll(ids)
        }
    }

    fun build(): ComputedStatsBundle = accumulator.build()
}

internal fun computeHistoricalStatsBundle(
    snapshots: Sequence<RecordSnapshot>,
    indexes: Sequence<UniversalRecord>,
    zone: ZoneId = ZoneId.systemDefault(),
    weeks: Int = 52,
    weekStart: StatsWeekStart = StatsWeekStart.SUNDAY
): ComputedStatsBundle {
    val builder = HistoricalStatsBuilder(weeks = weeks, zone = zone, weekStart = weekStart)
    snapshots.forEach(builder::addSnapshot)
    indexes.forEach(builder::addLegacyIndexIfUncovered)
    return builder.build()
}

private fun historyEntries(snapshots: List<RecordSnapshot>, indexes: List<UniversalRecord>): List<HistoricalRecord> {
    val validSnapshots = ArrayList<Pair<RecordSnapshot, UniversalRecord>>(snapshots.size)
    val covered = HashSet<RecordIdentity>()
    for (snapshot in snapshots) {
        val record = snapshot.toRecord()
        if (!ZhihuQuestionParser.isAuxiliaryQuestion(record)) {
            validSnapshots.add(snapshot to record)
            covered.add(RecordIdentity(snapshot.platform, snapshot.identityId))
        }
    }
    val entries = ArrayList<HistoricalRecord>(validSnapshots.size)
    for ((snapshot, record) in validSnapshots) {
        entries.add(HistoricalRecord(snapshot.key, record.toDetailRecord(), snapshot.legacy))
    }
    for (index in indexes) {
        if (index.identity !in covered && !ZhihuQuestionParser.isAuxiliaryQuestion(index)) {
            entries.add(HistoricalRecord(legacySnapshotKey(index), index.toDetailRecord(), true))
        }
    }
    return entries
}
