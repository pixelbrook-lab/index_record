package com.melonhu.indexrecord.data.repository

import io.objectbox.BoxStore
import io.objectbox.query.QueryBuilder.StringOrder.CASE_SENSITIVE
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import com.melonhu.indexrecord.ObjectBox
import com.melonhu.indexrecord.data.model.RawData
import com.melonhu.indexrecord.data.model.RawData_
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.UniversalRecord_
import com.melonhu.indexrecord.presentation.HomeQueryFilter
import com.melonhu.indexrecord.presentation.HomeQueryPolicy
import com.melonhu.indexrecord.presentation.RecordContentPolicy
import java.util.concurrent.Callable

internal data class HomeFilterOptions(
    val platforms: List<String> = emptyList(),
    val types: List<String> = emptyList()
)

class HomeRecordRepository(private val store: BoxStore = ObjectBox.store) {
    private val recordBox = store.boxFor(UniversalRecord::class.java)
    private val rawBox = store.boxFor(RawData::class.java)

    // ObjectBox publishes once at subscription and again after writes. Coalesce notifications
    // before materializing rows, and keep each query local to the coroutine doing the read.
    private fun <T : Any> changes(type: Class<T>): Flow<Unit> = callbackFlow {
        val subscription = store.subscribe(type).observer { trySend(Unit) }
        awaitClose { subscription.cancel() }
    }.conflate()

    internal fun findCandidates(filter: HomeQueryFilter): List<UniversalRecord> {
        val builder = recordBox.query()
        filter.startMillis?.let { builder.greaterOrEqual(UniversalRecord_.captureTime, it) }
        filter.endMillis?.let { builder.lessOrEqual(UniversalRecord_.captureTime, it) }

        // Keep ambiguous legacy keys for the exact policy. An explicit date alone admits all types.
        val keys = filter.types.takeIf { selected ->
            selected.all { key -> key.count { it == ':' } == 1 }
        }.orEmpty()
        val platforms = filter.platforms.ifEmpty { keys.map { it.substringBefore(':') }.toSet() }
        val rawTypes = if (filter.isActive) {
            keys.map { it.substringAfter(':') }.distinct()
        } else {
            RecordContentPolicy.primaryRecordTypes
        }
        if (platforms.isNotEmpty()) {
            builder.`in`(UniversalRecord_.platform, platforms.toTypedArray(), CASE_SENSITIVE)
        }
        if (rawTypes.isNotEmpty()) {
            builder.`in`(UniversalRecord_.recordType, rawTypes.toTypedArray(), CASE_SENSITIVE)
        }
        return builder.orderDesc(UniversalRecord_.captureTime).build().use { it.find() }
    }

    fun records(filter: HomeQueryFilter): Flow<List<UniversalRecord>> =
        changes(UniversalRecord::class.java)
            .map { HomeQueryPolicy.apply(findCandidates(filter), filter) }
            .distinctUntilChanged()
            .flowOn(Dispatchers.IO)
            .conflate()

    // Read both menus in the same transaction, projecting just the two identity fields.
    private fun readFilterOptions(): HomeFilterOptions {
        val platforms = recordBox.query().build().use { query ->
            query.property(UniversalRecord_.platform).distinct(CASE_SENSITIVE).findStrings().orEmpty()
        }
        val types = platforms.flatMap { platform ->
            recordBox.query().equal(UniversalRecord_.platform, platform, CASE_SENSITIVE)
                .build().use { query ->
                    query.property(UniversalRecord_.recordType).distinct(CASE_SENSITIVE).findStrings().orEmpty()
                        .filter { !it.isNullOrBlank() }
                        .map { RecordContentPolicy.filterTypeKey(platform, it) }
                }
        }.distinct().sortedBy(RecordContentPolicy::filterTypeLabel)
        // Legacy rows without a platform can still have a searchable type key.
        return HomeFilterOptions(platforms.filter { !it.isNullOrBlank() }.sorted(), types)
    }

    internal val filterOptions: Flow<HomeFilterOptions> = changes(UniversalRecord::class.java)
        .map { store.callInReadTx(Callable { readFilterOptions() }) }
        .distinctUntilChanged()
        .flowOn(Dispatchers.IO)

    val rawPendingCount: Flow<Long> = changes(RawData::class.java)
        .map { rawBox.query(RawData_.isParsed.equal(false)).build().use { it.count() } }
        .distinctUntilChanged()
        .flowOn(Dispatchers.IO)
}
