package com.melonhu.indexrecord.reading

import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/** Enqueue on the caller in tap order, but perform SQLite writes off the UI thread.
 * The queue belongs to the process, so closing a detail cannot discard its final tap. */
internal class CollectionWrites(scope: CoroutineScope) {
    private val queue = Channel<() -> Unit>(Channel.UNLIMITED)
    private val active = ConcurrentHashMap<ShelfKey, Int>()
    init {
        scope.launch(Dispatchers.IO) { for (action in queue) action() }
    }
    fun busy(key: ShelfKey) = active.containsKey(key)

    fun enqueue(key: ShelfKey, action: () -> Unit, completed: (Boolean) -> Unit) {
        active.compute(key) { _, n -> (n ?: 0) + 1 }
        queue.trySend {
            var saved = false
            try {
                action()
                saved = true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Publish the failure and reload the persisted state, not the optimistic one.
            } finally {
                active.computeIfPresent(key) { _, n -> (n - 1).takeIf { it > 0 } }
                completed(saved)
            }
        }
    }
}

/** The server accepts an entire array. Immediately before a tag write, reapply only
 * the user's changes to the latest remote array. A never-loaded offline editor must
 * not erase labels already present on the Web. */
internal suspend fun syncCollectionField(
    db: CollectionStore, snapshot: CollectionEntry, field: String, stamp: Long,
    allowed: () -> Boolean, readTags: suspend () -> JsonObject?,
    put: suspend (JsonObject) -> JsonObject, changed: () -> Unit
): Boolean {
    val key = snapshot.key
    require(key.archive.isNotBlank() && key.archive != DEVICE_SHELF)
    fun current() = db.item(key)?.takeIf { it.pending[field] == stamp }
    if (!allowed()) return false
    var row = current() ?: return true
    var sentAt = stamp
    if (field == CollectionEntry.TAGS) {
        val json = readTags() ?: return false
        val remote = CollectionEntry.parse(key.archive, json)
        check(remote.key == key)
        db.reconcile(remote)
        changed()
        row = current() ?: return true
        if (row.tags == remote.tags) {
            db.reconcile(remote, field to stamp)
            changed()
            return true
        }
        // Never clip a merged list to fit the protocol. Leave the conflict editable.
        if (row.tags.size > 32) return false
        sentAt = maxOf(stamp, (json["tagsAt"]?.asLong ?: 0L) + 1)
    }
    if (!allowed()) return false
    val request = row.request(field).apply { addProperty("changedAt", sentAt) }
    val reply = CollectionEntry.parse(key.archive, put(request))
    check(reply.key == key)
    db.reconcile(reply, field to stamp)
    changed()
    return true
}
