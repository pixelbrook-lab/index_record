package com.melonhu.indexrecord.viewmodel

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.identity
import com.melonhu.indexrecord.data.model.DiscussionView
import com.melonhu.indexrecord.reading.ReadingLibrary

/** Each visit owns its reading context, even when the same record occurs twice in the stack. */
class DetailNavigationEntry internal constructor(
    val key: Long,
    val record: UniversalRecord,
    internal val directory: DiscussionView? = null
) : ViewModelStoreOwner {
    override val viewModelStore = ViewModelStore()
    internal var compositionCount = 0
    internal var removed = false
    internal var readingTopic: String? = null
    // A still-open detail can outlive a confirmed archive handover. Its actions must
    // never be silently rebound to a different library with the same content ids.
    internal var readingArchive: String = ReadingLibrary.access.value.archive
        private set

    internal fun attachReadingArchive(archive: String) {
        if (readingArchive.isBlank()) readingArchive = archive
    }
}

class DetailNavigationViewModel : ViewModel() {
    enum class Action { PUSH, POP }

    private val stack = mutableStateListOf<DetailNavigationEntry>()
    val entries: List<DetailNavigationEntry> get() = stack
    private var nextKey = 0L
    private val exitingEntries = mutableSetOf<DetailNavigationEntry>()
    var lastAction by mutableStateOf(Action.PUSH)
        private set

    fun push(record: UniversalRecord) {
        val directory = if (record.platform == "zhihu" && record.recordType == "question") DiscussionView.MEMBERS else null
        add(record, directory)
    }

    /** Keep the real entry as the anchor even if a question or thread page was never captured. */
    internal fun pushDiscussion(record: UniversalRecord, view: DiscussionView) = add(record, view)

    /** An in-flight NAS selection must not navigate after the user has already left its page. */
    internal fun openFromDirectory(entry: DetailNavigationEntry, record: UniversalRecord) {
        if (stack.lastOrNull() !== entry) return
        val origin = stack.getOrNull(stack.lastIndex - 1)
        if (origin != null && origin.directory == null && origin.record.identity == record.identity) pop()
        else {
            push(record)
            if (stack.lastOrNull() !== entry) stack.last().readingTopic = entry.readingTopic
        }
    }

    private fun add(record: UniversalRecord, directory: DiscussionView?) {
        val top = stack.lastOrNull()
        val current = top?.record
        if (current != null && top.directory == directory && current.platform == record.platform &&
            current.recordType == record.recordType && current.platformId == record.platformId) return
        lastAction = Action.PUSH
        stack.add(DetailNavigationEntry(nextKey++, record, directory))
    }

    fun pop(): Boolean {
        if (stack.isEmpty()) return false
        lastAction = Action.POP
        val entry = stack.removeAt(stack.lastIndex)
        entry.removed = true
        if (entry.compositionCount == 0) entry.viewModelStore.clear() else exitingEntries.add(entry)
        return true
    }

    fun attach(entry: DetailNavigationEntry) {
        entry.compositionCount++
    }

    fun detach(entry: DetailNavigationEntry) {
        entry.compositionCount--
        if (entry.removed && entry.compositionCount == 0) {
            exitingEntries.remove(entry)
            entry.viewModelStore.clear()
        }
    }

    override fun onCleared() {
        (stack + exitingEntries).forEach { it.viewModelStore.clear() }
        exitingEntries.clear()
    }
}
