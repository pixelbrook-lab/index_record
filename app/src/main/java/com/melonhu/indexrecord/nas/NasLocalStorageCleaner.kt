package com.melonhu.indexrecord.nas

import android.content.Context
import com.melonhu.indexrecord.search.SearchRuntime
import com.melonhu.indexrecord.settings.ImageAutoIndexMode
import com.melonhu.indexrecord.settings.RecordSettings
import com.melonhu.indexrecord.settings.SemanticAutoIndexMode
import java.io.File
import java.util.Locale

internal data class NasLocalStorageBreakdown(
    val imageCacheBytes: Long = 0L,
    val localModelsBytes: Long = 0L,
    val localVectorBytes: Long = 0L,
    val localFtsBytes: Long = 0L,
    val objectBoxBytes: Long = 0L,
    val mediaRelayStagingBytes: Long = 0L
) {
    /** Recommended reclaimable size without removing offline FTS text search fallback, pending relay images, or records. */
    val recommendedReclaimableBytes: Long
        get() = imageCacheBytes + localModelsBytes + localVectorBytes

    val totalReclaimableBytes: Long
        get() = imageCacheBytes + localModelsBytes + localVectorBytes + localFtsBytes + mediaRelayStagingBytes
}

internal data class NasLocalCleanOptions(
    val cleanImageCache: Boolean = true,
    val cleanLocalModels: Boolean = true,
    val cleanLocalVector: Boolean = true,
    val cleanLocalFts: Boolean = false,
    val disableLocalAutoIndex: Boolean = true,
    val cleanMediaRelayStaging: Boolean = false
) {
    val hasAnySelection: Boolean
        get() = cleanImageCache || cleanLocalModels || cleanLocalVector || cleanLocalFts || cleanMediaRelayStaging
}

internal data class NasLocalCleanOutcome(
    val reclaimedBytes: Long,
    val actions: List<String>,
    val after: NasLocalStorageBreakdown
)

/**
 * Safely scans and reclaims redundant on-device search caches/models/derived indexes
 * while strictly guaranteeing:
 * 1. `files/objectbox` and `nas_sync_cursor.json*` are never touched.
 * 2. Each selected category executes strictly isolated, synchronized runtime cleanup
 *    (no concurrent unlink of open SQLite WAL handles, no cross-wiping unselected stores).
 * 3. `cacheDir/nas_media_relay` is measured separately and never silently wiped when clearing image search cache.
 */
internal object NasLocalStorageCleaner {
    private const val DIR_IMAGE_CACHE = "search_image_cache"
    private const val DIR_MODELS = "models"
    private const val DIR_OBJECTBOX = "objectbox"
    private const val FILE_VECTOR_INDEX = "record_vectors.usearch"
    private const val FILE_FTS_DB = "search_index.db"
    private val PROTECTED_NAMES = setOf(
        "objectbox",
        "nas_sync_cursor.json",
        "nas_sync_cursor.json.tmp",
        "nas_sync_cursor.json.bak",
        "nas_sync_cursor.json.corrupt"
    )

    fun scan(context: Context): NasLocalStorageBreakdown =
        scanDirectories(cacheDir = context.cacheDir, filesDir = context.filesDir)

    internal fun scanDirectories(cacheDir: File, filesDir: File): NasLocalStorageBreakdown {
        val imageCacheDir = File(cacheDir, DIR_IMAGE_CACHE)
        val mediaRelayDir = File(cacheDir, NasMediaRelayManager.STAGING_DIR_NAME)
        val modelsDir = File(filesDir, DIR_MODELS)
        val vectorFile = File(filesDir, FILE_VECTOR_INDEX)
        val vectorTmpFile = File(filesDir, "$FILE_VECTOR_INDEX.tmp")
        val ftsFiles = listOf(
            File(filesDir, FILE_FTS_DB),
            File(filesDir, "$FILE_FTS_DB-wal"),
            File(filesDir, "$FILE_FTS_DB-shm")
        )
        val objectBoxDir = File(filesDir, DIR_OBJECTBOX)

        val vectorBytes = (if (vectorFile.isFile) vectorFile.length().coerceAtLeast(0L) else 0L) +
            (if (vectorTmpFile.isFile) vectorTmpFile.length().coerceAtLeast(0L) else 0L)

        return NasLocalStorageBreakdown(
            imageCacheBytes = directoryBytes(imageCacheDir),
            localModelsBytes = directoryBytes(modelsDir),
            localVectorBytes = vectorBytes,
            localFtsBytes = ftsFiles.sumOf { if (it.isFile) it.length().coerceAtLeast(0L) else 0L },
            objectBoxBytes = directoryBytes(objectBoxDir),
            mediaRelayStagingBytes = directoryBytes(mediaRelayDir)
        )
    }

    suspend fun clean(context: Context, options: NasLocalCleanOptions): NasLocalCleanOutcome {
        return cleanDirectoriesSuspend(
            cacheDir = context.cacheDir,
            filesDir = context.filesDir,
            options = options,
            onClearImageCacheRuntime = { runCatching { SearchRuntime.clearImageCacheSync() } },
            onClearMediaRelayRuntime = { runCatching { NasMediaRelayManager.clearStagingAndResetSync() } },
            onDeleteModelsRuntime = { runCatching { SearchRuntime.deleteDownloadedModelSync() } },
            onClearVectorIndexRuntime = { runCatching { SearchRuntime.clearVectorIndexSync() } },
            onClearFtsIndexRuntime = {
                runCatching { SearchRuntime.clearFtsIndexSync(keepPaused = options.disableLocalAutoIndex) }
            },
            onDisableLocalAutoIndex = {
                runCatching { SearchRuntime.pauseIndexing() }
                runCatching { RecordSettings.setImageAutoIndexMode(ImageAutoIndexMode.OFF) }
                runCatching { RecordSettings.setSemanticAutoIndexMode(SemanticAutoIndexMode.OFF) }
            }
        )
    }

    internal fun cleanDirectories(
        cacheDir: File,
        filesDir: File,
        options: NasLocalCleanOptions,
        onClearImageCacheRuntime: () -> Unit = {},
        onClearMediaRelayRuntime: () -> Unit = {},
        onDeleteModelsRuntime: () -> Unit = {},
        onClearVectorIndexRuntime: () -> Unit = {},
        onClearFtsIndexRuntime: () -> Unit = {},
        onDisableLocalAutoIndex: () -> Unit = {}
    ): NasLocalCleanOutcome {
        val before = scanDirectories(cacheDir, filesDir)
        val actions = ArrayList<String>()

        if (options.disableLocalAutoIndex && options.hasAnySelection) {
            onDisableLocalAutoIndex()
        }

        if (options.cleanImageCache) {
            onClearImageCacheRuntime()
            deleteChildrenSafely(File(cacheDir, DIR_IMAGE_CACHE), allowedRoot = cacheDir)
            if (before.imageCacheBytes > 0L) actions.add("图缓存")
        }

        if (options.cleanMediaRelayStaging) {
            onClearMediaRelayRuntime()
            deleteChildrenSafely(File(cacheDir, NasMediaRelayManager.STAGING_DIR_NAME), allowedRoot = cacheDir)
            if (before.mediaRelayStagingBytes > 0L) actions.add("直传暂存")
        }

        if (options.cleanLocalModels) {
            onDeleteModelsRuntime()
            deleteChildrenSafely(File(filesDir, DIR_MODELS), allowedRoot = filesDir)
            if (before.localModelsBytes > 0L) actions.add("端侧模型")
        }

        if (options.cleanLocalVector) {
            onClearVectorIndexRuntime()
            deleteFileSafely(File(filesDir, FILE_VECTOR_INDEX), allowedRoot = filesDir)
            deleteFileSafely(File(filesDir, "$FILE_VECTOR_INDEX.tmp"), allowedRoot = filesDir)
            if (before.localVectorBytes > 0L) actions.add("本地向量索引")
        }

        if (options.cleanLocalFts) {
            onClearFtsIndexRuntime()
            deleteFileSafely(File(filesDir, FILE_FTS_DB), allowedRoot = filesDir)
            deleteFileSafely(File(filesDir, "$FILE_FTS_DB-wal"), allowedRoot = filesDir)
            deleteFileSafely(File(filesDir, "$FILE_FTS_DB-shm"), allowedRoot = filesDir)
            if (before.localFtsBytes > 0L) actions.add("本地文本索引")
        }

        val after = scanDirectories(cacheDir, filesDir)
        val reclaimed = (before.totalReclaimableBytes - after.totalReclaimableBytes).coerceAtLeast(0L)
        return NasLocalCleanOutcome(
            reclaimedBytes = reclaimed,
            actions = actions,
            after = after
        )
    }

    internal suspend fun cleanDirectoriesSuspend(
        cacheDir: File,
        filesDir: File,
        options: NasLocalCleanOptions,
        onClearImageCacheRuntime: suspend () -> Unit = {},
        onClearMediaRelayRuntime: suspend () -> Unit = {},
        onDeleteModelsRuntime: suspend () -> Unit = {},
        onClearVectorIndexRuntime: suspend () -> Unit = {},
        onClearFtsIndexRuntime: suspend () -> Unit = {},
        onDisableLocalAutoIndex: suspend () -> Unit = {}
    ): NasLocalCleanOutcome {
        val before = scanDirectories(cacheDir, filesDir)
        val actions = ArrayList<String>()

        if (options.disableLocalAutoIndex && options.hasAnySelection) {
            onDisableLocalAutoIndex()
        }

        if (options.cleanImageCache) {
            onClearImageCacheRuntime()
            deleteChildrenSafely(File(cacheDir, DIR_IMAGE_CACHE), allowedRoot = cacheDir)
            if (before.imageCacheBytes > 0L) actions.add("图缓存")
        }

        if (options.cleanMediaRelayStaging) {
            onClearMediaRelayRuntime()
            deleteChildrenSafely(File(cacheDir, NasMediaRelayManager.STAGING_DIR_NAME), allowedRoot = cacheDir)
            if (before.mediaRelayStagingBytes > 0L) actions.add("直传暂存")
        }

        if (options.cleanLocalModels) {
            onDeleteModelsRuntime()
            deleteChildrenSafely(File(filesDir, DIR_MODELS), allowedRoot = filesDir)
            if (before.localModelsBytes > 0L) actions.add("端侧模型")
        }

        if (options.cleanLocalVector) {
            onClearVectorIndexRuntime()
            deleteFileSafely(File(filesDir, FILE_VECTOR_INDEX), allowedRoot = filesDir)
            deleteFileSafely(File(filesDir, "$FILE_VECTOR_INDEX.tmp"), allowedRoot = filesDir)
            if (before.localVectorBytes > 0L) actions.add("本地向量索引")
        }

        if (options.cleanLocalFts) {
            onClearFtsIndexRuntime()
            deleteFileSafely(File(filesDir, FILE_FTS_DB), allowedRoot = filesDir)
            deleteFileSafely(File(filesDir, "$FILE_FTS_DB-wal"), allowedRoot = filesDir)
            deleteFileSafely(File(filesDir, "$FILE_FTS_DB-shm"), allowedRoot = filesDir)
            if (before.localFtsBytes > 0L) actions.add("本地文本索引")
        }

        val after = scanDirectories(cacheDir, filesDir)
        val reclaimed = (before.totalReclaimableBytes - after.totalReclaimableBytes).coerceAtLeast(0L)
        return NasLocalCleanOutcome(
            reclaimedBytes = reclaimed,
            actions = actions,
            after = after
        )
    }

    internal fun formatBytes(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        val kb = 1024.0
        val mb = kb * 1024.0
        val gb = mb * 1024.0
        return when {
            safe < 1024L -> "$safe B"
            safe < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", safe / kb)
            safe < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.1f MB", safe / mb)
            else -> String.format(Locale.US, "%.2f GB", safe / gb)
        }
    }

    private fun directoryBytes(file: File): Long {
        if (!file.exists()) return 0L
        if (file.isFile) return file.length().coerceAtLeast(0L)
        var total = 0L
        val stack = ArrayDeque<File>()
        stack.add(file)
        while (stack.isNotEmpty()) {
            val cur = stack.removeLast()
            val children = cur.listFiles() ?: continue
            for (child in children) {
                if (child.isDirectory) {
                    stack.add(child)
                } else if (child.isFile) {
                    total += child.length().coerceAtLeast(0L)
                }
            }
        }
        return total
    }

    private fun isSafeUnderRoot(target: File, allowedRoot: File): Boolean {
        if (target.name in PROTECTED_NAMES || target.name.startsWith("nas_sync_cursor.json")) return false
        return runCatching {
            val rootPath = allowedRoot.canonicalFile.toPath()
            val targetPath = target.canonicalFile.toPath()
            targetPath != rootPath && targetPath.startsWith(rootPath)
        }.getOrDefault(false)
    }

    private fun deleteFileSafely(target: File, allowedRoot: File) {
        if (!target.exists() || !isSafeUnderRoot(target, allowedRoot)) return
        runCatching { target.delete() }
    }

    private fun deleteChildrenSafely(dir: File, allowedRoot: File) {
        if (!dir.exists() || !dir.isDirectory || !isSafeUnderRoot(dir, allowedRoot)) return
        val children = dir.listFiles() ?: return
        for (child in children) {
            if (!isSafeUnderRoot(child, allowedRoot)) continue
            if (child.isDirectory) {
                deleteChildrenSafely(child, allowedRoot)
            }
            runCatching { child.delete() }
        }
    }
}
