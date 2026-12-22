package com.melonhu.indexrecord.reading

import android.content.Context
import android.widget.Toast
import com.melonhu.indexrecord.ObjectBox
import com.melonhu.indexrecord.data.model.RecordContent
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.UniversalRecord_
import com.melonhu.indexrecord.logic.RecordStorageEvents
import com.melonhu.indexrecord.logic.RecordStorageObserver
import com.melonhu.indexrecord.nas.NasSettings
import com.melonhu.indexrecord.nas.NasSyncJobs
import com.melonhu.indexrecord.nas.NasSyncManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/** Events and follows are local-first and partitioned by the verified archive UUID. */
internal object FocusLibrary : RecordStorageObserver {
    private lateinit var app: Context
    private val db by lazy { FocusStore(File(app.noBackupFilesDir, "reading/focus.sqlite")) }
    private val published = MutableStateFlow(0L)
    val serverRevision = published.asStateFlow()
    private val sync by lazy { FocusSync(db, ::changed, delivered = { published.update { it + 1 } }) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val revisions = MutableStateFlow(0L)
    val revision = revisions.asStateFlow()
    private val refreshLock = Mutex()

    fun init(context: Context) {
        app = context.applicationContext
        RecordStorageEvents.registerObserver(this)
        scope.launch {
            ReadingLibrary.access.collect { if (it.supportsActivity) onConnected() }
        }
        scope.launch {
            var retry: Job? = null
            var backoff = 30_000L
            for (event in wake) {
                retry?.cancel()
                delay(600)
                val target = ReadingLibrary.access.value
                if (!target.supportsActivity || !ReadingLibrary.canSendNow()) continue
                try {
                    if (send(target, manual = false)) onConnected()
                    backoff = 30_000L
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    val wait = backoff
                    backoff = (wait * 2).coerceAtMost(15 * 60_000L)
                    retry = scope.launch {
                        delay(wait)
                        if (ReadingLibrary.access.value == target) onConnected()
                    }
                }
            }
        }
    }

    fun onConnected() { wake.trySend(Unit) }

    private fun changed() = revisions.update { it + 1 }

    private fun stored(send: Boolean) {
        changed()
        if (!send) return
        onConnected()
        NasSyncJobs.request(app, NasSyncJobs.RECORDS)
    }

    private fun notice(message: String) {
        scope.launch(Dispatchers.Main) { Toast.makeText(app, message, Toast.LENGTH_SHORT).show() }
    }

    private fun canQueue(archive: String): Boolean {
        val cfg = NasSettings.current()
        val binding = NasSyncManager.archives.binding
        return cfg.isConfigured && cfg.detailFallbackEnabled && archive != DEVICE_SHELF &&
            archive == binding.offlineId() && !binding.state.value.needsReview
    }

    private suspend fun send(target: ShelfAccess, manual: Boolean) = sync.flush(
        NasSettings.current(), target.archive
    ) { ReadingLibrary.access.value == target && (manual || ReadingLibrary.canSendNow()) }

    /** An active JobService awaits its own bounded flush before releasing its wake lock. */
    suspend fun backgroundSync(): Boolean {
        if (!::app.isInitialized) return false
        val target = ReadingLibrary.access.value
        if (!target.supportsActivity || !ReadingLibrary.canSendNow()) return false
        return send(target, manual = false)
    }

    suspend fun uploadManually() {
        val active = ReadingLibrary.access.value
        if (!active.supportsActivity) return
        try {
            while (send(active, manual = true)) { /* drain the explicit request in bounded batches */ }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            notice("访问和关注暂未同步，已保留在本机")
        }
    }

    suspend fun resolve(
        archive: String, record: RecordContent, parent: RecordContent?, topic: String?
    ): TopicRef? = withContext(Dispatchers.IO) {
        val direct = TopicRef.from(archive, record, parent, topic)
        if (direct != null || record.parentId.isBlank()) direct
        else TopicRef.from(archive, record, ReadingLibrary.parentOf(record), topic)
    }

    fun opened(archive: String, record: RecordContent, parent: RecordContent?, topic: String?) {
        val time = System.currentTimeMillis()
        if (archive.isBlank() || !ReadingLibrary.access.value.canReadCopy(archive)) return
        scope.launch {
            try {
                val ref = resolve(archive, record, parent, topic) ?: return@launch
                val send = canQueue(archive)
                if (db.note(Visit(ref, time), send)) stored(send)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                notice("本次访问未能保存，请检查手机剩余空间")
            }
        }
    }

    /** Called by the host queue consumer on IO before the raw item is acknowledged.
     * A host visit identifies the topic only. It must never advance a floor bookmark. */
    fun hostOpened(tid: String, eventId: String, at: Long) {
        val archive = NasSyncManager.archives.binding.offlineId() ?: DEVICE_SHELF
        val identity = RecordIdentity("stage1st", "stage1st_post_$tid")
        val ref = TopicRef(ShelfKey(archive, identity), identity.contentId, "")
        val send = canQueue(archive)
        if (db.note(Visit(ref, at, eventId, "host"), send)) stored(send)
    }

    override fun onDatabaseCleared() {
        if (!::app.isInitialized) return
        // The user cleared local records. Do not send cached visits during a future pairing.
        db.clear()
        changed()
    }

    fun change(ref: TopicRef, state: FocusState) {
        if (ref.key.archive != ReadingLibrary.access.value.archive) return
        val now = System.currentTimeMillis()
        scope.launch {
            try {
                val cutoff = if (state != FocusState.FOLLOWED) null else ObjectBox.store
                    .boxFor(UniversalRecord::class.java).query().orderDesc(UniversalRecord_.id).build()
                    .use { it.findFirst()?.id ?: 0L }
                if (ref.key.archive != ReadingLibrary.access.value.archive) return@launch
                val send = canQueue(ref.key.archive)
                db.select(ref, state, now, cutoff, send)
                stored(send)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                changed()
                notice("关注状态未能保存，请检查手机剩余空间")
            }
        }
    }

    suspend fun local(key: ShelfKey) = withContext(Dispatchers.IO) { db.topic(key) }

    suspend fun list(archive: String, section: FocusSection) = withContext(Dispatchers.IO) {
        db.list(archive, section, System.currentTimeMillis()).map { row ->
            if (row.ref.title.isNotBlank()) return@map row
            val local = ReadingLibrary.resolve(row.ref.key, allowRemote = false)
            if (local == null || local.title.isBlank()) row
            else row.copy(ref = row.ref.copy(title = local.title.take(240)))
        }
    }

    suspend fun refresh(active: ShelfAccess, section: FocusSection? = null, ref: TopicRef? = null): Boolean =
        withContext(Dispatchers.IO) {
            if (!active.supportsActivity || (ref != null && ref.key.archive != active.archive)) return@withContext false
            try {
                refreshLock.withLock {
                    if (active != ReadingLibrary.access.value) return@withLock false
                    if (ref != null) sync.pull(NasSettings.current(), ref)
                    else sync.refresh(NasSettings.current(), active.archive, checkNotNull(section))
                    true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
        }

    suspend fun changes(topic: FocusTopic, page: Int) = withContext(Dispatchers.IO) {
        val key = topic.ref.key
        val active = ReadingLibrary.access.value
        require(key.archive == active.archive && page >= 0)
        if (active.supportsActivity && !topic.dirty) {
            try {
                return@withContext sync.changes(NasSettings.current(), topic, page)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (topic.baseline == null) throw e
            }
        }
        check(topic.baseline != null)
        localChanges(topic, page, db.opened(key, 0))
    }
}
