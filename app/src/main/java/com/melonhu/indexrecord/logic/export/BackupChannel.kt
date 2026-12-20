package com.melonhu.indexrecord.logic.export

import java.io.File
import java.util.UUID

/** A delta belongs to one confirmed destination. Never reuse the old shared backup-cursor.json. */
internal class BackupChannel(root: File, private val automatic: Boolean) {
    private val progress = BackupCursorStore(File(root, if (automatic) "auto.json" else "manual.json"))

    fun lastSuccess(destination: String): Long = base(destination)?.lastExportAt ?: 0L

    private fun base(destination: String): BackupCursor? =
        progress.load()?.takeIf { it.destination == destination && it.archiveId.isNotEmpty() }

    /**
     * The publishing callback must finish closing the destination before returning.
     * An interrupted or failed delivery leaves the previous cursor intact.
     */
    fun deliver(
        destination: String,
        build: (BackupCursor?) -> ArchiveExportResult,
        publish: (ArchiveExportResult) -> Unit
    ): ArchiveExportResult = synchronized(if (automatic) autoLock else manualLock) {
        val result = build(base(destination))
        publish(result)
        progress.save(result.cursor.copy(destination = destination))
        result
    }

    companion object {
        private val manualLock = Any()
        private val autoLock = Any()

        // A provider-specific opaque ID cannot be interpreted as a folder path.
        // Use a full baseline when the parent or receiving account isn't known.
        fun manualDestination(authority: String?, documentId: String?): String {
            val doc = documentId.orEmpty()
            return when {
                authority == "com.android.externalstorage.documents" && ':' in doc -> {
                    val path = doc.substringAfter(':')
                    authority + ":" + doc.substringBefore(':') + ":" + path.substringBeforeLast('/', "")
                }
                authority == "com.pixelbrook.indexrecord.drop.documents" &&
                    doc.matches(Regex("ir:[a-f0-9]{32}:[a-f0-9]{32}")) -> doc.substringBeforeLast(':')
                else -> UUID.randomUUID().toString()
            }
        }
    }
}
