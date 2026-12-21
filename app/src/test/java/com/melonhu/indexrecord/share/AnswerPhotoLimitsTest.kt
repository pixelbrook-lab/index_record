package com.melonhu.indexrecord.share

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

class AnswerPhotoLimitsTest {
    @get:Rule val temp = TemporaryFolder()

    private fun clip(id: Int, numbers: List<Int>) = AnswerClip(
        title = "题目", author = "作者 $id", source = "https://www.zhihu.com/answer/$id",
        blocks = numbers.map { AnswerClip.Photo("https://pic1.zhimg.com/image-$it.jpg", "图 $it") },
        question = "zhihu_question_1"
    )

    @Test fun bookAllowsSixtyDistinctUrlsIncludingRepeatsAndRejectsSixtyOneBeforeExport() {
        val a = clip(1, (1..31).toList())
        val b = clip(2, (31..60).toList())
        val book = bindAnswers(listOf(a, b))
        assertEquals(60, book.imageUrls.size)
        assertEquals(61, book.photos.size)
        assertTrue(book.supports("html"))
        assertFalse(book.supports("pdf"))
        assertFalse(book.supports("md"))
        assertFalse(book.supports("zip"))
        val over = clip(2, (32..61).toList())
        assertTrue(runCatching { bindAnswers(listOf(a, over)) }.exceptionOrNull() is AnswerBookImageLimit)
        assertTrue(a.selectParts(setOf(1, 2)).supports("pdf"))
        assertTrue(a.selectParts(setOf(1, 2)).supports("md"))
    }

    @Test fun singleAnswerReportsLimitSeparatelyAndTheUserCanSelectATailImage() {
        val article = clip(1, (1..61).toList() + listOf(1, 61))
        val image = temp.newFile().apply { writeBytes(byteArrayOf(1, 2, 3)) }
        fun write(files: Map<String, File>): AnswerWeb.Counts {
            val output = ByteArrayOutputStream()
            val counts = AnswerWeb.write(article, files, output, { "image/jpeg" }, { _, _ -> null }, {})
            assertTrue(output.toString("UTF-8").contains(AnswerClip.PHOTO_LIMIT_NOTICE))
            return counts
        }
        val files = article.imageUrls.associateWith { image }
        assertEquals(AnswerWeb.Counts(missing = 0, mathFallbacks = 0, overLimit = 2), write(files))
        assertEquals(AnswerWeb.Counts(missing = 1, mathFallbacks = 0, overLimit = 2),
            write(files - article.photos[4].url))
        assertEquals(setOf(article.photos[60].url), article.selectParts(setOf(60)).imageUrls)
    }

    @Test fun aTimeoutAtTheStartOfTheDocumentCannotRemoveTheLastPreviouslyLoadedPicture() = runBlocking {
        val urls = clip(1, (1..13).toList()).imageUrls
        val previous = temp.newFile()
        val inspected = arrayListOf<String>()
        val requested = arrayListOf<String>()
        val images = withTimeout(3000) {
            collectAnswerPhotos(urls,
                retain = { _, key ->
                    inspected += key
                    if (key == urls.last()) previous else null
                },
                fetch = { _, key ->
                    assertEquals(urls.toList(), inspected)
                    requested += key
                    awaitCancellation()
                }, timeoutMs = 100
            )
        }
        assertEquals(mapOf(urls.last() to previous), images)
        assertTrue(requested.size <= 3)
        assertFalse(urls.last() in requested)
    }

    @Test fun retriesOnlyMissingFilesAndHandlesPartialFailures() = runBlocking {
        val urls = linkedSetOf("a", "b", "c")
        val old = temp.newFile()
        val added = temp.newFile()
        val requested = arrayListOf<String>()
        val images = collectAnswerPhotos(urls, retain = { _, key -> old.takeIf { key == "b" } },
            fetch = { _, key ->
                requested += key
                if (key == "a") throw IOException()
                added
            }
        )
        assertEquals(setOf("a", "c"), requested.toSet())
        assertEquals(mapOf("b" to old, "c" to added), images)
        val retained = collectAnswerPhotos(urls, retain = { _, _ -> old },
            fetch = { _, _ -> error("must not fetch retained images") }, timeoutMs = 0)
        assertEquals(urls, retained.keys)
    }
}
