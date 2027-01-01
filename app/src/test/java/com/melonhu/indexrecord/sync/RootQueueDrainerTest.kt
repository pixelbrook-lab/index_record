package com.melonhu.indexrecord.sync

import com.melonhu.indexrecord.data.model.RawData
import com.melonhu.indexrecord.ArchiveCapacity
import com.melonhu.indexrecord.data.model.MyObjectBox
import io.objectbox.BoxStore
import io.objectbox.exception.DbFullException
import com.melonhu.indexrecord.diagnostics.DiagnosticProtocol
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RootQueueDrainerTest {

    @Rule
    @JvmField
    val tmp = TemporaryFolder()

    private class FakeRootFs(private val rootDir: File) : RootQueueDrainer.ShellRunner {
        var rootAvailable: Boolean = true
        val lockedPackages = mutableSetOf<String>()
        val deletedOrder = mutableListOf<String>()
        var failDeletes: Boolean = false

        fun queueDir(pkg: String): File = File(rootDir, "$pkg/cache/${HookCaptureClient.QUEUE_DIR}").apply { mkdirs() }

        fun writeEntry(pkg: String, token: String, url: String, payload: ByteArray, contentType: String = "application/json", ts: Long = 1797200000000L) {
            val q = queueDir(pkg)
            File(q, "$token.bin").writeBytes(payload)
            File(q, "$token.meta").writeText("$url\n$pkg\n$contentType\n$ts\n", StandardCharsets.UTF_8)
        }

        override fun execRoot(script: String, timeoutMs: Long): RootQueueDrainer.ShellResult {
            if (!rootAvailable) return RootQueueDrainer.ShellResult(1, "", "permission denied")
            val trimmed = script.trim()
            if (trimmed == "id -u") {
                return RootQueueDrainer.ShellResult(0, "0\n", "")
            }
            if (trimmed.contains("for pkg in ")) {
                val pkgsLine = trimmed.lineSequence().first { it.trim().startsWith("for pkg in ") }
                val pkgs = pkgsLine.substringAfter("for pkg in ").substringBefore(";").trim().split(" ")
                val out = buildString {
                    for (pkg in pkgs) {
                        val q = File(rootDir, "$pkg/cache/${HookCaptureClient.QUEUE_DIR}")
                        if (q.isDirectory && q.listFiles()?.any { it.name.endsWith(".meta") } == true) {
                            appendLine(pkg)
                        }
                    }
                }
                return RootQueueDrainer.ShellResult(0, out, "")
            }
            if (trimmed.contains("do_copy()")) {
                val pkg = Regex("""q="/data/user/\${'$'}u/([^/]+)/cache/""").find(trimmed)!!.groupValues[1]
                val stage = File(Regex("""stage="([^"]+)"""").find(trimmed)!!.groupValues[1])
                val limit = Regex("""-ge (\d+)""").find(trimmed)!!.groupValues[1].toInt()
                if (pkg in lockedPackages) {
                    return RootQueueDrainer.ShellResult(0, "__LOCKED__\n", "")
                }
                stage.deleteRecursively()
                stage.mkdirs()
                val q = File(rootDir, "$pkg/cache/${HookCaptureClient.QUEUE_DIR}")
                val adFile = File(rootDir, "$pkg/cache/index_record_reddit_ad_ids")
                if (adFile.isFile) adFile.copyTo(File(stage, adFile.name), overwrite = true)

                val metas = q.listFiles { _, name -> name.endsWith(".meta") }?.sortedBy { it.name }.orEmpty()
                val out = StringBuilder()
                var count = 0
                for (meta in metas) {
                    val token = meta.name.removeSuffix(".meta")
                    val bin = File(q, "$token.bin")
                    if (!bin.isFile) continue
                    meta.copyTo(File(stage, meta.name), overwrite = true)
                    bin.copyTo(File(stage, bin.name), overwrite = true)
                    out.appendLine(token)
                    count++
                    if (count >= limit) break
                }
                return RootQueueDrainer.ShellResult(0, out.toString(), "")
            }
            if (trimmed.contains("do_del()")) {
                if (failDeletes) return RootQueueDrainer.ShellResult(2, "", "locked")
                val pkg = Regex("""q="/data/user/\${'$'}u/([^/]+)/cache/""").find(trimmed)!!.groupValues[1]
                val q = File(rootDir, "$pkg/cache/${HookCaptureClient.QUEUE_DIR}")
                val body = trimmed.substringAfter("<<'__IDX_TOKENS__'\n").substringBefore("\n__IDX_TOKENS__")
                for (token in body.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }) {
                    val meta = File(q, "$token.meta")
                    val bin = File(q, "$token.bin")
                    if (meta.delete()) deletedOrder.add("$pkg/$token.meta")
                    if (bin.delete()) deletedOrder.add("$pkg/$token.bin")
                }
                return RootQueueDrainer.ShellResult(0, "", "")
            }
            return RootQueueDrainer.ShellResult(1, "", "unexpected script")
        }
    }

    @Test
    fun drainsOfflineQueuesAcrossHostsAndDeletesMetaBeforeBin() = runBlocking {
        val fs = FakeRootFs(tmp.newFolder("hosts"))
        fs.writeEntry("com.zhihu.android", "1797200000001_a", "https://api.zhihu.com/answers/v2/1", """{"ok":1}""".toByteArray())
        fs.writeEntry("com.baidu.tieba", "1797200000002_b", "https://tiebac.baidu.com/c/f/pb/page", byteArrayOf(1, 2, 3, 4), "application/x-protobuf")
        // Unpublished .meta.tmp must never be drained.
        val qZhihu = fs.queueDir("com.zhihu.android")
        File(qZhihu, "1797200000003_tmp.bin").writeText("{}")
        File(qZhihu, "1797200000003_tmp.meta.tmp").writeText("https://api.zhihu.com/x\ncom.zhihu.android\napplication/json\n1797200000003\n")

        val persisted = mutableListOf<RawData>()
        val received = mutableListOf<String>()
        var batchCallbacks = 0
        val drainer = RootQueueDrainer(
            stagingRoot = tmp.newFolder("stage"),
            appUid = 10400,
            persistBatch = { persisted.addAll(it) },
            shell = fs,
            recordDiagnostic = { _, _ -> },
            recordReceived = { received.add(it) },
            log = { _, _ -> }
        )

        val drained = drainer.drainOfflineQueues(
            hostPackages = listOf("com.zhihu.android", "com.baidu.tieba", "com.sina.weibo"),
            forceRecheck = true,
            onBatchPersisted = { batchCallbacks++ }
        )

        assertEquals(2, drained)
        assertEquals(2, persisted.size)
        assertEquals(listOf("com.zhihu.android", "com.baidu.tieba"), received)
        assertEquals(2, batchCallbacks)
        // Tieba protobuf must be base64-wrapped via RawPayloadCodec.
        assertTrue(persisted[1].json.contains("\"encoding\":\"base64\""))
        // Commit marker (.meta) is always deleted before payload (.bin).
        assertEquals(
            listOf(
                "com.zhihu.android/1797200000001_a.meta",
                "com.zhihu.android/1797200000001_a.bin",
                "com.baidu.tieba/1797200000002_b.meta",
                "com.baidu.tieba/1797200000002_b.bin"
            ),
            fs.deletedOrder
        )
        assertTrue(File(qZhihu, "1797200000003_tmp.meta.tmp").exists())
    }

    @Test
    fun returnsZeroSilentlyWhenRootUnavailableAndRecoversOnForceRecheck() = runBlocking {
        val fs = FakeRootFs(tmp.newFolder("hosts"))
        fs.rootAvailable = false
        fs.writeEntry("com.zhihu.android", "1797200000001_a", "https://api.zhihu.com/answers/v2/1", """{"ok":1}""".toByteArray())

        val persisted = mutableListOf<RawData>()
        val drainer = RootQueueDrainer(
            stagingRoot = tmp.newFolder("stage"),
            appUid = 10400,
            persistBatch = { persisted.addAll(it) },
            shell = fs,
            recordDiagnostic = { _, _ -> },
            recordReceived = {},
            log = { _, _ -> }
        )

        assertEquals(0, drainer.drainOfflineQueues(listOf("com.zhihu.android"), forceRecheck = false))
        assertTrue(persisted.isEmpty())

        // Grant root later; cached false skips unless forceRecheck = true.
        fs.rootAvailable = true
        assertEquals(0, drainer.drainOfflineQueues(listOf("com.zhihu.android"), forceRecheck = false))
        assertEquals(1, drainer.drainOfflineQueues(listOf("com.zhihu.android"), forceRecheck = true))
        assertEquals(1, persisted.size)
    }

    @Test
    fun previousRowsAndUnacknowledgedCaptureSurviveMappingGrowth() = runBlocking {
        // Real ObjectBox and real serializer, isolated capture files. The small limit
        // makes a single failed atomic write reproducible without a 1 GiB fixture.
        val fs = FakeRootFs(tmp.newFolder("queue"))
        val db = tmp.newFolder("store")
        val stage = tmp.newFolder("copy")
        val pkg = "com.zhihu.android"
        val token = "1797200000001_retry"
        val payload = "{\"text\":\"" + "x".repeat(700 * 1024) + "\"}"
        fs.writeEntry(pkg, token, "https://example.org/post", payload.toByteArray())
        val errors = mutableListOf<Throwable>()
        fun drainer(store: BoxStore) = RootQueueDrainer(
            stage, 10400, { store.boxFor(RawData::class.java).put(it) }, fs,
            recordDiagnostic = { _, _ -> }, recordReceived = {},
            log = { _, e -> if (e != null) errors.add(e) }
        )
        MyObjectBox.builder().directory(db).maxSizeInKByte(512L).build().use { old ->
            val box = old.boxFor(RawData::class.java)
            box.put(RawData(json="before",hostApp=pkg))
            assertEquals(0, drainer(old).drainOfflineQueues(listOf(pkg), forceRecheck=true))
            assertTrue(errors.any { it is DbFullException })
            assertEquals("before", box.all.single().json)
            assertTrue(File(fs.queueDir(pkg), "$token.meta").isFile)
            assertEquals(payload,File(fs.queueDir(pkg), "$token.bin").readText())
        }
        ArchiveCapacity.configure(MyObjectBox.builder().directory(db), true).build().use { expanded ->
            assertEquals(1, drainer(expanded).drainOfflineQueues(listOf(pkg), forceRecheck=true))
            assertFalse(File(fs.queueDir(pkg), "$token.meta").exists())
            assertFalse(File(fs.queueDir(pkg), "$token.bin").exists())
            assertEquals(listOf("before",payload),expanded.boxFor(RawData::class.java).all.map { it.json })
            assertTrue(expanded.sizeOnDisk() in 524289L..(8L*1024*1024))
        }
        ArchiveCapacity.configure(MyObjectBox.builder().directory(db), true).build().use { again ->
            assertEquals(0, drainer(again).drainOfflineQueues(listOf(pkg), forceRecheck=true))
            assertEquals(2L,again.boxFor(RawData::class.java).count())
        }
    }

    @Test
    fun databaseLimitFollowsProcessBitnessAndWarnsAtNinetyPercent() {
        assertEquals(1024L*1024, ArchiveCapacity.limitKiB(false))
        val limit = ArchiveCapacity.limitKiB(true)
        assertEquals(8L*1024*1024, limit)
        assertFalse(ArchiveCapacity.nearingLimit(1073741824L, limit))
        assertTrue(ArchiveCapacity.nearingLimit(1073295360L, ArchiveCapacity.limitKiB(false)))
        assertFalse(ArchiveCapacity.nearingLimit(899L*1024, 1000L))
        assertTrue(ArchiveCapacity.nearingLimit(900L*1024, 1000L))
    }

    @Test
    fun skipsLockedLiveHostAndRetainsSourceWhenPersistFails() = runBlocking {
        val fs = FakeRootFs(tmp.newFolder("hosts"))
        fs.writeEntry("tv.danmaku.bili", "1797200000001_live", "https://grpc.biliapi.net/x", """{"ok":1}""".toByteArray())
        fs.writeEntry("com.sina.weibo", "1797200000002_wb", "https://api.weibo.cn/2/statuses/show", """{"ok":2}""".toByteArray())
        fs.lockedPackages.add("tv.danmaku.bili")

        val drainer = RootQueueDrainer(
            stagingRoot = tmp.newFolder("stage"),
            appUid = 10400,
            persistBatch = { throw IllegalStateException("disk full") },
            shell = fs,
            recordDiagnostic = { _, _ -> },
            recordReceived = {},
            log = { _, _ -> }
        )

        val drained = drainer.drainOfflineQueues(listOf("tv.danmaku.bili", "com.sina.weibo"), forceRecheck = true)
        assertEquals(0, drained)
        assertTrue(File(fs.queueDir("tv.danmaku.bili"), "1797200000001_live.meta").exists())
        assertTrue(File(fs.queueDir("com.sina.weibo"), "1797200000002_wb.meta").exists())
    }

    @Test
    fun skipsCorruptMetaWithoutBlockingValidEntriesAndHandlesDiagnostics() = runBlocking {
        val fs = FakeRootFs(tmp.newFolder("hosts"))
        val q = fs.queueDir("com.zhihu.android")
        // Corrupt single-line meta (invalid) sorted before valid entry.
        File(q, "1797200000001_bad.bin").writeText("{}")
        File(q, "1797200000001_bad.meta").writeText("only-one-line\n")
        fs.writeEntry("com.zhihu.android", "1797200000002_diag", DiagnosticProtocol.URL_FUNNEL, """{"hits":3}""".toByteArray())
        fs.writeEntry("com.zhihu.android", "1797200000003_ok", "https://api.zhihu.com/answers/v2/3", """{"id":3}""".toByteArray())

        val persisted = mutableListOf<RawData>()
        val diagnostics = mutableListOf<Pair<String, String>>()
        val drainer = RootQueueDrainer(
            stagingRoot = tmp.newFolder("stage"),
            appUid = 10400,
            persistBatch = { persisted.addAll(it) },
            shell = fs,
            recordDiagnostic = { u, j -> diagnostics.add(u to j) },
            recordReceived = {},
            log = { _, _ -> }
        )

        val drained = drainer.drainOfflineQueues(listOf("com.zhihu.android"), forceRecheck = true)
        assertEquals(2, drained)
        assertEquals(1, persisted.size)
        assertEquals(1, diagnostics.size)
        // Corrupt entry retained, valid & diagnostic entries consumed.
        assertTrue(File(q, "1797200000001_bad.meta").exists())
        assertFalse(File(q, "1797200000002_diag.meta").exists())
        assertFalse(File(q, "1797200000003_ok.meta").exists())
    }

    @Test
    fun drainsMultipleBatchesInOrder() = runBlocking {
        val fs = FakeRootFs(tmp.newFolder("hosts"))
        for (i in 1..5) {
            fs.writeEntry("com.zhihu.android", "179720000000${i}_item", "https://api.zhihu.com/answers/v2/$i", """{"id":$i}""".toByteArray())
        }
        val persisted = mutableListOf<RawData>()
        var batches = 0
        val drainer = RootQueueDrainer(
            stagingRoot = tmp.newFolder("stage"),
            appUid = 10400,
            persistBatch = { persisted.addAll(it) },
            shell = fs,
            recordDiagnostic = { _, _ -> },
            recordReceived = {},
            log = { _, _ -> },
            batchSize = 2
        )

        val drained = drainer.drainOfflineQueues(
            hostPackages = listOf("com.zhihu.android"),
            forceRecheck = true,
            onBatchPersisted = { batches++ }
        )

        assertEquals(5, drained)
        assertEquals(3, batches)
        assertEquals(listOf("https://api.zhihu.com/answers/v2/1", "https://api.zhihu.com/answers/v2/2", "https://api.zhihu.com/answers/v2/3", "https://api.zhihu.com/answers/v2/4", "https://api.zhihu.com/answers/v2/5"), persisted.map { it.url })
    }
}
