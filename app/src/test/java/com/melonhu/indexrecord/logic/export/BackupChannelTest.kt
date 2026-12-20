package com.melonhu.indexrecord.logic.export

import com.google.gson.JsonParser
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BackupChannelTest {
    @get:Rule val temp = TemporaryFolder()
    private val data = FakeExportSource()
    private var time = 1700000000000L
    private fun capture(id: Long) {
        time += 60_000
        val record = testRecord(id = id, platformId = "zhihu_answer_$id", captureTime = time)
        data.records.add(record)
        data.snapshots.add(ExportSnapshot(id, "s$id", record.platform, record.platformId, time, false, BackupArchiveFormat.encodeRecord(record)))
    }

    private fun runBackup(auto: Boolean, target: String = "A", fail: Boolean = false): Pair<ArchiveExportResult, File> {
        val zip = temp.newFile()
        val channel = BackupChannel(temp.root, auto)
        val result = channel.deliver(target, { base ->
            IncrementalArchiveWriter(data).write(zip.outputStream(), base, false, "test", 1, time + 5000)
        }, { if (fail) throw IOException("Write refused") })
        return result to zip
    }

    @Test fun manualExportDoesNotAdvanceAutomaticBackups() {
        capture(1)
        val first = runBackup(true).first
        capture(2)
        assertEquals(2, runBackup(false).first.recordsWritten)
        assertEquals(first.cursor.lastExportAt, BackupChannel(temp.root, true).lastSuccess("A"))
        capture(3)
        val (next, zip) = runBackup(true)
        assertTrue(next.incremental)
        assertEquals(2, next.recordsWritten)
        assertEquals(2, next.snapshotsWritten)
        ZipFile(zip).use { archive ->
            fun read(name: String) = archive.getInputStream(archive.getEntry(name)).bufferedReader().readLines()
                .map { JsonParser.parseString(it).asJsonObject }
            assertEquals(listOf(2, 3), read("records.jsonl").map { it["id"].asInt })
            assertEquals(listOf("s2", "s3"), read("snapshots.jsonl").map { it["key"].asString })
            val manifest = read("manifest.json").single()
            assertEquals(1, manifest["version"].asInt)
            assertEquals(first.cursor.archiveId, manifest["previousArchiveId"].asString)
            assertEquals(next.cursor.archiveId, manifest["archiveId"].asString)
        }
        assertEquals(1, runBackup(false).first.recordsWritten)
    }

    @Test fun noCursorAdvanceOnCancelledOrFailedPublication() {
        capture(1)
        val first = runBackup(true).first
        capture(2)
        assertThrows(IOException::class.java) { runBackup(true, fail = true) }
        assertEquals(first.cursor.lastExportAt, BackupChannel(temp.root, true).lastSuccess("A"))
        assertEquals(1, runBackup(true).first.recordsWritten)
        assertThrows(java.util.concurrent.CancellationException::class.java) {
            BackupChannel(temp.root, false).deliver("A", { throw java.util.concurrent.CancellationException() }, {})
        }
        assertEquals(0L, BackupChannel(temp.root, false).lastSuccess("A"))
    }

    @Test fun legacyCursorAndDifferentFolderAlwaysGetFreshBaselines() {
        val old = File(temp.root, "backup-cursor.json")
        BackupCursorStore(old).save(BackupCursor(lastExportAt = time, recordMark = 9))
        capture(1)
        assertFalse(runBackup(true).first.incremental)
        assertFalse(runBackup(false).first.incremental)
        capture(2)
        assertEquals(2, runBackup(false, "B").first.recordsWritten)
        assertFalse(runBackup(true, "B").first.incremental)
        assertTrue(old.isFile)
        File(temp.root, "auto.json").writeText("""{"version":1,"lastExportAt":"bad"}""")
        assertFalse(runBackup(true, "B").first.incremental)
    }

    @Test fun onlyUseKnownStableFolderIdentities() {
        val authority = "com.android.externalstorage.documents"
        val scope = BackupChannel.manualDestination(authority, "primary:folder/a.zip")
        assertEquals(scope, BackupChannel.manualDestination(authority, "primary:folder/b.zip"))
        assertNotEquals(scope, BackupChannel.manualDestination(authority, "primary:folder2/a.zip"))
        assertNotEquals(BackupChannel.manualDestination("other", "1"), BackupChannel.manualDestination("other", "1"))
        val receiver = "com.pixelbrook.indexrecord.drop.documents"
        val prefix = "ir:" + "1".repeat(32)
        assertEquals(prefix, BackupChannel.manualDestination(receiver, prefix + ":" + "2".repeat(32)))
    }
}
