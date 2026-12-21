package com.melonhu.indexrecord.share

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Reserve the previous preview's verified files before a new fetch can use any time or byte budget. */
internal suspend fun collectAnswerPhotos(
    urls: Set<String>,
    retain: (Int, String) -> File?,
    fetch: suspend (Int, String) -> File?,
    timeoutMs: Long = 32_000L,
    progress: (Int, Int) -> Unit = { _, _ -> }
): Map<String, File> {
    val images = ConcurrentHashMap<String, File>()
    val missing = mutableListOf<IndexedValue<String>>()
    for (entry in urls.withIndex()) {
        currentCoroutineContext().ensureActive()
        val retained = retain(entry.index, entry.value)
        if (retained == null) missing.add(entry) else images[entry.value] = retained
    }
    if (missing.isEmpty()) return images
    val next = AtomicInteger()
    val completed = AtomicInteger(images.size)
    withTimeoutOrNull(timeoutMs) {
        // At most three children exist. A cancelled request cannot hand a permit to
        // another URL as the timeout is propagating to its siblings.
        val deadline = currentCoroutineContext()
        List(minOf(3, missing.size)) {
            async {
                while (true) {
                    deadline.ensureActive()
                    ensureActive()
                    val (index, url) = missing.getOrNull(next.getAndIncrement()) ?: break
                    try {
                        fetch(index, url)?.let { images[url] = it }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        // A failed origin/cache read leaves just this picture missing.
                    }
                    progress(completed.incrementAndGet(), urls.size)
                }
            }
        }.awaitAll()
    }
    return images
}
