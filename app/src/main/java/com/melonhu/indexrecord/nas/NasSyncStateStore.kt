package com.melonhu.indexrecord.nas

import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.google.gson.stream.JsonWriter
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.logic.export.ExportRecord
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap

internal data class NasSyncCursorState(
    val version: Int = CURRENT_VERSION,
    val lastSyncAt: Long = 0L,
    val lastAckedCaptureTime: Long = 0L,
    val ackedRecords: Map<String, Long> = emptyMap(),
    val ackedSnapshotKeys: Set<String> = emptySet(),
    val ackedRecordSignatures: Map<String, String> = emptyMap()
) {
    fun isRecordAcked(platform: String, platformId: String): Boolean =
        ackedRecords.containsKey(recordKey(platform, platformId))

    fun syncedAt(platform: String, platformId: String): Long =
        ackedRecords[recordKey(platform, platformId)] ?: 0L

    fun signatureOf(platform: String, platformId: String): String? =
        ackedRecordSignatures[recordKey(platform, platformId)]

    /**
     * Determines whether [record] is already confirmed synced on NAS with identical content & captureTime.
     * - If a v2 signature is recorded, requires exact signature equality (catches edits even when captureTime <= syncedAt).
     * - If only a legacy v1 timestamp exists, falls back to `captureTime <= syncedMark` to avoid re-pushing 75k legacy rows.
     */
    fun isRecordSynced(record: UniversalRecord): Boolean {
        val key = recordKey(record.platform, record.platformId)
        val syncedMark = ackedRecords[key] ?: return false
        if (syncedMark <= 0L) return false
        val expectedSig = ackedRecordSignatures[key]
        if (expectedSig != null) {
            return expectedSig == computeRecordSignature(record)
        }
        return record.captureTime <= syncedMark
    }

    fun needsSync(record: UniversalRecord): Boolean = !isRecordSynced(record)

    companion object {
        const val LEGACY_VERSION = 1
        const val CURRENT_VERSION = 2

        private const val FNV_OFFSET_BASIS = -3750763034362895579L // 0xcbf29ce484222325
        private const val FNV_PRIME = 1099511628211L               // 0x100000001b3

        fun recordKey(platform: String, platformId: String): String = "$platform:$platformId"

        fun computeRecordSignature(record: UniversalRecord): String = computeFieldsSignature(
            platform = record.platform,
            platformId = record.platformId,
            recordType = record.recordType,
            sourceApp = record.sourceApp,
            title = record.title,
            content = record.content,
            authorId = record.authorId,
            authorName = record.authorName,
            authorAvatar = record.authorAvatar,
            sourceUrl = record.sourceUrl,
            parentId = record.parentId,
            publishTime = record.publishTime,
            captureTime = record.captureTime,
            extraMetadata = record.extraMetadata,
            contentFormat = record.contentFormat
        )

        fun computeExportRecordSignature(record: ExportRecord): String = computeFieldsSignature(
            platform = record.platform,
            platformId = record.platformId,
            recordType = record.recordType,
            sourceApp = record.sourceApp,
            title = record.title,
            content = record.content,
            authorId = record.authorId,
            authorName = record.authorName,
            authorAvatar = record.authorAvatar,
            sourceUrl = record.sourceUrl,
            parentId = record.parentId,
            publishTime = record.publishTime,
            captureTime = record.captureTime,
            extraMetadata = record.extraMetadata,
            contentFormat = record.contentFormat
        )

        private fun computeFieldsSignature(
            platform: String,
            platformId: String,
            recordType: String,
            sourceApp: String?,
            title: String,
            content: String,
            authorId: String,
            authorName: String,
            authorAvatar: String,
            sourceUrl: String,
            parentId: String,
            publishTime: Long,
            captureTime: Long,
            extraMetadata: String,
            contentFormat: String
        ): String {
            var h = FNV_OFFSET_BASIS
            h = hashField(h, platform)
            h = hashField(h, platformId)
            h = hashField(h, recordType)
            h = hashField(h, sourceApp.orEmpty())
            h = hashField(h, title)
            h = hashField(h, content)
            h = hashField(h, authorId)
            h = hashField(h, authorName)
            h = hashField(h, authorAvatar)
            h = hashField(h, sourceUrl)
            h = hashField(h, parentId)
            h = hashLong(h, publishTime)
            h = hashLong(h, captureTime)
            h = hashField(h, extraMetadata)
            h = hashField(h, contentFormat)
            return "$captureTime:${java.lang.Long.toUnsignedString(h, 16)}"
        }

        private fun hashField(seed: Long, value: String): Long {
            var h = seed
            for (i in 0 until value.length) {
                val c = value[i].code
                h = (h xor (c and 0xFF).toLong()) * FNV_PRIME
                h = (h xor ((c ushr 8) and 0xFF).toLong()) * FNV_PRIME
            }
            h = (h xor 0xFFL) * FNV_PRIME
            return h
        }

        private fun hashLong(seed: Long, value: Long): Long {
            var h = seed
            for (shift in 0 until 64 step 8) {
                h = (h xor ((value ushr shift) and 0xFFL)) * FNV_PRIME
            }
            h = (h xor 0xFFL) * FNV_PRIME
            return h
        }
    }
}

/**
 * Independent sync cursor & two-phase ACK ledger (`nas_sync_cursor.json`).
 * Completely separate from upstream AutoBackup cursor and requires zero ObjectBox schema changes.
 *
 * Crash & corruption safety:
 * - Streaming JsonReader / JsonWriter avoids building large Gson DOM trees (~10MB ledger).
 * - Rotates last known-good file to `nas_sync_cursor.json.bak` on every atomic persist.
 * - On parse error, copies the broken file to `nas_sync_cursor.json.corrupt` (never silently wipes it),
 *   automatically restores from `.bak` if healthy, or enters in-memory protection mode (`corruptProtected`)
 *   so disk data is never overwritten with an empty ledger.
 */
internal class NasSyncStateStore(private val file: File, internal val outbox: NasOutbox? = null) {
    private val lock = Any()
    private val backupFile: File = File(file.parentFile, "${file.name}.bak")
    private val replacing = File(file.parentFile, "${file.name}.replacing")
    private var cached: NasSyncCursorState? = null
    private var dirty: Boolean = false

    @Volatile
    internal var corruptProtected: Boolean = false
        private set

    @Volatile
    internal var recoveredFromBackup: Boolean = false
        private set

    fun isLoaded(): Boolean = synchronized(lock) { cached != null }

    fun peekCached(): NasSyncCursorState? = synchronized(lock) { cached }
    internal fun hasCheckpointFile() = file.isFile

    fun load(): NasSyncCursorState = synchronized(lock) {
        cached?.let { return it }
        if (replacing.exists()) {
            corruptProtected = true
            return NasSyncCursorState().also { cached = it }
        }
        val base = readCheckpoint()
        if (outbox?.exists == true && !corruptProtected) {
            if (recoveredFromBackup || (!file.isFile && outbox.hasCheckpoint())) outbox.markForReconciliation()
            val replayed = outbox.replayUnpublished(base)
            dirty = replayed !== base
            cached = replayed
            return replayed
        }
        cached = base
        base
    }

    private fun readCheckpoint(): NasSyncCursorState {
        if (!file.isFile) {
            if (backupFile.isFile) {
                val fromBak = runCatching { parseFileStreaming(backupFile) }.getOrNull()
                if (fromBak != null) {
                    recoveredFromBackup = true
                    corruptProtected = false
                    runCatching { writeAtomicallyWithoutRotatingBackup(fromBak) }
                    return fromBak
                }
            }
            return NasSyncCursorState()
        }

        val parsed = runCatching { parseFileStreaming(file) }.getOrNull()
        if (parsed != null) {
            corruptProtected = false
            return parsed
        }

        // Primary file is corrupt: preserve forensic copy, never silently overwrite with empty state.
        preserveCorruptBackup()
        val recovered = if (backupFile.isFile) {
            runCatching { parseFileStreaming(backupFile) }.getOrNull()
        } else {
            null
        }
        if (recovered != null) {
            recoveredFromBackup = true
            corruptProtected = false
            runCatching { writeAtomicallyWithoutRotatingBackup(recovered) }
            return recovered
        }

        corruptProtected = true
        return NasSyncCursorState()
    }

    // Live synchronization owns a concurrent ACK index. Avoid cloning every 100k-key
    // map for a 75-row sub-batch. Standalone JSON stores retain snapshot semantics.
    private fun <V> ackMap(current: Map<String, V>): MutableMap<String, V> = when {
        outbox == null -> LinkedHashMap(current)
        current is ConcurrentHashMap -> current
        else -> ConcurrentHashMap(current)
    }

    private fun ackSet(current: Set<String>): MutableSet<String> = when {
        outbox == null -> LinkedHashSet(current)
        current is ConcurrentHashMap.KeySetView<String, *> -> current
        else -> ConcurrentHashMap.newKeySet<String>().apply { addAll(current) }
    }

    fun recordAcked(
        ackedRecordKeys: Collection<String>,
        ackedSnapshotKeys: Collection<String>,
        maxCaptureTime: Long,
        nowMillis: Long = System.currentTimeMillis(),
        persistNow: Boolean = true,
        recordCaptureTimes: Map<String, Long> = emptyMap(),
        recordSignatures: Map<String, String> = emptyMap()
    ): NasSyncCursorState = synchronized(lock) {
        val current = load()
        if (!corruptProtected) outbox?.journal(
            ackedRecordKeys, ackedSnapshotKeys, recordCaptureTimes, recordSignatures, nowMillis
        )
        // Snapshot-only batches should not duplicate all 75k+ record entries and vice versa.
        val nextRecords = if (ackedRecordKeys.isEmpty()) current.ackedRecords else
            ackMap(current.ackedRecords).apply {
                for (k in ackedRecordKeys) put(k, recordCaptureTimes[k]?.takeIf { it > 0L } ?: nowMillis)
            }
        val nextSignatures = if (ackedRecordKeys.isEmpty()) current.ackedRecordSignatures else
            ackMap(current.ackedRecordSignatures).apply {
                for (k in ackedRecordKeys) {
                    val sig = recordSignatures[k]
                    if (sig != null) put(k, sig) else remove(k)
                }
            }
        val nextSnaps = if (ackedSnapshotKeys.isEmpty()) current.ackedSnapshotKeys else
            ackSet(current.ackedSnapshotKeys).apply { addAll(ackedSnapshotKeys) }
        val next = current.copy(
            version = NasSyncCursorState.CURRENT_VERSION,
            lastSyncAt = nowMillis,
            lastAckedCaptureTime = maxOf(current.lastAckedCaptureTime, maxCaptureTime),
            ackedRecords = nextRecords,
            ackedSnapshotKeys = nextSnaps,
            ackedRecordSignatures = nextSignatures
        )
        cached = next
        dirty = true
        if (persistNow) {
            saveLocked(next)
            if (!corruptProtected) outbox?.committedCheckpoint()
            dirty = false
        }
        return next
    }

    fun flush() = synchronized(lock) {
        val current = cached ?: return
        if (!dirty) return
        saveLocked(current)
        if (!corruptProtected) outbox?.committedCheckpoint()
        dirty = false
    }

    fun removeRecordKeys(keys: Collection<String>): NasSyncCursorState =
        removeKeys(recordKeys = keys, snapshotKeys = emptyList())

    fun removeKeys(
        recordKeys: Collection<String>,
        snapshotKeys: Collection<String>
    ): NasSyncCursorState = synchronized(lock) {
        val current = load()
        if (recordKeys.isEmpty() && snapshotKeys.isEmpty()) return current
        val nextRecords = LinkedHashMap(current.ackedRecords)
        val nextSignatures = LinkedHashMap(current.ackedRecordSignatures)
        var changed = false
        for (k in recordKeys) {
            if (nextRecords.remove(k) != null) changed = true
            if (nextSignatures.remove(k) != null) changed = true
        }
        val nextSnaps = LinkedHashSet(current.ackedSnapshotKeys)
        for (sk in snapshotKeys) {
            if (nextSnaps.remove(sk)) changed = true
        }
        if (!changed) return current
        val next = current.copy(
            version = NasSyncCursorState.CURRENT_VERSION,
            ackedRecords = nextRecords,
            ackedSnapshotKeys = nextSnaps,
            ackedRecordSignatures = nextSignatures
        )
        cached = next
        saveLocked(next)
        if (!corruptProtected) outbox?.committedCheckpoint()
        dirty = false
        return next
    }

    /**
     * The caller holds the synchronization gate and has validated the new archive.
     * Mark the transition first: if interrupted, neither an old backup nor a stale
     * ACK journal may silently authorize operations against the newly bound NAS.
     */
    fun replaceVerified(state: NasSyncCursorState) = synchronized(lock) {
        file.parentFile?.mkdirs()
        if (corruptProtected && file.isFile) preserveCorruptBackup()
        val tmp = File(file.parentFile, "${file.name}.verified.tmp")
        writeJsonToFile(tmp, state)
        replacing.outputStream().use { it.write(1); it.fd.sync() }
        corruptProtected = true
        cached = null
        dirty = false
        Files.deleteIfExists(backupFile.toPath())
        outbox?.reset()
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        outbox?.committedCheckpoint()
        Files.delete(replacing.toPath())
        cached = state
        recoveredFromBackup = false
        corruptProtected = false
    }

    fun clear() = synchronized(lock) {
        if (outbox != null) return@synchronized replaceVerified(NasSyncCursorState())
        cached = NasSyncCursorState()
        dirty = false
        corruptProtected = false
        recoveredFromBackup = false
        if (file.exists()) file.delete()
        if (backupFile.exists()) backupFile.delete()
    }

    private fun parseFileStreaming(target: File): NasSyncCursorState {
        var version: Int? = null
        var lastSyncAt = 0L
        var lastAckedCaptureTime = 0L
        // Build the live index once while parsing. Standalone stores still get
        // ordered snapshots via ackMap/ackSet.
        val ackedRecords = ackMap(emptyMap<String, Long>())
        val ackedRecordSignatures = ackMap(emptyMap<String, String>())
        val ackedSnaps = ackSet(emptySet())

        BufferedReader(InputStreamReader(FileInputStream(target), Charsets.UTF_8), 32 * 1024).use { br ->
            JsonReader(br).use { reader ->
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "version" -> version = reader.nextInt()
                        "lastSyncAt" -> lastSyncAt = reader.nextLong()
                        "lastAckedCaptureTime" -> lastAckedCaptureTime = reader.nextLong()
                        "ackedRecords" -> {
                            if (reader.peek() == JsonToken.NULL) {
                                reader.nextNull()
                            } else {
                                reader.beginObject()
                                while (reader.hasNext()) {
                                    val k = reader.nextName()
                                    if (reader.peek() == JsonToken.NUMBER || reader.peek() == JsonToken.STRING) {
                                        ackedRecords[k] = reader.nextLong()
                                    } else {
                                        reader.skipValue()
                                    }
                                }
                                reader.endObject()
                            }
                        }
                        "ackedRecordSignatures" -> {
                            if (reader.peek() == JsonToken.NULL) {
                                reader.nextNull()
                            } else {
                                reader.beginObject()
                                while (reader.hasNext()) {
                                    val k = reader.nextName()
                                    if (reader.peek() == JsonToken.STRING) {
                                        ackedRecordSignatures[k] = reader.nextString()
                                    } else {
                                        reader.skipValue()
                                    }
                                }
                                reader.endObject()
                            }
                        }
                        "ackedSnapshotKeys" -> {
                            if (reader.peek() == JsonToken.NULL) {
                                reader.nextNull()
                            } else {
                                reader.beginArray()
                                while (reader.hasNext()) {
                                    if (reader.peek() == JsonToken.STRING) {
                                        ackedSnaps.add(reader.nextString())
                                    } else {
                                        reader.skipValue()
                                    }
                                }
                                reader.endArray()
                            }
                        }
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
                if (reader.peek() != JsonToken.END_DOCUMENT) {
                    throw IllegalStateException("Trailing garbage in cursor JSON")
                }
            }
        }

        val resolvedVersion = version
        if (resolvedVersion != NasSyncCursorState.LEGACY_VERSION &&
            resolvedVersion != NasSyncCursorState.CURRENT_VERSION
        ) {
            throw IllegalStateException("Unsupported cursor version: $resolvedVersion")
        }

        return NasSyncCursorState(
            version = NasSyncCursorState.CURRENT_VERSION,
            lastSyncAt = lastSyncAt,
            lastAckedCaptureTime = lastAckedCaptureTime,
            ackedRecords = ackedRecords,
            ackedSnapshotKeys = ackedSnaps,
            ackedRecordSignatures = ackedRecordSignatures
        )
    }

    private fun preserveCorruptBackup() {
        if (!file.isFile) return
        val baseCorrupt = File(file.parentFile, "${file.name}.corrupt")
        val dest = if (!baseCorrupt.exists()) {
            baseCorrupt
        } else {
            File(file.parentFile, "${file.name}.corrupt.${System.currentTimeMillis()}")
        }
        runCatching { file.copyTo(dest, overwrite = false) }
    }

    private fun saveLocked(state: NasSyncCursorState) {
        if (corruptProtected) {
            // Disk cursor was corrupted and no healthy .bak existed; keep in-memory ledger without clobbering disk.
            cached = state
            return
        }
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        writeJsonToFile(tmp, state)

        // Rotate existing good file to .bak via O(1) rename before moving .tmp into place.
        if (file.isFile && file.length() > 0L) {
            if (backupFile.exists()) {
                backupFile.delete()
            }
            if (!file.renameTo(backupFile)) {
                runCatching { file.copyTo(backupFile, overwrite = true) }
            }
        }
        replaceTargetWithTemp(tmp, file)
        cached = state
    }

    private fun writeAtomicallyWithoutRotatingBackup(state: NasSyncCursorState) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        writeJsonToFile(tmp, state)
        replaceTargetWithTemp(tmp, file)
    }

    private fun writeJsonToFile(dest: File, state: NasSyncCursorState) {
        dest.outputStream().use { fos ->
            JsonWriter(BufferedWriter(OutputStreamWriter(fos, Charsets.UTF_8), 32 * 1024)).use { writer ->
                writer.beginObject()
                writer.name("version").value(NasSyncCursorState.CURRENT_VERSION)
                writer.name("lastSyncAt").value(state.lastSyncAt)
                writer.name("lastAckedCaptureTime").value(state.lastAckedCaptureTime)
                writer.name("ackedRecords").beginObject()
                for ((k, v) in state.ackedRecords) {
                    writer.name(k).value(v)
                }
                writer.endObject()
                if (state.ackedRecordSignatures.isNotEmpty()) {
                    writer.name("ackedRecordSignatures").beginObject()
                    for ((k, v) in state.ackedRecordSignatures) {
                        writer.name(k).value(v)
                    }
                    writer.endObject()
                }
                writer.name("ackedSnapshotKeys").beginArray()
                for (k in state.ackedSnapshotKeys) {
                    writer.value(k)
                }
                writer.endArray()
                writer.endObject()
                writer.flush()
                fos.fd.sync()
            }
        }
    }

    private fun replaceTargetWithTemp(tmp: File, target: File) {
        if (!tmp.renameTo(target)) {
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        }
    }
}
