package com.melonhu.indexrecord.nas

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.IOException

/** Coalesce noisy Android callbacks. The durable outbox remains authoritative if this process exits. */
internal class NasCatchup(
    scope: CoroutineScope,
    private val allowed: () -> Boolean,
    private val reconcile: suspend () -> Result<String>,
    private val onFailure: (Throwable) -> Unit,
    private val settleMs: Long = 2500,
    private val minimumIntervalMs: Long = 60_000
) {
    private val signals = Channel<Unit>(Channel.CONFLATED)

    fun request() {
        signals.trySend(Unit)
    }

    init {
        scope.launch {
            var retries = 0
            for (signal in signals) {
                delay(settleMs)
                signals.tryReceive()
                if (!allowed()) continue
                val error = try {
                    reconcile().exceptionOrNull()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    e
                }
                if (error != null) onFailure(error)
                if (error is IOException && error !is NasSyncPaused && error !is NasPartialSyncException &&
                    !isNasClientError(error) && retries < 3) {
                    retries++
                    request()
                } else {
                    retries = 0
                }
                delay(minimumIntervalMs)
            }
        }
    }
}

/** Only the dashboard notification can be replaced. Each commit is durable
 * before request() and each read observes the current queue, never an old delta. */
internal class NasPendingRefresh(
    scope: CoroutineScope,
    private val intervalMs: Long = 300L,
    private val onFailure: (Exception) -> Unit,
    private val refresh: suspend () -> Unit
) {
    private val changes = Channel<Unit>(Channel.CONFLATED)

    init {
        scope.launch {
            for (change in changes) {
                try {
                    refresh()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    onFailure(e)
                }
                // Leading and trailing refresh, even under a sustained import.
                delay(intervalMs)
            }
        }
    }

    fun request() {
        changes.trySend(Unit)
    }
}
