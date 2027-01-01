package com.melonhu.indexrecord.ui.search

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.nas.NasConfigSnapshot
import com.melonhu.indexrecord.nas.NasHttpFailure
import com.melonhu.indexrecord.search.SearchFilter
import com.melonhu.indexrecord.search.SearchMatchSource
import com.melonhu.indexrecord.search.SearchRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

internal enum class LookupMode { POST, IMAGE, VERSIONS }

internal fun remoteNotice(e: Exception) = when {
    e is NasHttpFailure && e.code == 409 -> "资料库已变化，请核对配对后重试"
    e is NasHttpFailure && e.code == 404 -> "此版本或入口不可用，请检查 NAS 版本后重试"
    e is NasHttpFailure && e.code in listOf(401, 403) -> "NAS 配对已失效"
    e is NasHttpFailure && e.code in listOf(413, 422) -> "请核对图片或查询内容后重试"
    else -> "归档读取未完成，请稍后重试"
}

/** A query owns its jobs. Navigating back or changing inputs invalidates every late result. */
internal class LookupSession(
    private val scope: CoroutineScope,
    private val open: (UniversalRecord) -> Unit
) {
    var rows by mutableStateOf<List<LookupHit>>(emptyList())
        private set
    var notice by mutableStateOf("")
        private set
    var searched by mutableStateOf(false)
        private set
    var busy by mutableStateOf(false)
        private set
    var version by mutableStateOf<TextVersion?>(null)
        private set
    var moreRemote by mutableStateOf(false)
        private set
    var moreLocal by mutableStateOf(false)
        private set
    private var nextLocal = 0L
    private var nextRemote = 0
    private var operation: Job? = null
    private var remote: LookupRemote? = null
    private var query = ""

    fun reset() {
        stop()
        searched = false
        rows = emptyList()
        version = null
        nextLocal = 0
        nextRemote = 0
        moreRemote = false
        moreLocal = false
        remote = null
        query = ""
    }

    fun back() {
        stop()
        version = null
    }

    private fun stop() {
        operation?.cancel()
        busy = false
        notice = ""
    }

    private fun run(block: suspend () -> Unit) {
        stop()
        busy = true
        operation = scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                notice = remoteNotice(e)
            } finally {
                if (currentCoroutineContext()[Job]?.isActive == true) busy = false
            }
        }
    }

    fun select(hit: LookupHit) = run {
        val pinned = hit.history
        if (pinned != null) {
            version = if (pinned.local) localVersion(hit) else requireNotNull(remote).version(hit, 0)
        } else {
            val row = hit.record ?: localRecord(hit) ?: remote?.current(hit)
            currentCoroutineContext().ensureActive()
            if (row != null) open(row) else notice = "本机未保留该条目，暂时无法取回原帖"
        }
    }

    fun continueVersion() = run {
        val current = requireNotNull(version)
        val page = requireNotNull(remote).version(current.hit, requireNotNull(current.offset))
        version = page.copy(text = current.text + page.text)
    }

    private suspend fun localPage() {
        val page = localVersions(query, nextLocal)
        rows = rows + page.rows
        moreLocal = page.more
        nextLocal = page.nextLocalId
    }

    private suspend fun remotePage() {
        val page = requireNotNull(remote).search(LookupMode.VERSIONS, query, offset = nextRemote)
        rows = rows + page.rows
        nextRemote += page.rows.size
        moreRemote = page.more && page.rows.isNotEmpty()
    }

    fun more(local: Boolean) = run { if (local) localPage() else remotePage() }

    private suspend fun lane(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            notice = remoteNotice(e)
        }
    }

    fun search(
        mode: LookupMode, input: String, cfg: NasConfigSnapshot?,
        allowed: LookupRemote?, photo: LookupPhoto? = null
    ) {
        reset()
        query = safeLookupText(input)
        remote = allowed
        searched = true
        run {
            when (mode) {
                LookupMode.IMAGE -> {
                    if (photo == null || allowed == null) {
                        notice = "需要已配对的 NAS 才能按图匹配。也可选择图片中的文字在本机查找。"
                        return@run
                    }
                    // Quick fingerprints first. Invoking a cold visual model is always optional.
                    val page = allowed.search(mode, "", photo)
                    rows = page.rows
                    notice = page.notice
                }
                LookupMode.VERSIONS -> coroutineScope {
                    launch { lane { localPage() } }
                    if (allowed != null) launch { lane { remotePage() } }
                }
                LookupMode.POST -> {
                    val url = PublicLink.from(query)
                    if (url != null) {
                        coroutineScope {
                            launch { lane {
                                val local = localLink(url)
                                rows = (local + rows).distinctBy { it.platform to it.platformId }
                            } }
                            if (allowed != null) launch { lane {
                                val page = allowed.search(mode, url.url)
                                rows = (rows + page.rows).distinctBy { it.platform to it.platformId }
                            } }
                        }
                    } else {
                        val exact = setOf(SearchMatchSource.TEXT_EXACT, SearchMatchSource.OCR_EXACT)
                        SearchRuntime.search(
                            query, SearchFilter(sources = exact), 50, cfg ?: NasConfigSnapshot(), true
                        ).collect { stage ->
                            rows = stage.output.results.map { item ->
                                val r = item.record
                                LookupHit(
                                    r.platform, r.platformId, r.title,
                                    if (item.matchedOcrSnippet != null) "图中文字" else "正文",
                                    r.captureTime,
                                    item.textExactSnippet ?: item.matchedOcrSnippet.orEmpty(),
                                    r.authorName, r
                                )
                            }
                            if (stage.issue != null) notice = "部分来源暂时不可用，已保留其他命中"
                        }
                    }
                }
            }
        }
    }

    fun similar(photo: LookupPhoto) = run {
        val page = requireNotNull(remote).search(LookupMode.IMAGE, "", photo, visual = true)
        rows = (rows + page.rows).distinctBy { it.platform to it.platformId }
        notice = page.notice
    }
}
