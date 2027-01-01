package com.melonhu.indexrecord.reading

import android.content.Context
import android.widget.Toast
import com.melonhu.indexrecord.ObjectBox
import com.melonhu.indexrecord.data.model.RecordContent
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.hasDiscussion
import com.melonhu.indexrecord.data.model.identity
import com.melonhu.indexrecord.data.model.resolveRecordIdentity
import com.melonhu.indexrecord.data.model.toEntity
import com.melonhu.indexrecord.data.model.topicId
import com.melonhu.indexrecord.data.repository.DiscussionQueries
import com.melonhu.indexrecord.nas.ArchiveCondition
import com.melonhu.indexrecord.nas.NasDetailFallback
import com.melonhu.indexrecord.nas.NasSettings
import com.melonhu.indexrecord.nas.NasSyncManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

internal data class ShelfAccess(
    val archive: String = "", val connected: Boolean = false,
    val supportsActivity: Boolean = false, val supportsHistory: Boolean = false, val branches: Boolean = false,
    val passages: Boolean = false, val research: Boolean = false
) {
    fun canReadCopy(id: String) = archive.isNotBlank() && (id == archive || id == DEVICE_SHELF)
}

internal object ReadingLibrary {
    private lateinit var app: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val _access = MutableStateFlow(ShelfAccess())
    val access = _access.asStateFlow()
    private val _revision = MutableStateFlow(0L)
    val revision = _revision.asStateFlow()
    private val jobs = ConcurrentHashMap<ShelfKey, Job>()
    private val _working = MutableStateFlow<Set<ShelfKey>>(emptySet())
    val working = _working.asStateFlow()
    private val folder by lazy { File(app.noBackupFilesDir, "reading") }
    private val store by lazy { ReadingStore(File(folder, "library.sqlite")) }
    private val sync by lazy { ReadingSync(store, ::changed) }
    private val pins by lazy {
        val photos = OfflinePhotos(app, File(folder, "pictures"))
        ReadingPins(store, photos.files, photos::save, ::changed)
    }

    fun init(context: Context) {
        app = context.applicationContext
        CollectionLibrary.init(app)
        PassageLibrary.init(app)
        FocusLibrary.init(app)
        val binding = NasSyncManager.archives.binding
        scope.launch {
            combine(binding.state, NasSettings.config, NasSyncManager.readingSupport) { state, cfg, features ->
                val id = state.bound?.id ?: binding.offlineId() ?: DEVICE_SHELF
                val connected = state.condition == ArchiveCondition.READY &&
                    cfg.detailFallbackEnabled && binding.readId(cfg) == id
                val support = features?.takeIf { connected && it.archive == id }
                ShelfAccess(id, connected, support?.activity == true, support?.history == true, support?.branches == true,
                    support?.passages == true, support?.research == true)
            }.distinctUntilChanged().collect {
                _access.value = it
                if (it.connected) wake.trySend(Unit)
            }
        }
        scope.launch {
            var retry: Job? = null
            var backoff = 30_000L
            for (event in wake) {
                retry?.cancel()
                delay(550) // coalesce fast navigation without delaying the local commit
                val active = access.value
                if (!active.connected || !canSendNow()) continue
                try {
                    if (active.passages && PassageLibrary.flush()) wake.trySend(Unit)
                    if (sync.flush(NasSettings.current(), active.archive) {
                            canSendNow() && access.value == active
                        }) wake.trySend(Unit)
                    backoff = 30_000L
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    val wait = backoff
                    backoff = minOf(15 * 60_000L, backoff * 2)
                    retry = scope.launch {
                        delay(wait)
                        if (access.value == active) wake.trySend(Unit)
                    }
                }
            }
        }
    }

    fun onConnected() {
        if (!::app.isInitialized) return
        CollectionLibrary.onConnected()
        FocusLibrary.onConnected()
        wake.trySend(Unit)
    }

    /** Background writes share the archive queue's power and network preferences.
     * An explicit detail read is independent of automatic upload preferences. */
    fun canSendNow(): Boolean {
        val active = access.value
        if (!active.connected) return false
        val cfg = NasSettings.current()
        return cfg.detailFallbackEnabled && NasSyncManager.archives.binding.readId(cfg) == active.archive &&
            NasSyncManager.canAutoSync(cfg)
    }

    suspend fun uploadManually() {
        CollectionLibrary.uploadManually()
        FocusLibrary.uploadManually()
        val cfg = NasSettings.current()
        if (!cfg.isConfigured || !cfg.detailFallbackEnabled) return
        val archive = NasSyncManager.archives.binding.readId(cfg) ?: return
        try {
            while (PassageLibrary.flush(manual = true)) { /* drain this archive only */ }
            while (sync.flush(cfg, archive) {
                NasSyncManager.archives.binding.readId(cfg) == archive && NasSettings.current().detailFallbackEnabled
            }) { /* bounded batches until the explicitly requested catch-up is complete */ }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            notice("阅读进度暂未上传，已保留在本机")
        }
    }

    private fun changed() = _revision.update { it + 1 }
    private fun notice(text: String) {
        scope.launch(Dispatchers.Main) { Toast.makeText(app, text, Toast.LENGTH_SHORT).show() }
    }

    // These two calls are on the existing prune IO path. Failure to read the pin database
    // aborts the prune instead of assuming the protection list is empty.
    fun protectedIds() = store.protectedIds() + jobs.keys.map { it.identity }
    fun hasPendingPin(ids: Set<RecordIdentity>) = jobs.keys.any { it.identity in ids }
    fun <T> whileUnpinned(ids: Set<RecordIdentity>, block: () -> T) = store.whileUnpinned(ids, block)

    private fun local(id: RecordIdentity): UniversalRecord? {
        val queries = DiscussionQueries(ObjectBox.store.boxFor(UniversalRecord::class.java), id.platform)
        return resolveRecordIdentity(id.storageIds().mapNotNull { queries.find(it)?.toEntity() })
    }

    internal fun parentOf(record: RecordContent): RecordContent? {
        var current = record
        val visited = hashSetOf(record.identity)
        repeat(16) {
            if (current.parentId.isBlank()) return null
            val id = RecordIdentity.of(record.platform, current.parentId)
            if (!visited.add(id)) return null
            current = local(id) ?: return null
            if (current.topicId() != null) return current
        }
        return null
    }

    /** Called only by a successful, user-opened detail or the private offline reader. */
    fun opened(archive: String, record: RecordContent, parent: RecordContent?, knownTopic: String?) {
        if (archive.isBlank() || archive != access.value.archive || !record.hasDiscussion()) return
        val now = System.currentTimeMillis()
        val cfg = NasSettings.current()
        val send = cfg.isConfigured && cfg.detailFallbackEnabled &&
            !NasSyncManager.archives.binding.state.value.needsReview
        val value = record.toEntity()
        scope.launch {
            try {
                val root = if (value.topicId() == null && parent?.topicId() == null && knownTopic == null)
                    parentOf(value) ?: parent else parent
                val mark = ReadingMark.opened(archive, value, root, now, send, knownTopic) ?: return@launch
                if (store.merge(mark, local = true)) {
                    changed()
                    if (mark.dirty) wake.trySend(Unit)
                }
            } catch (_: Exception) {
                notice("阅读位置未保存，请检查手机剩余空间")
            }
        }
    }

    suspend fun refresh(key: ShelfKey? = null) = withContext(Dispatchers.IO) {
        val active = access.value
        if (!active.connected || (key != null && key.archive != active.archive)) return@withContext
        try {
            if (key != null) sync.pull(NasSettings.current(), key)
            else sync.recent(NasSettings.current(), active.archive)
            wake.trySend(Unit)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Retain the local result. An ordinary network outage must not block reading.
        }
    }

    suspend fun progress(key: ShelfKey) = withContext(Dispatchers.IO) { store.progress(key) }
    suspend fun recent(archive: String) = withContext(Dispatchers.IO) { store.recent(archive) }
    suspend fun offlineList(archive: String) = withContext(Dispatchers.IO) {
        if (archive == DEVICE_SHELF) store.pins(archive)
        else store.pins(archive) + store.pins(DEVICE_SHELF)
    }
    suspend fun summary(key: ShelfKey) = withContext(Dispatchers.IO) { store.summary(key) }
    suspend fun read(key: ShelfKey) = withContext(Dispatchers.IO) {
        if (access.value.canReadCopy(key.archive)) pins.read(key) else null
    }

    /** Device-only bookmarks predate pairing. A matching id on the currently connected
     * archive is not evidence that it supplied this record. Never resolve against it. */
    suspend fun deviceCollectionArticle(key: ShelfKey) = withContext(Dispatchers.IO) {
        if (key.archive != DEVICE_SHELF || !access.value.canReadCopy(key.archive)) return@withContext null
        pins.read(key)?.let { return@withContext it }
        val record = local(key.identity) ?: return@withContext null
        val info = PinSummary(key, record.readingTitle(), 0, false, 0, 0)
        val copy = OfflineRecord(info, record, emptyList(), null)
        SavedArticle(copy, offlineDocument(copy, emptyMap()))
    }

    suspend fun resolve(key: ShelfKey, allowRemote: Boolean): UniversalRecord? = withContext(Dispatchers.IO) {
        if (key.archive != access.value.archive) return@withContext null
        val record = local(key.identity) ?: if (allowRemote && access.value.connected) {
            NasDetailFallback.findRecord(key.identity)
        } else null
        record?.takeIf { it.identity == key.identity && access.value.archive == key.archive }
    }

    // A pin continues when its header scrolls off screen. An interrupted image pass leaves
    // the body readable and the actual missing count visible on the offline tab.
    private fun edit(key: ShelfKey, block: suspend () -> String) {
        if (!access.value.canReadCopy(key.archive)) return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                notice(block())
            } catch (cancelled: CancellationException) {
                notice("已停止保存，可在离线页查看已保存的部分")
                throw cancelled
            } catch (_: Exception) {
                notice("操作未完成，请检查剩余空间和离线页中的保存状态")
            }
        }
        if (jobs.putIfAbsent(key, job) == null) {
            _working.update { it + key }
            job.invokeOnCompletion {
                _working.update { it - key }
                jobs.remove(key, job)
                changed()
            }
            job.start()
        } else job.cancel()
    }

    fun keep(key: ShelfKey, record: RecordContent, withImages: Boolean, topic: String?) {
        val value = record.toEntity()
        edit(key) {
            val info = pins.keep(key, value, withImages, topic) { access.value.canReadCopy(key.archive) }
            when {
                !withImages -> "已保留正文"
                info.expected == 0 -> "已保留正文，未发现可保存的图片"
                info.saved < info.expected -> "已保留正文，${info.expected - info.saved} 张图片未保存，可在离线页重试"
                else -> "已保留正文和 ${info.saved} 张图片"
            }
        }
    }

    fun cancel(key: ShelfKey) { jobs[key]?.cancel() }

    fun remove(key: ShelfKey) = edit(key) {
        pins.remove(key)
        "已取消离线保留"
    }
}
