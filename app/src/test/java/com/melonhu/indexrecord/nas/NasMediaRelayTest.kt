package com.melonhu.indexrecord.nas

import com.melonhu.indexrecord.hook.MediaRelayHook
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.util.Collections
import java.util.LinkedHashMap
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class NasMediaRelayTest {

    @Test
    fun candidateUrlFilterBlocksPrivateLanLoopbackNoiseDomainsAndStaticScripts() {
        assertTrue(MediaRelayHook.isRelayCandidateUrl("https://img.stage1st.com/forum/202612/03/pic.jpg"))
        assertTrue(MediaRelayHook.isRelayCandidateUrl("http://ci.xiaohongshu.com/test.webp"))
        assertTrue(MediaRelayHook.isRelayCandidateUrl("https://imgsrc.baidu.com/forum/pic/item/abc.jpg"))

        assertFalse(MediaRelayHook.isRelayCandidateUrl("http://192.168.1.100:8787/api/v1/media/proxy?url=a"))
        assertFalse(MediaRelayHook.isRelayCandidateUrl("http://127.0.0.1:8787/test.png"))
        assertFalse(MediaRelayHook.isRelayCandidateUrl("http://10.0.0.1/internal.png"))
        assertFalse(MediaRelayHook.isRelayCandidateUrl("http://172.16.0.5/internal.png"))
        assertFalse(MediaRelayHook.isRelayCandidateUrl("http://localhost:8080/a.png"))
        assertFalse(MediaRelayHook.isRelayCandidateUrl("file:///sdcard/DCIM/a.jpg"))
        assertFalse(MediaRelayHook.isRelayCandidateUrl("https://example.com/icon.svg"))
        assertFalse(MediaRelayHook.isRelayCandidateUrl("https://example.com/favicon.ico"))

        // P1-10 noise / ad / avatar host & path filtering
        assertFalse(MediaRelayHook.isRelayCandidateUrl("https://tieba-ares.cdn.bcebos.com/mis/ad_banner.png"))
        assertFalse(MediaRelayHook.isRelayCandidateUrl("https://tb.himg.baidu.com/sys/portrait/item/12345.jpg"))
        assertFalse(MediaRelayHook.isRelayCandidateUrl("https://static.hdslb.com/images/member/noface.gif"))
        assertFalse(MediaRelayHook.isRelayCandidateUrl("https://bbs.saraba1st.com/2b/static/image/smiley/face2017/001.png"))
        assertFalse(MediaRelayHook.isRelayCandidateUrl("https://cdn.example.com/avatar/user_1.jpg"))
    }

    @Test
    fun contentTypeMagicBytesAndHeaderDimensionFilterAcceptRealImagesAndRejectIcons() {
        assertTrue(MediaRelayHook.isImageContentType("image/jpeg"))
        assertTrue(MediaRelayHook.isImageContentType("image/webp; charset=binary"))
        assertFalse(MediaRelayHook.isImageContentType("image/svg+xml"))
        assertFalse(MediaRelayHook.isImageContentType("text/html"))

        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0, 0, 0, 0, 0, 0, 0, 0)
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0)
        val gif = "GIF89a123456".toByteArray()
        val webp = "RIFF\u0000\u0000\u0000\u0000WEBP".toByteArray()
        val avif = "\u0000\u0000\u0000\u0018ftypavif".toByteArray()
        val html = "<!doctype html><html></html>".toByteArray()

        assertEquals("image/jpeg", MediaRelayHook.detectImageMime(jpeg))
        assertEquals("image/png", MediaRelayHook.detectImageMime(png))
        assertEquals("image/gif", MediaRelayHook.detectImageMime(gif))
        assertEquals("image/webp", MediaRelayHook.detectImageMime(webp))
        assertEquals("image/avif", MediaRelayHook.detectImageMime(avif))
        assertNull(MediaRelayHook.detectImageMime(html))

        // PNG header dimension check: 32x32 rejected, 800x600 accepted
        fun pngWithDims(w: Int, h: Int): ByteArray = ByteArray(24).apply {
            this[0] = 0x89.toByte(); this[1] = 0x50; this[2] = 0x4E; this[3] = 0x47
            this[4] = 0x0D; this[5] = 0x0A; this[6] = 0x1A; this[7] = 0x0A
            this[16] = (w ushr 24).toByte(); this[17] = (w ushr 16).toByte()
            this[18] = (w ushr 8).toByte(); this[19] = w.toByte()
            this[20] = (h ushr 24).toByte(); this[21] = (h ushr 16).toByte()
            this[22] = (h ushr 8).toByte(); this[23] = h.toByte()
        }
        assertFalse(MediaRelayHook.passesDimensionFilter(pngWithDims(32, 32), "image/png"))
        assertFalse(MediaRelayHook.passesDimensionFilter(pngWithDims(64, 64), "image/png"))
        assertTrue(MediaRelayHook.passesDimensionFilter(pngWithDims(800, 600), "image/png"))
        assertTrue(MediaRelayHook.passesDimensionFilter(avif, "image/avif"))
    }

    @Test
    fun relayTeeInputStreamCapturesSkippedBytesWithoutCorruption() {
        val original = ByteArray(20_000) { i -> ((i * 31 + 7) and 0xFF).toByte() }
        val captured = AtomicReference<ByteArray?>(null)
        val tee = MediaRelayHook.RelayTeeInputStream(
            ByteArrayInputStream(original),
            1024 * 1024
        ) { bytes -> captured.set(bytes) }

        tee.use { stream ->
            val head = ByteArray(100)
            assertEquals(100, stream.read(head))
            assertEquals(5000L, stream.skip(5000L))
            val tailBuf = ByteArray(4096)
            while (stream.read(tailBuf) != -1) {
                // drain to EOF
            }
        }
        assertArrayEquals(original, captured.get())
    }

    @Test
    fun identityWeakMapSeparatesDistinctInstancesWithEqualValueSemantics() {
        class CollidingFetcher(val id: String) {
            override fun equals(other: Any?): Boolean = other is CollidingFetcher && other.id == id
            override fun hashCode(): Int = id.hashCode()
        }
        val map = MediaRelayHook.IdentityWeakMap<Any, String>()
        val f1 = CollidingFetcher("same")
        val f2 = CollidingFetcher("same")
        assertEquals(f1, f2)

        map.put(f1, "https://img.example.com/1.jpg")
        map.put(f2, "https://img.example.com/2.jpg")
        assertEquals("https://img.example.com/1.jpg", map.get(f1))
        assertEquals("https://img.example.com/2.jpg", map.get(f2))
    }

    @Test
    fun boundedQueueRejectionDoesNotPermanentlyMarkUrlAsHandled() {
        val blocker = CountDownLatch(1)
        val recent = Collections.synchronizedMap(LinkedHashMap<String, Boolean>())
        val inFlight = ConcurrentHashMap.newKeySet<String>()
        val tinyExecutor = ThreadPoolExecutor(
            1, 1, 10L, TimeUnit.SECONDS,
            ArrayBlockingQueue(1),
            ThreadPoolExecutor.AbortPolicy()
        )
        try {
            // Fill the single worker thread and the 1-slot queue
            assertTrue(MediaRelayHook.submitWithBoundedQueue(tinyExecutor, recent, inFlight, "https://img.example.com/u1.jpg") {
                blocker.await(5, TimeUnit.SECONDS)
                true
            })
            assertTrue(MediaRelayHook.submitWithBoundedQueue(tinyExecutor, recent, inFlight, "https://img.example.com/u2.jpg") {
                true
            })
            // 3rd task is rejected by AbortPolicy -> MUST NOT enter recentUrls or stay stuck in inFlight
            assertFalse(MediaRelayHook.submitWithBoundedQueue(tinyExecutor, recent, inFlight, "https://img.example.com/u3.jpg") {
                true
            })
            assertFalse(recent.containsKey("https://img.example.com/u3.jpg"))
            assertFalse(inFlight.contains("https://img.example.com/u3.jpg"))

            blocker.countDown()
            tinyExecutor.shutdown()
            assertTrue(tinyExecutor.awaitTermination(5, TimeUnit.SECONDS))
            assertTrue(recent.containsKey("https://img.example.com/u1.jpg"))
            assertTrue(recent.containsKey("https://img.example.com/u2.jpg"))
            assertFalse(recent.containsKey("https://img.example.com/u3.jpg"))
        } finally {
            blocker.countDown()
            tinyExecutor.shutdownNow()
        }
    }

    @Test
    fun drainDirectoryHandlesUnexpectedNonOkNonPermanentUploadWithoutInfiniteLoop() = runBlocking {
        val dir = Files.createTempDirectory("nas_relay_else_test").toFile()
        NasMediaRelayManager.resetForTest()
        try {
            val bin = File(dir, "tok_weird.bin").apply { writeBytes(ByteArray(2048) { 7 }) }
            val meta = File(dir, "tok_weird.meta").apply {
                writeText("https://img.example.com/weird.jpg\nimage/jpeg\ncom.zhihu.android")
            }
            val cfg = NasConfigSnapshot(
                enabled = true,
                lanBaseUrl = "http://192.168.1.9:8787",
                bearerToken = "tok",
                mediaRelayEnabled = true,
                mediaRelayWifiOnly = true
            )
            var attempts = 0
            repeat(NasMediaRelayManager.MAX_RETRIES_PER_ITEM) {
                NasMediaRelayManager.drainDirectoryLocked(
                    dir = dir,
                    configProvider = { cfg },
                    isWifiProvider = { true },
                    checkExists = { _, _ -> emptySet() },
                    uploadItem = { _, _ ->
                        attempts++
                        NasMediaUploadResult(ok = false, permanentRejection = false, error = "unexpected_status")
                    }
                )
            }
            // Each pass broke out cleanly without looping, and after MAX_RETRIES_PER_ITEM the poison file was evicted
            assertEquals(NasMediaRelayManager.MAX_RETRIES_PER_ITEM, attempts)
            assertFalse(bin.exists())
            assertFalse(meta.exists())
            assertEquals(0, NasMediaRelayManager.listStagedItems(dir).size)
        } finally {
            NasMediaRelayManager.resetForTest()
            dir.deleteRecursively()
        }
    }

    @Test
    fun stagingQuotaEvictsOldestFilesStrictlyUnderLimits() {
        val dir = Files.createTempDirectory("nas_relay_quota_test").toFile()
        try {
            val baseTime = System.currentTimeMillis() - 100_000L
            for (i in 1..5) {
                val bin = File(dir, "tok_$i.bin")
                val meta = File(dir, "tok_$i.meta")
                bin.writeBytes(ByteArray(1000) { i.toByte() })
                meta.writeText("https://img.example.com/$i.png\nimage/png\nme.ykrank.s1next")
                bin.setLastModified(baseTime + i * 1000L)
            }
            // Enforce maxFiles=3 and maxBytes=2500 -> should keep only tok_4 and tok_5 (2000 bytes)
            NasMediaRelayManager.enforceStagingQuota(dir, maxBytes = 2500L, maxFiles = 3)
            val remaining = NasMediaRelayManager.listStagedItems(dir)
            assertEquals(listOf("tok_4", "tok_5"), remaining.map { it.token })
        } finally {
            dir.deleteRecursively()
        }
    }
}
