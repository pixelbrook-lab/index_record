package com.melonhu.indexrecord.nas

import io.objectbox.BoxStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException

internal data class NasArchiveReview(
    val running: Boolean = false,
    val done: Long = 0L,
    val total: Long = 0L,
    val diff: NasArchiveDiff? = null,
    val note: String? = null
)

/**
 * All upload and review entry points run on IO under the same sync mutex.
 * No network response can commit a switched archive unless it matches both the preview
 * and the final identity probe. Counts alone are never accepted as per-item receipts.
 */
internal class NasArchiveWorkflow(
    val binding: NasArchiveBinding,
    private val api: NasApiClient,
    private val current: () -> NasConfigSnapshot = NasSettings::current
) {
    private val _review = MutableStateFlow(NasArchiveReview())
    val review = _review.asStateFlow()
    @Volatile private var pending: NasArchivePlan? = null

    fun reset() {
        pending = null
        _review.value = NasArchiveReview()
        binding.invalidate()
    }

    fun dismiss() {
        if (!_review.value.running) {
            pending = null
            _review.value = NasArchiveReview()
        }
    }

    fun observe(cfg: NasConfigSnapshot, remote: NasArchiveIdentity, state: NasSyncCursorState, revision: Long): ArchiveCondition {
        if (!cfg.sameArchiveConfig(current())) throw NasSyncPaused()
        val before = binding.state.value
        val mode = binding.observe(cfg, remote, state.ackedRecords.size.toLong(),
            state.ackedSnapshotKeys.size.toLong(), revision)
        if (before.remote != binding.state.value.remote && pending?.diff?.target != binding.state.value.remote) dismiss()
        return mode
    }

    fun probe(
        cfg: NasConfigSnapshot, state: NasSyncCursorState, force: Boolean = false, forceReview: Boolean = false
    ): NasArchiveIdentity {
        val revision = binding.revision
        val mark = api.fetchArchiveIdentity(cfg, force)
        if (!cfg.sameArchiveConfig(current())) throw NasSyncPaused()
        if (forceReview) {
            binding.observe(cfg, mark, state.ackedRecords.size.toLong(), state.ackedSnapshotKeys.size.toLong(),
                expectedRevision = revision, forceReview = true)
        } else observe(cfg, mark, state, revision)
        if (binding.state.value.remote != mark) throw NasSyncPaused()
        return mark
    }

    suspend fun beforeSync(
        cfg: NasConfigSnapshot, ledger: NasSyncStateStore, store: BoxStore,
        stillAllowed: () -> Unit, install: suspend (NasArchivePlan) -> Unit
    ) {
        val snapshot = ledger.load()
        check(!ledger.corruptProtected) { "同步账本损坏，请先恢复账本" }
        val mark = probe(cfg, snapshot)
        if (binding.state.value.condition == ArchiveCondition.MIGRATING) {
            if (pending == null) compare(cfg, ledger, store, automatic = true, stillAllowed, install)
            if (pending != null) throw NasArchiveHoldException("原有同步进度与资料库不一致，请检查核对结果")
        }
        stillAllowed()
        if (mark.id != binding.requireWrite(cfg).id) throw NasSyncPaused()
    }

    /** User explicitly initiated checks may contact the selected destination even when it changed.
     * The only payload before consent to upload is an ordered list of identifiers.
     */
    suspend fun compare(
        cfg: NasConfigSnapshot, ledger: NasSyncStateStore, store: BoxStore, automatic: Boolean,
        stillAllowed: () -> Unit, install: suspend (NasArchivePlan) -> Unit
    ): NasArchiveDiff {
        pending = null
        _review.value = NasArchiveReview(running = true)
        try {
            val previous = ledger.load()
            // A failed crash-safe swap can be repaired only by an explicit, fresh comparison.
            check(!automatic || !ledger.corruptProtected) { "同步账本损坏，请手动核对资料库" }
            val modeBefore = binding.state.value.condition
            val target = if (automatic) checkNotNull(binding.state.value.remote) else probe(cfg, previous, force = true, forceReview = ledger.corruptProtected)
            if (target.legacy) throw NasArchiveHoldException("请先升级至 NAS 1.4.0，再核对资料库")
            if (automatic && modeBefore != ArchiveCondition.MIGRATING) throw NasSyncPaused()
            fun checkTarget() {
                stillAllowed()
                if (!cfg.sameArchiveConfig(current()) || binding.state.value.remote != target ||
                    ledger.peekCached() !== previous) throw NasSyncPaused()
            }
            checkTarget()
            val caps = api.fetchCapabilities(cfg, forceRefresh = false)
            check(caps.contentVerification == 1 && caps.archive == target) { "资料库已变化，请刷新后重新核对" }
            val plan = NasArchiveAudit.compare(store, previous, target, caps.verifyBatchLimit,
                progress = { done, total ->
                    checkTarget()
                    _review.value = NasArchiveReview(running = true, done = done, total = total)
                }
            ) { pairs, keys ->
                checkTarget()
                api.fetchContentDigests(cfg, identities = pairs, snapshotKeys = keys, target = target)
            }
            currentCoroutineContext().ensureActive()
            checkTarget()
            // Re-probe explicitly so a restore or external import cannot be hidden by a cached URL.
            if (api.fetchArchiveIdentity(cfg, true) != target) {
                binding.rejected(cfg)
                throw NasArchiveHoldException("核对期间资料库发生变化，请重新核对")
            }
            currentCoroutineContext().ensureActive()
            checkTarget()
            if (automatic && plan.diff.demonstratesContinuity &&
                binding.state.value.condition == ArchiveCondition.MIGRATING) {
                install(plan)
                _review.value = NasArchiveReview(note = "原有记录和快照核对完成")
            } else {
                pending = plan
                _review.value = NasArchiveReview(diff = plan.diff)
            }
            return plan.diff
        } catch (error: Throwable) {
            pending = null
            _review.value = NasArchiveReview(note = if (error is CancellationException || error is NasSyncPaused)
                "核对已暂停，原有数据和进度未删除" else error.message ?: "核对失败，请稍后重试")
            throw error
        }
    }

    suspend fun confirm(cfg: NasConfigSnapshot, expected: NasArchiveDiff, install: suspend (NasArchivePlan) -> Unit) {
        val plan = pending ?: throw IOException("核对结果已过期，请重新检查")
        check(plan.diff === expected && cfg.sameArchiveConfig(current())) { "配对信息已变化，请重新检查" }
        _review.value = NasArchiveReview(running = true)
        try {
            val mark = api.fetchArchiveIdentity(cfg, forceRefresh = true)
            if (mark != plan.diff.target || binding.state.value.remote != mark || !cfg.sameArchiveConfig(current())) {
                binding.rejected(cfg)
                throw NasArchiveHoldException("确认前资料库发生变化，请重新核对")
            }
            currentCoroutineContext().ensureActive()
            install(plan)
            _review.value = NasArchiveReview(note = if (plan.diff.hasWork)
                "已采用核对结果。缺项按同步条件补传，也可手动补传。" else "本机记录与快照已核对")
        } catch (error: Throwable) {
            _review.value = NasArchiveReview(note = error.message ?: "未能完成确认，请重新核对")
            throw error
        } finally {
            pending = null
        }
    }
}
