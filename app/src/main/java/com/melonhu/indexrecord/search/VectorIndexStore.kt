package com.melonhu.indexrecord.search

import java.io.File
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

internal data class VectorHit(
    val id: Long,
    val similarity: Float
)

internal data class TextVectorHit(
    val id: Long,
    val isChunk: Boolean,
    val similarity: Float
)

internal class VectorIndexStore(
    private val indexFile: File,
    private val dimensions: Long = DEFAULT_DIMENSIONS
) : AutoCloseable {

    private val rwLock = ReentrantReadWriteLock()
    private var nativePtr: Long = 0L
    private var dirty: Boolean = false
    private var pendingOpen = indexFile.length() > 0L

    // Providers and keyword search can use the text index without allocating the
    // native graph. Only the first real vector operation needs an exclusive open.
    private inline fun <T> readIndex(action: () -> T): T {
        rwLock.read {
            if (!pendingOpen) return action()
        }
        return rwLock.write {
            if (pendingOpen) ensureOpen()
            action()
        }
    }

    private fun openOrCreate(): Long {
        indexFile.parentFile?.mkdirs()
        if (indexFile.exists() && indexFile.length() > 0L) {
            val loaded = runCatching {
                UsearchNative.nativeOpen(
                    path = indexFile.absolutePath,
                    viewOnly = false,
                    expansionAdd = DEFAULT_EXPANSION_ADD,
                    expansionSearch = DEFAULT_EXPANSION_SEARCH
                )
            }.getOrNull()
            if (loaded != null && loaded != 0L) {
                return loaded
            }
        }
        return UsearchNative.nativeCreate(
            dimensions = dimensions,
            metric = "cos",
            quantization = "f16",
            capacity = 1024L,
            connectivity = DEFAULT_CONNECTIVITY,
            expansionAdd = DEFAULT_EXPANSION_ADD,
            expansionSearch = DEFAULT_EXPANSION_SEARCH
        )
    }

    fun size(): Long = readIndex {
        if (nativePtr == 0L) 0L else UsearchNative.nativeSize(nativePtr)
    }

    fun upsertTextVector(recordId: Long, vector: FloatArray) {
        if (vector.size.toLong() != dimensions) return
        rwLock.write {
            ensureOpen()
            UsearchNative.nativeAdd(nativePtr, textKey(recordId), vector)
            dirty = true
        }
    }

    fun upsertTextChunkVector(chunkId: Long, vector: FloatArray) {
        if (vector.size.toLong() != dimensions) return
        rwLock.write {
            ensureOpen()
            UsearchNative.nativeAdd(nativePtr, textChunkKey(chunkId), vector)
            dirty = true
        }
    }

    fun upsertImageVector(imageId: Long, vector: FloatArray) {
        if (vector.size.toLong() != dimensions) return
        rwLock.write {
            ensureOpen()
            UsearchNative.nativeAdd(nativePtr, imageKey(imageId), vector)
            dirty = true
        }
    }

    fun removeTextVector(recordId: Long): Boolean = rwLock.write {
        if (pendingOpen) ensureOpen()
        if (nativePtr == 0L) return@write false
        if (UsearchNative.nativeRemove(nativePtr, textKey(recordId))) {
            dirty = true
            true
        } else {
            false
        }
    }

    fun removeRawKeys(rawKeys: LongArray): Int {
        if (rawKeys.isEmpty()) return 0
        return rwLock.write {
            if (pendingOpen) ensureOpen()
            if (nativePtr == 0L) return@write 0
            var removed = 0
            for (key in rawKeys) {
                if (UsearchNative.nativeRemove(nativePtr, key)) {
                    removed++
                    dirty = true
                }
            }
            removed
        }
    }

    fun searchTextTopK(queryVector: FloatArray, limit: Int = 40): List<TextVectorHit> {
        if (limit <= 0 || queryVector.size.toLong() != dimensions) return emptyList()
        return readIndex {
            if (nativePtr == 0L || UsearchNative.nativeSize(nativePtr) == 0L) {
                return@readIndex emptyList()
            }
            val outKeys = LongArray(limit)
            val outDistances = FloatArray(limit)
            val count = UsearchNative.nativeSearchFiltered(
                ptr = nativePtr,
                query = queryVector,
                limit = limit,
                keyMask = IMAGE_KEY_FLAG,
                expectedValue = 0L,
                outKeys = outKeys,
                outDistances = outDistances
            )
            collectTextHits(count, outKeys, outDistances)
        }
    }

    fun searchImageTopK(queryVector: FloatArray, limit: Int = 40): List<VectorHit> =
        searchByModality(queryVector, limit, expectedFlag = IMAGE_KEY_FLAG)

    fun searchTextInKeys(queryVector: FloatArray, candidateVectorKeys: LongArray, limit: Int = 40): List<TextVectorHit> {
        if (limit <= 0 || candidateVectorKeys.isEmpty() || queryVector.size.toLong() != dimensions) return emptyList()
        return readIndex {
            if (nativePtr == 0L || UsearchNative.nativeSize(nativePtr) == 0L) return@readIndex emptyList()
            val countToFetch = minOf(limit, candidateVectorKeys.size)
            val outKeys = LongArray(countToFetch)
            val outDistances = FloatArray(countToFetch)
            val count = UsearchNative.nativeSearchInKeys(
                ptr = nativePtr,
                query = queryVector,
                candidateKeys = candidateVectorKeys,
                limit = countToFetch,
                outKeys = outKeys,
                outDistances = outDistances
            )
            collectTextHits(count, outKeys, outDistances)
        }
    }

    private fun collectTextHits(
        count: Int,
        outKeys: LongArray,
        outDistances: FloatArray
    ): List<TextVectorHit> {
        val hits = ArrayList<TextVectorHit>(count)
        for (i in 0 until count) {
            val rawKey = outKeys[i]
            val similarity = (1f - outDistances[i]).coerceIn(-1f, 1f)
            hits.add(
                TextVectorHit(
                    id = extractId(rawKey),
                    isChunk = isTextChunkKey(rawKey),
                    similarity = similarity
                )
            )
        }
        return hits
    }

    fun searchImageInKeys(queryVector: FloatArray, candidateImageIds: LongArray, limit: Int = 40): List<VectorHit> {
        if (limit <= 0 || candidateImageIds.isEmpty() || queryVector.size.toLong() != dimensions) return emptyList()
        val maskedKeys = LongArray(candidateImageIds.size) { i -> imageKey(candidateImageIds[i]) }
        return readIndex {
            if (nativePtr == 0L || UsearchNative.nativeSize(nativePtr) == 0L) return@readIndex emptyList()
            val countToFetch = minOf(limit, candidateImageIds.size)
            val outKeys = LongArray(countToFetch)
            val outDistances = FloatArray(countToFetch)
            val count = UsearchNative.nativeSearchInKeys(
                ptr = nativePtr,
                query = queryVector,
                candidateKeys = maskedKeys,
                limit = countToFetch,
                outKeys = outKeys,
                outDistances = outDistances
            )
            val hits = ArrayList<VectorHit>(count)
            for (i in 0 until count) {
                val id = extractId(outKeys[i])
                val similarity = (1f - outDistances[i]).coerceIn(-1f, 1f)
                hits.add(VectorHit(id = id, similarity = similarity))
            }
            hits
        }
    }

    private fun searchByModality(
        queryVector: FloatArray,
        limit: Int,
        expectedFlag: Long
    ): List<VectorHit> {
        if (limit <= 0 || queryVector.size.toLong() != dimensions) return emptyList()
        return readIndex {
            if (nativePtr == 0L || UsearchNative.nativeSize(nativePtr) == 0L) {
                return@readIndex emptyList()
            }
            val outKeys = LongArray(limit)
            val outDistances = FloatArray(limit)
            val count = UsearchNative.nativeSearchFiltered(
                ptr = nativePtr,
                query = queryVector,
                limit = limit,
                keyMask = IMAGE_KEY_FLAG,
                expectedValue = expectedFlag,
                outKeys = outKeys,
                outDistances = outDistances
            )
            val hits = ArrayList<VectorHit>(count)
            for (i in 0 until count) {
                val id = extractId(outKeys[i])
                val similarity = (1f - outDistances[i]).coerceIn(-1f, 1f)
                hits.add(VectorHit(id = id, similarity = similarity))
            }
            hits
        }
    }

    fun flushIfDirty() {
        rwLock.write {
            if (!dirty || nativePtr == 0L) return
            val tmpFile = File(indexFile.parentFile, "${indexFile.name}.tmp")
            UsearchNative.nativeSave(nativePtr, tmpFile.absolutePath)
            if (indexFile.exists()) {
                indexFile.delete()
            }
            if (!tmpFile.renameTo(indexFile)) {
                tmpFile.copyTo(indexFile, overwrite = true)
                tmpFile.delete()
            }
            dirty = false
        }
    }

    fun clear() {
        rwLock.write {
            pendingOpen = false
            indexFile.parentFile?.mkdirs()
            if (nativePtr != 0L) {
                UsearchNative.nativeDestroy(nativePtr)
                nativePtr = 0L
            }
            if (indexFile.exists()) indexFile.delete()
            val tmpFile = File(indexFile.parentFile, "${indexFile.name}.tmp")
            if (tmpFile.exists()) tmpFile.delete()
            nativePtr = UsearchNative.nativeCreate(
                dimensions = dimensions,
                metric = "cos",
                quantization = "f16",
                capacity = 1024L,
                connectivity = DEFAULT_CONNECTIVITY,
                expansionAdd = DEFAULT_EXPANSION_ADD,
                expansionSearch = DEFAULT_EXPANSION_SEARCH
            )
            dirty = false
        }
    }

    /**
     * Unloads the in-memory USearch graph completely and removes on-disk files without re-allocating
     * an empty native index or marking dirty, preventing future `flushIfDirty()` calls from rewriting stale data.
     */
    fun clearAndReleaseDisk() {
        rwLock.write {
            pendingOpen = false
            if (nativePtr != 0L) {
                UsearchNative.nativeDestroy(nativePtr)
                nativePtr = 0L
            }
            if (indexFile.exists()) indexFile.delete()
            val tmpFile = File(indexFile.parentFile, "${indexFile.name}.tmp")
            if (tmpFile.exists()) tmpFile.delete()
            dirty = false
        }
    }

    private fun ensureOpen() {
        if (nativePtr == 0L) {
            nativePtr = openOrCreate()
            pendingOpen = false
        }
    }

    override fun close() {
        rwLock.write {
            pendingOpen = false
            if (dirty && nativePtr != 0L) {
                runCatching {
                    val tmpFile = File(indexFile.parentFile, "${indexFile.name}.tmp")
                    UsearchNative.nativeSave(nativePtr, tmpFile.absolutePath)
                    if (indexFile.exists()) indexFile.delete()
                    if (!tmpFile.renameTo(indexFile)) {
                        tmpFile.copyTo(indexFile, overwrite = true)
                        tmpFile.delete()
                    }
                }
                dirty = false
            }
            if (nativePtr != 0L) {
                UsearchNative.nativeDestroy(nativePtr)
                nativePtr = 0L
            }
        }
    }

    companion object {
        const val DEFAULT_DIMENSIONS = 768L
        const val DEFAULT_CONNECTIVITY = 16L
        const val DEFAULT_EXPANSION_ADD = 128L
        const val DEFAULT_EXPANSION_SEARCH = 64L
        const val VECTOR_INDEX_FILENAME = "record_vectors.usearch"
        private const val IMAGE_KEY_FLAG = 1L shl 62
        private const val TEXT_CHUNK_KEY_FLAG = 1L shl 61
        private const val KEY_FLAGS_MASK = IMAGE_KEY_FLAG or TEXT_CHUNK_KEY_FLAG

        fun textKey(recordId: Long): Long = recordId
        fun textChunkKey(chunkId: Long): Long = TEXT_CHUNK_KEY_FLAG or chunkId
        fun imageKey(imageId: Long): Long = IMAGE_KEY_FLAG or imageId
        fun isTextChunkKey(key: Long): Boolean = (key and TEXT_CHUNK_KEY_FLAG) != 0L
        fun extractId(key: Long): Long = key and KEY_FLAGS_MASK.inv()
    }
}
