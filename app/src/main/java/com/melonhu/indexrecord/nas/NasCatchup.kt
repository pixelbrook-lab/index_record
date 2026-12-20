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

internal fun isNasClientError(error: Throwable): Boolean =
    error is NasArchiveHoldException || listOf(400, 401, 403, 404, 409, 413, 422).any { error.message.orEmpty().contains("HTTP $it") }
