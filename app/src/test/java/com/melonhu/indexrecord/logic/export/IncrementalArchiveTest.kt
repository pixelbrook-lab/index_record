package com.melonhu.indexrecord.logic.export

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipFile

class IncrementalArchiveTest {
    private val baseNow = 1_700_000_000_000L

    private data class Archive(
        val manifest: JsonObject,
        val records: List<JsonObject>,
        val snapshots: List<JsonObject>,
        val rawData: List<JsonObject>
    )

    private fun readArchive(file: File): Archive {
        val entries = linkedMapOf<String, String>()
        ZipFile(file).use { zip ->
            for (entry in zip.entries()) {
                entries[entry.name] = zip.getInputStream(entry).use { String(it.readBytes(), Charsets.UTF_8) }
            }
        }
        fun jsonLines(name: String): List<JsonObject> = entries[name]
            ?.lines()
            ?.filter { it.isNotBlank() }
            ?.map { JsonParser.parseString(it).asJsonObject }
            ?: emptyList()
        return Archive(
            manifest = JsonParser.parseString(entries.getValue(IncrementalArchiveWriter.ENTRY_MANIFEST)).asJsonObject,
            records = jsonLines(IncrementalArchiveWriter.ENTRY_RECORDS),
            snapshots = jsonLines(IncrementalArchiveWriter.ENTRY_SNAPSHOTS),
            rawData = jsonLines(IncrementalArchiveWriter.ENTRY_RAW_DATA)
        )
    }

    private fun archiveFile(): File = File(Files.createTempDirectory("archive").toFile(), "backup.zip")

    private fun source(): FakeExportSource {
        val source = FakeExportSource()
        source.records += testRecord(id = 1, platformId = "a-1", captureTime = baseNow - 60_000)
        source.records += testRecord(id = 2, platformId = "a-2", captureTime = baseNow - 50_000)
        source.snapshots += ExportSnapshot(
            id = 1, key = "k-1", platform = "zhihu", identityId = "a-1",
            captureTime = baseNow - 60_000, legacy = false, recordJson = """{"version":1}"""
        )
        source.rawData += ExportRawData(
            id = 1, url = "https://example.com/1", json = "{}", hostApp = "com.zhihu.android",
            timestamp = baseNow - 60_000, isParsed = true
        )
        return source
    }

    @Test
    fun fullArchiveWritesEveryRow() {
        val file = archiveFile()
        val result = IncrementalArchiveWriter(source()).write(
            outputStream = file.outputStream(),
            base = null,
            includeRawData = true,
            appVersionName = "0.10.0",
            appVersionCode = 10,
            now = baseNow
        )

        val archive = readArchive(file)
        assertEquals(2, result.recordsWritten)
        assertEquals(2, archive.records.size)
        assertEquals(1, archive.snapshots.size)
        assertEquals(1, archive.rawData.size)
        assertFalse(result.incremental)
    }

    @Test
    fun incrementalArchiveOnlyCarriesNewRows() {
        val source = source()
        val file = archiveFile()
        val first = IncrementalArchiveWriter(source).write(
            file.outputStream(), null, false, "0.10.0", 10, baseNow
        )

        source.records += testRecord(id = 3, platformId = "a-3", captureTime = baseNow + 3_598_000)
        val secondFile = archiveFile()
        val second = IncrementalArchiveWriter(source).write(
            secondFile.outputStream(), first.cursor, false, "0.10.0", 10, baseNow + 3_600_000
        )

        val archive = readArchive(secondFile)
        assertEquals(1, second.recordsWritten)
        assertEquals(2, second.recordsSkipped)
        assertEquals(1, archive.records.size)
        assertEquals("a-3", archive.records.single().get("platformId").asString)
        assertTrue(second.incremental)
    }

    @Test
    fun unchangedDatabaseProducesEmptyDelta() {
        val source = source()
        val file = archiveFile()
        val first = IncrementalArchiveWriter(source).write(file.outputStream(), null, false, "0.10.0", 10, baseNow)

        val secondFile = archiveFile()
        val second = IncrementalArchiveWriter(source).write(
            secondFile.outputStream(), first.cursor, false, "0.10.0", 10, baseNow + 3_600_000
        )

        assertEquals(0, second.recordsWritten)
        assertEquals(0, second.snapshotsWritten)
        assertTrue(readArchive(secondFile).records.isEmpty())
    }

    @Test
    fun recapturedExistingRowIsCarriedAgain() {
        val source = source()
        val file = archiveFile()
        val first = IncrementalArchiveWriter(source).write(file.outputStream(), null, false, "0.10.0", 10, baseNow)

        source.records[0] = source.records[0].copy(captureTime = baseNow + 3_599_000, content = "更新后的正文")
        val secondFile = archiveFile()
        val second = IncrementalArchiveWriter(source).write(
            secondFile.outputStream(), first.cursor, false, "0.10.0", 10, baseNow + 3_600_000
        )

        val archive = readArchive(secondFile)
        assertEquals(1, second.recordsWritten)
        assertTrue(archive.records.single().get("content").asString.contains("更新后的正文"))
    }

    @Test
    fun manifestKeepsV1ContractAndAddsModeKey() {
        val file = archiveFile()
        IncrementalArchiveWriter(source()).write(file.outputStream(), null, false, "0.10.0", 10, baseNow)

        val manifest = readArchive(file).manifest
        // 旧版本只会读这四个键，必须逐字保持
        assertEquals("index_record_backup", manifest.get("format").asString)
        assertEquals(1, manifest.get("version").asInt)
        assertEquals("0.10.0", manifest.get("appVersionName").asString)
        assertEquals(2L, manifest.get("recordsCount").asLong)
        assertEquals("full", manifest.get("mode").asString)
    }

    @Test
    fun recordLineMatchesSnapshotDecoderFieldContract() {
        val file = archiveFile()
        IncrementalArchiveWriter(source()).write(file.outputStream(), null, false, "0.10.0", 10, baseNow)

        val expected = setOf(
            "version", "id", "platform", "recordType", "sourceApp", "platformId", "title", "content",
            "authorId", "authorName", "authorAvatar", "sourceUrl", "parentId", "publishTime",
            "captureTime", "extraMetadata", "contentFormat"
        )
        val line = readArchive(file).records.first()
        assertEquals(expected, line.keySet())
        assertEquals(1, line.get("version").asInt)
        assertEquals("markdown", line.get("contentFormat").asString)
    }

    @Test
    fun snapshotLineMatchesBackupDecoderContract() {
        val file = archiveFile()
        IncrementalArchiveWriter(source()).write(file.outputStream(), null, false, "0.10.0", 10, baseNow)

        val snapshot = readArchive(file).snapshots.single()
        assertEquals(
            setOf("version", "key", "platform", "identityId", "captureTime", "legacy", "recordJson"),
            snapshot.keySet()
        )
        assertEquals(1, snapshot.get("version").asInt)
    }

    @Test
    fun rawDataIsOmittedUnlessRequested() {
        val file = archiveFile()
        IncrementalArchiveWriter(source()).write(file.outputStream(), null, false, "0.10.0", 10, baseNow)

        assertTrue(readArchive(file).rawData.isEmpty())
    }

    @Test
    fun cursorPersistsAndClears() {
        val file = File(Files.createTempDirectory("cursor").toFile(), "cursor.json")
        val store = BackupCursorStore(file)
        assertNull(store.load())

        val cursor = BackupCursor(lastExportAt = baseNow, recordMark = 12, snapshotMark = 34, rawMark = 56)
        store.save(cursor)

        val loaded = store.load()!!
        assertEquals(cursor.lastExportAt, loaded.lastExportAt)
        assertEquals(12L, loaded.recordMark)
        assertEquals(34L, loaded.snapshotMark)
        assertEquals(56L, loaded.rawMark)

        store.clear()
        assertNull(store.load())
    }

    @Test
    fun corruptedCursorIsTreatedAsFirstRun() {
        val file = File(Files.createTempDirectory("cursor").toFile(), "cursor.json")
        file.writeText("not-json", Charsets.UTF_8)
        assertNull(BackupCursorStore(file).load())
    }

    @Test
    fun cursorMarksAdvanceToHighestSeenIds() {
        val file = archiveFile()
        val result = IncrementalArchiveWriter(source()).write(file.outputStream(), null, false, "0.10.0", 10, baseNow)
        assertEquals(2L, result.cursor.recordMark)
        assertEquals(1L, result.cursor.snapshotMark)
        assertEquals(baseNow, result.cursor.lastExportAt)
    }

    @Test
    fun archiveReadsAllTablesInsideSingleReadTransaction() {
        val source = source()
        val file = archiveFile()
        val events = mutableListOf<Pair<Int, Int>>()
        IncrementalArchiveWriter(source).write(
            file.outputStream(),
            null,
            true,
            "0.10.0",
            10,
            baseNow
        ) { processed, total ->
            events += processed to total
        }

        assertEquals(1, source.readTxCalls)
        assertFalse(source.sawOutsideTx)
        assertEquals(0, source.readTxDepth)
        assertEquals(0 to 4, events.first())
        assertEquals(4 to 4, events.last())
    }
}
