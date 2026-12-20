package com.melonhu.indexrecord.sync

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets

class RootQueueSyncerTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun `parseMeta supports 4-line format and legacy 2 or 3 line fallbacks`() {
        val full = CaptureQueue.parseMeta(
            "1000_uuid",
            "https://example.com/a\ncom.zhihu.android\napplication/json\n9999\n".toByteArray(StandardCharsets.UTF_8)
        )
        assertEquals("https://example.com/a", full.url)
        assertEquals("com.zhihu.android", full.hostApp)
        assertEquals("application/json", full.contentType)
        assertEquals(9999L, full.timestamp)

        for (text in listOf("u\nh", "u\nh\n", "u\nh\ntype\n", "u\nh\ntype\n0\n", "u\nh\ntype\nbad\n")) {
            val fallback = CaptureQueue.parseMeta("4321_old", text.toByteArray(StandardCharsets.UTF_8))
            assertEquals("u", fallback.url)
            assertEquals("h", fallback.hostApp)
            assertEquals(4321L, fallback.timestamp)
        }

        val crlf = CaptureQueue.parseMeta(
            "5_id",
            "u\r\nh\r\nt\r\n77\r\n".toByteArray(StandardCharsets.UTF_8)
        )
        assertEquals("u", crlf.url)
        assertEquals("h", crlf.hostApp)
        assertEquals("t", crlf.contentType)
        assertEquals(77L, crlf.timestamp)
    }

    @Test fun `parseMeta rejects short and invalid UTF-8 metadata`() {
        assertThrows(IOException::class.java) {
            CaptureQueue.parseMeta("1_bad", "only-one-line\n".toByteArray(StandardCharsets.UTF_8))
        }
        assertThrows(IOException::class.java) {
            CaptureQueue.parseMeta("1_utf8", byteArrayOf(0xFF.toByte(), 0xFE.toByte(), '\n'.code.toByte(), 'h'.code.toByte()))
        }
    }

    @Test fun `tar stream reader handles regular files, ustar prefix, GNU LongLink, and trailing sentinel`() {
        val longPath = "com.github.zly2006.zhplus.lite/cache/index_record_queue/1796146589309_827d3ccd-2ded-4a1f-a3ea-272f5a2a0454.meta"
        val binary = byteArrayOf(0, 1, 2, -1, 10, 13, 0, 42)
        val out = ByteArrayOutputStream()
        out.write(tarEntry("short.bin", binary, '0'))
        out.write(tarEntry("file.meta", "u\nh\n".toByteArray(StandardCharsets.UTF_8), '0', prefix = "pkg/cache/index_record_queue"))
        out.write(tarLongName(longPath))
        out.write(tarEntry(longPath.take(100), "long".toByteArray(StandardCharsets.UTF_8), '0'))
        out.write(tarEntry("ignored_dir/", ByteArray(0), '5'))
        // Two zero blocks + extra padding + sentinel.
        out.write(ByteArray(512 * 4))
        out.write("IR_DONE 0\n".toByteArray(StandardCharsets.UTF_8))

        val reader = TarStreamReader(BufferedInputStream(ByteArrayInputStream(out.toByteArray())))
        val first = reader.nextEntry()!!
        assertEquals("short.bin", first.name)
        assertArrayEquals(binary, first.bytes)

        val second = reader.nextEntry()!!
        assertEquals("pkg/cache/index_record_queue/file.meta", second.name)
        assertEquals("u\nh\n", String(second.bytes, StandardCharsets.UTF_8))

        val third = reader.nextEntry()!!
        assertEquals(longPath, third.name)
        assertEquals("long", String(third.bytes, StandardCharsets.UTF_8))

        assertNull(reader.nextEntry())
        assertEquals("IR_DONE 0", reader.readSentinelLine())
    }

    @Test fun `tar stream reader handles empty archive sentinel`() {
        val out = ByteArrayOutputStream()
        out.write(ByteArray(1024))
        out.write("IR_DONE 1\n".toByteArray(StandardCharsets.UTF_8))
        val reader = TarStreamReader(BufferedInputStream(ByteArrayInputStream(out.toByteArray())))
        assertNull(reader.nextEntry())
        assertEquals("IR_DONE 1", reader.readSentinelLine())
    }

    @Test fun `parseQueuePath validates package, folder, and file suffix`() {
        val allowed = setOf("com.zhihu.android", "com.twitter.android")
        val meta = RootQueueSyncer.parseQueuePath("com.zhihu.android/cache/index_record_queue/123_abc.meta", allowed)
        assertEquals(RootQueueSyncer.ParsedQueuePath("com.zhihu.android", "123_abc", isMeta = true), meta)
        val bin = RootQueueSyncer.parseQueuePath("com.twitter.android/cache/index_record_queue/123_abc.bin", allowed)
        assertEquals(RootQueueSyncer.ParsedQueuePath("com.twitter.android", "123_abc", isMeta = false), bin)

        assertNull(RootQueueSyncer.parseQueuePath("evil.pkg/cache/index_record_queue/1_a.meta", allowed))
        assertNull(RootQueueSyncer.parseQueuePath("com.zhihu.android/cache/index_record_queue/1_a.meta.tmp", allowed))
        assertNull(RootQueueSyncer.parseQueuePath("com.zhihu.android/cache/index_record_queue/.sync.lock", allowed))
        assertNull(RootQueueSyncer.parseQueuePath("com.zhihu.android/other/index_record_queue/1_a.meta", allowed))
        assertNull(RootQueueSyncer.parseQueuePath("com.zhihu.android/cache/index_record_queue/sub/1_a.meta", allowed))
        assertNull(RootQueueSyncer.parseQueuePath("com.zhihu.android/cache/index_record_queue/..meta", allowed))
        assertNull(RootQueueSyncer.parseQueuePath("com.zhihu.android/cache/index_record_queue/.meta", allowed))
    }

    @Test fun `formatLockKey and parseLockedKeys match proc locks format`() {
        assertEquals("fe:4f:1569012", RootQueueSyncer.formatLockKey(65103L, 1569012L))
        val locked = RootQueueSyncer.parseLockedKeys(
            listOf(
                "1: OFDLCK ADVISORY READ -1 fe:4f:178509 2 4",
                "3: POSIX  ADVISORY WRITE 16749 fe:4f:1569012 0 EOF",
                "9: FLOCK  ADVISORY WRITE 1234 fe:4f:999999 0 EOF"
            )
        )
        assertTrue("fe:4f:178509" in locked)
        assertTrue("fe:4f:1569012" in locked)
        assertFalse("fe:4f:999999" in locked)
    }

    @Test fun `consumeTarStream skips unmatched or bad metadata and retains uncommitted entries`() {
        val allowed = setOf("com.zhihu.android")
        val prefix = "com.zhihu.android/cache/index_record_queue"
        val out = ByteArrayOutputStream()
        out.write(tarEntry("$prefix/1_orphan.meta", "u1\ncom.zhihu.android\ntype\n1\n".toByteArray(), '0'))
        out.write(tarEntry("$prefix/2_bad.meta", "bad-only-one-line\n".toByteArray(), '0'))
        out.write(tarEntry("$prefix/2_bad.bin", "{}".toByteArray(), '0'))
        out.write(tarEntry("$prefix/3_ok.meta", "u3\ncom.zhihu.android\napplication/json\n300\n".toByteArray(), '0'))
        out.write(tarEntry("$prefix/3_ok.bin", "{\"ok\":true}".toByteArray(), '0'))
        out.write(ByteArray(1024))
        out.write("IR_DONE 0\n".toByteArray(StandardCharsets.UTF_8))

        val seen = mutableListOf<String>()
        val logs = mutableListOf<String>()
        val (pulled, committed) = RootQueueSyncer.consumeTarStream(
            input = BufferedInputStream(ByteArrayInputStream(out.toByteArray())),
            allowedPackages = allowed,
            logger = { msg, _ -> logs.add(msg) },
            onCommitBatch = { items ->
                items.forEach { seen.add("${it.token}:${it.meta.timestamp}:${String(it.payloadBytes)}") }
                items.map { RootQueueSyncer.QueueEntryRef(it.pkg, it.token) }
            }
        )
        assertEquals(1, pulled)
        assertEquals(listOf("3_ok:300:{\"ok\":true}"), seen)
        assertEquals(listOf(RootQueueSyncer.QueueEntryRef("com.zhihu.android", "3_ok")), committed)
        assertTrue(logs.any { it.contains("2_bad") })
    }

    @Test fun `single session pulls valid pairs, ignores unpublished files, and deletes only committed entries`() {
        org.junit.Assume.assumeTrue("Requires a POSIX shell", File("/bin/sh").canExecute())
        val dataRoot = temporary.newFolder("data_root")
        val zhihuQueue = File(dataRoot, "com.zhihu.android/cache/index_record_queue").apply { mkdirs() }
        val biliQueue = File(dataRoot, "tv.danmaku.bili/cache/index_record_queue").apply { mkdirs() }
        val emptyQueue = File(dataRoot, "com.douban.frodo/cache/index_record_queue").apply { mkdirs() }
        File(emptyQueue, ".sync.lock").createNewFile()

        // Valid pair in zhihu.
        File(zhihuQueue, "100_a.bin").writeText("{\"id\":1}")
        File(zhihuQueue, "100_a.meta").writeText("https://zhihu.com/1\ncom.zhihu.android\napplication/json\n100\n")
        // Corrupt meta pair in zhihu (must be retained).
        File(zhihuQueue, "101_bad.bin").writeText("{\"bad\":true}")
        File(zhihuQueue, "101_bad.meta").writeText("broken\n")
        // Unpublished meta.tmp and orphan bin (must never be consumed or deleted).
        File(zhihuQueue, "102_pending.bin").writeText("{\"pending\":true}")
        File(zhihuQueue, "102_pending.meta.tmp").writeText("https://zhihu.com/2\ncom.zhihu.android\napplication/json\n102\n")
        File(zhihuQueue, "103_orphan.bin").writeText("{\"orphan\":true}")
        // Valid pair in bili.
        File(biliQueue, "200_b.bin").writeText("{\"id\":2}")
        File(biliQueue, "200_b.meta").writeText("https://bilibili.com/2\ntv.danmaku.bili\napplication/json\n200\n")

        // Provide a portable `stat` shim so macOS/Linux hosts both execute the exact shell script.
        val fakeBin = temporary.newFolder("fake_bin")
        val fakeStat = File(fakeBin, "stat").apply {
            writeText(
                """
                #!/bin/sh
                if [ "${'$'}1" = "-c" ]; then
                  shift 2
                  for f in "${'$'}@"; do
                    echo "65103 100 ${'$'}f"
                  done
                  exit 0
                fi
                exec /usr/bin/stat "${'$'}@"
                """.trimIndent() + "\n"
            )
            setExecutable(true)
        }
        val fakeSu = File(fakeBin, "fake_su").apply {
            writeText("#!/bin/sh\nexport COPYFILE_DISABLE=1\nexport PATH='${fakeBin.absolutePath}':\"\$PATH\"\nexec /bin/sh\n")
            setExecutable(true)
        }
        assertTrue(fakeStat.canExecute())
        assertTrue(fakeSu.canExecute())

        val received = mutableListOf<String>()
        val logs = mutableListOf<String>()
        val result = kotlinx.coroutines.runBlocking {
            RootQueueSyncer.syncFromDataRoot(
                dataRootPath = dataRoot.absolutePath,
                packages = listOf("com.zhihu.android", "tv.danmaku.bili", "com.douban.frodo", "com.missing.app"),
                suCommand = listOf(fakeSu.absolutePath),
                logger = { msg, _ -> logs.add(msg) },
                onCommitBatch = { items ->
                    items.forEach {
                        received.add("${it.pkg}|${it.meta.url}|${it.meta.hostApp}|${it.meta.contentType}|${it.meta.timestamp}|${String(it.payloadBytes)}")
                    }
                    items.map { RootQueueSyncer.QueueEntryRef(it.pkg, it.token) }
                }
            )
        }

        assertEquals(RootQueueSyncer.SyncResult.Success(pulled = 2, deleted = 2, skippedLocked = 0), result)
        assertTrue(logs.any { it.contains("101_bad") })
        assertEquals(
            listOf(
                "com.zhihu.android|https://zhihu.com/1|com.zhihu.android|application/json|100|{\"id\":1}",
                "tv.danmaku.bili|https://bilibili.com/2|tv.danmaku.bili|application/json|200|{\"id\":2}"
            ),
            received
        )
        assertFalse(File(zhihuQueue, "100_a.meta").exists())
        assertFalse(File(zhihuQueue, "100_a.bin").exists())
        assertFalse(File(biliQueue, "200_b.meta").exists())
        assertFalse(File(biliQueue, "200_b.bin").exists())
        assertTrue(File(zhihuQueue, "101_bad.meta").exists())
        assertTrue(File(zhihuQueue, "101_bad.bin").exists())
        assertTrue(File(zhihuQueue, "102_pending.meta.tmp").exists())
        assertTrue(File(zhihuQueue, "102_pending.bin").exists())
        assertTrue(File(zhihuQueue, "103_orphan.bin").exists())
        assertTrue(File(emptyQueue, ".sync.lock").exists())
    }

    @Test fun `missing su returns RootUnavailable`() {
        val result = kotlinx.coroutines.runBlocking {
            RootQueueSyncer.syncFromDataRoot(
                dataRootPath = temporary.root.absolutePath,
                packages = listOf("com.zhihu.android"),
                suCommand = listOf("/nonexistent/su_binary"),
                onCommitBatch = { emptyList() }
            )
        }
        assertTrue(result is RootQueueSyncer.SyncResult.RootUnavailable)
    }

    private fun tarLongName(name: String): ByteArray =
        tarEntry("././@LongLink", (name + "\u0000").toByteArray(StandardCharsets.UTF_8), 'L')

    private fun tarEntry(name: String, data: ByteArray, typeFlag: Char, prefix: String = ""): ByteArray {
        val header = ByteArray(512)
        writeAscii(header, 0, 100, name)
        writeAscii(header, 100, 8, "0000644")
        writeAscii(header, 108, 8, "0000000")
        writeAscii(header, 116, 8, "0000000")
        writeAscii(header, 124, 12, String.format("%011o", data.size))
        writeAscii(header, 136, 12, "00000000000")
        header.fill(' '.code.toByte(), 148, 156)
        header[156] = typeFlag.code.toByte()
        writeAscii(header, 257, 6, "ustar")
        header[262] = ' '.code.toByte()
        header[263] = ' '.code.toByte()
        if (prefix.isNotEmpty()) {
            writeAscii(header, 345, 155, prefix)
        }
        val checksum = header.sumOf { it.toInt() and 0xff }
        writeAscii(header, 148, 7, String.format("%06o", checksum))
        header[155] = ' '.code.toByte()

        val out = ByteArrayOutputStream()
        out.write(header)
        out.write(data)
        val pad = (512 - (data.size % 512)) % 512
        if (pad > 0) out.write(ByteArray(pad))
        return out.toByteArray()
    }

    private fun writeAscii(buffer: ByteArray, offset: Int, maxLen: Int, value: String) {
        val bytes = value.toByteArray(StandardCharsets.UTF_8)
        System.arraycopy(bytes, 0, buffer, offset, minOf(bytes.size, maxLen))
    }
}
