package com.melonhu.indexrecord.reading

import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.identity
import com.melonhu.indexrecord.markdown.collectImageUrls
import com.melonhu.indexrecord.markdown.toPlainText
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ReadingPinsTest {
    @get:Rule val tmp = TemporaryFolder()
    private val db get() = File(tmp.root, "records.sqlite")
    private val pictures get() = File(tmp.root, "reading/pictures")
    private val files get() = OfflineFiles(pictures) { it.readText().startsWith("synthetic-photo") }
    private val a = "https://images.example/a.png"
    private val b = "https://images.example/b.png"
    private val value = UniversalRecord(id = -3000L, platform = "zhihu", platformId = "zhihu_answer_123",
        recordType = "answer", title = "测试回答", parentId = "zhihu_question_1", captureTime = 900,
        contentFormat = "html", content = "<p>第一段</p><img src='$a'><p>第二段</p><img src='$b'><img src='$a'>",
        extraMetadata = """{"title_image":"$a"}""", authorAvatar = "https://images.example/user.png")
    private val key = ShelfKey("one", value.identity)
    private fun write(key: ShelfKey, url: String, budget: Long): Boolean {
        val data = "synthetic-photo $url".toByteArray()
        return files.copy(files.file(key, url), data.inputStream(), data.size.toLong(), budget)
    }

    @Test fun privateNasCopySurvivesRestartClearedCacheAndPartialImageFailures() = runBlocking {
        val normalCache = tmp.newFile()
        normalCache.writeText("synthetic-photo")
        ReadingStore(db).use { store ->
            val pins = ReadingPins(store, files, { id, url, budget ->
                assertTrue(value.identity in store.protectedIds())
                if (url == b) throw IOException("missing")
                normalCache.inputStream().use { files.copy(files.file(id, url), it, normalCache.length(), budget) }
            }) {}
            val status = pins.keep(key, value, true)
            assertEquals(2, status.expected)
            assertEquals(1, status.saved)
            assertEquals(value, store.offline(key)!!.record)
            assertTrue(normalCache.delete())
            assertTrue(store.pins("two").isEmpty())
            assertNull(store.offline(key.copy(archive = "two")))
        }
        ReadingStore(db).use { store ->
            var fetches = 0
            val pins = ReadingPins(store, files, { item, url, budget ->
                fetches++
                assertEquals(b, url)
                write(item, url, budget)
            }) {}
            val first = pins.read(key)!!
            assertEquals(-3000L, first.item.record.id)
            assertTrue(first.document.toPlainText().contains("第二段"))
            assertTrue(first.document.toPlainText().contains("图片未能保存"))
            val saved = first.document.collectImageUrls()
            assertEquals(2, saved.size)
            assertTrue(saved.all { it.startsWith("file:") })
            assertEquals(0, fetches)
            assertEquals(2, pins.keep(key, value, true).saved)
            assertEquals(1, fetches)
            val all = pins.read(key)!!.document.collectImageUrls()
            assertEquals(3, all.size)
            assertEquals(all.first(), all.last())
            assertNotEquals(all[0], all[1])
        }
    }

    @Test fun textModeAndUnpinNeverAlterSiblingArchiveOrOriginal() = runBlocking {
        ReadingStore(db).use { store ->
            val pins = ReadingPins(store, files, ::write) {}
            val other = key.copy(archive = "two")
            pins.keep(key, value, true)
            pins.keep(other, value, true)
            pins.keep(key, value, false)
            assertFalse(files.file(key, a).exists())
            assertTrue(files.file(other, a).exists())
            val privateCopy = pins.read(key)!!
            assertEquals(value, privateCopy.item.record)
            assertTrue(privateCopy.document.collectImageUrls().isEmpty())
            assertTrue(privateCopy.document.toPlainText().contains("仅保留正文"))
            pins.remove(key)
            assertNull(store.offline(key))
            assertTrue(store.protectedIds().contains(value.identity))
            pins.remove(other)
            assertTrue(store.protectedIds().isEmpty())
            assertFalse(files.file(other, a).exists())
        }
    }

    @Test fun pinDuringVerificationPreventsSnapshotAndRecordDeletionForBothXRoles() = runBlocking {
        val tweet = value.copy(platform = "twitter", platformId = "twitter_tweet_18", recordType = "tweet")
        val alias = RecordIdentity.of("twitter", "twitter_comment_18")
        val pin = ShelfKey("one", tweet.identity)
        ReadingStore(db).use { store ->
            assertTrue(store.protectedIds().isEmpty())
            val pins = ReadingPins(store, files, ::write) {}
            pins.keep(pin, tweet, false)
            var deleted = false
            assertTrue(runCatching { store.whileUnpinned(setOf(alias)) { deleted = true } }.isFailure)
            assertFalse(deleted)
            pins.remove(pin)
            store.whileUnpinned(setOf(alias)) { deleted = true }
            assertTrue(deleted)
        }
    }

    @Test fun incompleteOrExcessiveImagesAreNeverPublished() {
        val source = "synthetic-photo".toByteArray()
        val path = files.file(ShelfKey("../../other", RecordIdentity("odd/../id", "https://../x")), "../../bill")
        assertTrue(path.canonicalFile.toPath().startsWith(pictures.canonicalFile.toPath()))
        assertFalse(files.copy(path, source.inputStream(), 100, 200))
        assertFalse(files.copy(path, source.inputStream(), -1, 5))
        assertFalse(files.copy(path, "broken".byteInputStream(), -1, 200))
        assertFalse(files.copy(path, source.inputStream(), OfflineFiles.MAX_FILE + 1, Long.MAX_VALUE))
        assertFalse(path.exists())
        assertTrue(path.parentFile!!.listFiles().orEmpty().isEmpty())
        assertTrue(files.copy(path, source.inputStream(), -1, 100))
        assertFalse(files.copy(path, byteArrayOf().inputStream(), 1, 1))
        assertArrayEquals(source, path.readBytes())
    }

    @Test fun slowDownloadsNeverDelayProtectionOfAnotherBody() = runBlocking {
        ReadingStore(db).use { store ->
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val pins = ReadingPins(store, files, { _, _, _ ->
                started.countDown()
                release.await(10, TimeUnit.SECONDS)
                false
            }) {}
            val first = async(Dispatchers.IO) { pins.keep(key, value, true) }
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS))
                val other = value.copy(platformId = "zhihu_answer_987")
                withTimeout(3000L) { pins.keep(ShelfKey("one", other.identity), other, false) }
                assertEquals(setOf(value.identity, other.identity), store.protectedIds())
            } finally {
                release.countDown()
            }
            assertEquals(0, first.await().saved)
        }
    }

    @Test fun missingMarkdownImagesAndImportedLocalPathsCannotReachTheRenderer() = runBlocking {
        val doc = value.copy(contentFormat = "markdown", extraMetadata = "{}",
            content = "正文\n\n![bad](file:///private/never-read.png)\n\n![missing]($a)")
        ReadingStore(db).use { store ->
            val pins = ReadingPins(store, files, { _, _, _ -> false }) {}
            val summary = pins.keep(key, doc, true)
            assertEquals(0, summary.saved)
            assertTrue(summary.expected > 0)
            assertTrue(pins.read(key)!!.document.collectImageUrls().isEmpty())
        }
    }

    @Test fun interruptedPassIsReadableAndMissingFilesAreRecounted() = runBlocking {
        ReadingStore(db).use { store ->
            var working = true
            val pins = ReadingPins(store, files, { id, url, n ->
                working = false
                write(id, url, n)
            }) {}
            assertEquals(1, pins.keep(key, value, true) { working }.saved)
            assertEquals(1, store.summary(key)!!.saved)
            assertTrue(files.file(key, a).delete())
            assertEquals(0, pins.read(key)!!.item.summary.saved)
            assertEquals(0, store.summary(key)!!.saved)
            assertTrue(key.identity in store.protectedIds())
        }
    }

    @Test fun xhsPreservesRepeatedPicturesAndIgnoresCommentsAndAvatars() = runBlocking {
        val note = value.copy(platform = "xiaohongshu", platformId = "xiaohongshu_note_17", recordType = "image_note",
            content = "笔记", contentFormat = "plain_text", extraMetadata =
                """{"images":["$a","$b","$a"],"commentImages":["https://images.example/reply.png"]}""")
        val other = ShelfKey("one", note.identity)
        ReadingStore(db).use { store ->
            val pins = ReadingPins(store, files, ::write) {}
            assertEquals(listOf(a, b), offlineUrls(note))
            assertEquals(2, pins.keep(other, note, true).saved)
            assertEquals(listOf(a, b, a).map { files.file(other, it).toURI().toString() },
                pins.read(other)!!.document.collectImageUrls())
        }
    }
}
