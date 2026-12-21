package com.melonhu.indexrecord.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.melonhu.indexrecord.data.model.DetailRecord
import com.melonhu.indexrecord.data.model.DiscussionFilter
import com.melonhu.indexrecord.data.model.DiscussionNode
import com.melonhu.indexrecord.data.model.DiscussionOrder
import com.melonhu.indexrecord.data.model.DiscussionPage
import com.melonhu.indexrecord.data.model.DiscussionView
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.data.model.topicId
import com.melonhu.indexrecord.data.repository.DiscussionRepository
import com.melonhu.indexrecord.data.repository.LocalDiscussion
import com.melonhu.indexrecord.data.repository.OldTopicServer
import com.melonhu.indexrecord.data.repository.appendDiscussionPage
import com.melonhu.indexrecord.data.repository.mergeDiscussion
import com.melonhu.indexrecord.data.repository.withVerifiedOwner
import com.melonhu.indexrecord.nas.NasConfigSnapshot
import com.melonhu.indexrecord.nas.NasSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

internal data class DiscussionState(
    val filter: DiscussionFilter,
    val page: DiscussionPage,
    val load: DetailLoadState,
    val remoteBusy: Boolean = false,
    val remoteNotice: String? = null,
    val remoteRetry: Boolean = false,
    val remoteLoaded: Int = 0
)

private data class RemoteDirectory(
    val filter: DiscussionFilter,
    val page: DiscussionPage? = null,
    val busy: Boolean = false,
    val notice: String? = null,
    val retry: Boolean = false,
    val retryPrevious: Boolean = false
)

/** Keep per-entry filters, pages and navigation state alive when a child detail covers this list. */
internal class DiscussionViewModel(
    private val seed: DetailRecord,
    start: DiscussionView,
    private val repository: DiscussionRepository = DiscussionRepository()
) : ViewModel() {
    private val initial = DiscussionFilter(start, defaultOrder(start))
    private val filter = MutableStateFlow(initial)
    private val reads = DetailRetry { repository.observe(seed) }
    private val local = MutableStateFlow<Pair<LocalDiscussion?, DetailLoadState>>(null to DetailLoadState.Loading)
    private val remote = MutableStateFlow(RemoteDirectory(initial))
    private var request: Job? = null
    private var config = NasSettings.current()
    val isRetrying = reads.isRetrying
    val state = combine(local, remote, filter) { (snapshot, status), incoming, selected ->
        val nas = incoming.takeIf { it.filter == selected }
        val page = nas?.page
        val base = snapshot?.page(selected.view)?.withVerifiedOwner(page) ?: DiscussionPage(null, seed.title, null)
        // Newer local capture moved to another topic. Never mix in a stale remote list.
        val conflict = base.topicId != null && page?.topicId != null && base.topicId != page.topicId
        DiscussionState(
            selected, mergeDiscussion(base, if (conflict) null else page, selected), status,
            remoteBusy = nas?.busy == true,
            remoteNotice = if (conflict) "本机与 NAS 的主题归属不同，已保留本机目录" else nas?.notice,
            remoteRetry = nas?.retry == true || conflict,
            remoteLoaded = if (conflict) 0 else page?.items?.size ?: 0
        )
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.Lazily,
        DiscussionState(initial, DiscussionPage(null, seed.title, null), DetailLoadState.Loading))

    init {
        viewModelScope.launch {
            reads.snapshots.collect { result ->
                result.fold(
                    onSuccess = { local.value = it to DetailLoadState.Ready },
                    onFailure = {
                        if (it is CancellationException) throw it
                        local.value = local.value.first to DetailLoadState.Failed("无法读取本机目录，请重试")
                    }
                )
            }
        }
        viewModelScope.launch {
            var previous: DiscussionFilter? = null
            combine(filter, NasSettings.config) { selected, cfg -> selected to cfg }.collect { (selected, cfg) ->
                // Do not restart paging on an unrelated setting such as the cleanup timestamp.
                if (previous != selected || !sameSource(config, cfg)) {
                    val queryChanged = previous?.query != null && previous?.query != selected.query
                    previous = selected
                    config = cfg
                    request?.cancel()
                    remote.value = RemoteDirectory(selected)
                    requestPage(debounce = queryChanged)
                }
            }
        }
    }

    private fun sameSource(a: NasConfigSnapshot, b: NasConfigSnapshot) =
        a.enabled == b.enabled && a.detailFallbackEnabled == b.detailFallbackEnabled &&
            a.remoteSearchEnabled == b.remoteSearchEnabled &&
            a.lanBaseUrl == b.lanBaseUrl && a.wanBaseUrl == b.wanBaseUrl && a.bearerToken == b.bearerToken

    private fun defaultOrder(view: DiscussionView) =
        if (seed.platform == "zhihu" && view == DiscussionView.MEMBERS) DiscussionOrder.VOTES else DiscussionOrder.ORIGINAL

    fun selectView(view: DiscussionView) {
        if (view != filter.value.view) filter.value = DiscussionFilter(view, defaultOrder(view))
    }
    fun setFilter(value: DiscussionFilter) { filter.value = value }
    fun retryLocal() = reads.retry()

    fun requestPage(debounce: Boolean = false, previous: Boolean = false) {
        val current = remote.value
        if (current.busy || current.filter != filter.value || !config.isConfigured || !config.detailFallbackEnabled) return
        if (!config.remoteSearchEnabled && current.filter.query.isNotBlank()) {
            remote.value = current.copy(notice = "未开启 NAS 远程检索，仅筛选本机内容")
            return
        }
        val before = previous || (current.retry && current.retryPrevious)
        val page = if (before) current.page?.previousPage ?: return else current.page?.nextPage ?: 0
        val locate = current.page == null && current.filter.view == DiscussionView.MEMBERS &&
            (seed.platform == "bilibili" || seed.platform == "twitter")
        val cfg = config
        remote.value = current.copy(busy = true, notice = null, retry = false)
        request = viewModelScope.launch {
            if (debounce) delay(300)
            val result = try {
                val fallbackTopic = local.value.first?.overview?.topicId ?: seed.topicId()
                val fetched = repository.fetchPage(cfg, seed.identity, current.filter, page, fallbackTopic, locate)
                ensureActive()
                when {
                    fetched == null -> current.copy(notice = "NAS 尚未收录这条记录", retry = true)
                    else -> RemoteDirectory(current.filter, appendDiscussionPage(current.page, fetched, before))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: OldTopicServer) {
                current.copy(notice = "当前 NAS 版本不支持讨论目录，显示本机记录")
            } catch (_: Exception) {
                current.copy(notice = "NAS 目录暂时不可用，已保留加载的记录", retry = true)
            }
            ensureActive()
            if (sameSource(cfg, NasSettings.current()) && filter.value == current.filter) {
                remote.value = result.copy(retryPrevious = before && result.retry)
            }
        }
    }

    suspend fun resolve(item: DiscussionNode): DetailRecord? {
        if (!item.canOpen) return null
        item.record?.let { return it }
        val expected = config
        val record = repository.resolve(RecordIdentity.of(seed.platform, item.id))
        return record?.takeIf { sameSource(expected, NasSettings.current()) }
    }
}
