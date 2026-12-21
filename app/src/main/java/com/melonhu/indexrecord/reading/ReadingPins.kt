package com.melonhu.indexrecord.reading

import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.markdown.MdDocument
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class SavedArticle(val item: OfflineRecord, val document: MdDocument)

/** Pins only copy the detail the user selected. Saving is independent of the capture/index
 * pipeline, so it also works for a NAS-only record with a negative local id. */
internal class ReadingPins(
    private val store: ReadingStore,
    private val files: OfflineFiles,
    private val savePhoto: (ShelfKey, String, Long) -> Boolean,
    private val changed: () -> Unit
) {
    // Never hold this lock while waiting for a network request. Edits of the same key
    // are serialized by ReadingLibrary. Other bodies can be pinned immediately.
    private val writes = Mutex()
    private val downloads = Mutex()

    suspend fun keep(
        key: ShelfKey, record: UniversalRecord, withImages: Boolean, knownTopic: String? = null,
        allowed: () -> Boolean = { true }
    ): PinSummary {
        check(allowed()) { "资料库已变化" }
        val urls = if (withImages) offlineUrls(record) else emptyList()
        val info = PinSummary(key, record.readingTitle(), System.currentTimeMillis(), withImages, urls.size, 0)
        val item = OfflineRecord(info, record, urls, record.readingTopic(knownTopic))
        // The pin is durable and protects the record before any optional network operation.
        writes.withLock {
            store.pin(item)
            changed()
            files.retainOnly(key, urls)
        }
        val kept = files.available(item)
        var budget = OfflineFiles.MAX_RECORD - kept.values.sumOf { it.length() }
        var saved = kept.size
        if (saved > 0) store.updateSaved(key, saved)
        for (url in urls) {
            currentCoroutineContext().ensureActive()
            if (!allowed() || budget <= 0L) break
            if (url in kept) continue
            val ok = downloads.withLock {
                if (!allowed()) return@withLock false
                try { savePhoto(key, url, budget) } catch (_: Exception) { false }
            }
            val image = files.file(key, url)
            if (ok && files.valid(image)) {
                budget -= image.length()
                store.updateSaved(key, ++saved)
                changed()
            }
        }
        return info.copy(saved = saved)
    }

    suspend fun remove(key: ShelfKey) = writes.withLock {
        files.retainOnly(key, emptyList())
        store.unpin(key)
        changed()
    }

    fun read(key: ShelfKey): SavedArticle? {
        val item = store.offline(key) ?: return null
        val available = files.available(item)
        val actual = item.summary.copy(saved = available.size)
        if (actual != item.summary && writes.tryLock()) {
            try {
                if (store.summary(key) == item.summary) {
                    store.updateSaved(key, actual.saved)
                    changed()
                }
            } finally {
                writes.unlock()
            }
        }
        return SavedArticle(item.copy(summary = actual), offlineDocument(item, available))
    }
}
