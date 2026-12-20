package com.melonhu.indexrecord.share

import com.melonhu.indexrecord.data.model.RawData
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.XiaohongshuNote
import com.melonhu.indexrecord.parser.ParserRegistry
import com.melonhu.indexrecord.search.ImageSearchProcessor
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.util.Base64

class XhsShareTest {
    @get:Rule val temp = TemporaryFolder()
    private val id = "000000000000000000000001"
    private val note = XiaohongshuNote(id)
    private val first = "https://sns-webpic-qc.xhscdn.com/a.jpg?sign=do-not-export"
    private val second = "https://sns-webpic-qc.xhscdn.com/b.webp"
    private val record = UniversalRecord(
        platform = "xiaohongshu", platformId = note.parentId, recordType = "image_note",
        authorName = "A & B", title = "山水 <标题> 😀",
        sourceUrl = note.sourceUrl + "?xsec_token=private",
        content = "段落一\n<这是原文> \"引号\" & <script>bad()</script>",
        extraMetadata = """{"note_id":"$id","images":["$first","$second","$first"],"comments":["密评"],"ip_location":"example-private"}"""
    )

    @Test fun noteOrderKeepsRepeatedImagesButSearchDownloadsOnce() {
        val url = "https://edith.xiaohongshu.com/api/sns/v1/note/imagefeed"
        val json = """{"code":0,"data":{"notes":[
            {"id":"000000000000000000000002","title":"预加载内容"},
            {"id":"$id","type":"normal","title":"当前笔记","desc":"文字","images_list":[
                {"url":"$first"},{"url":"$second"},{"url":"$first"}]}
        ]}}"""
        val result = ParserRegistry.parseResult(
            RawData(url = "$url?note_id=$id", json = json, hostApp = "com.xingin.xhs"), url
        )
        val actual = result.records.single()
        assertEquals("当前笔记", actual.title)
        assertEquals(listOf(first, second, first), XhsNote.from(actual).images)
        assertEquals(listOf(first, second), ImageSearchProcessor.extractImageUrls(actual))
    }

    @Test fun acceptsOnlyImageNotesWithTheSameNoteIdentity() {
        assertEquals(note, XhsNote.from(record).identity)
        for (other in listOf(
            record.copy(recordType = "video_note"),
            record.copy(recordType = "comment"),
            record.copy(platform = "zhihu"),
            record.copy(extraMetadata = """{"note_id":"not-this-one"}"""),
            record.copy(content = "", extraMetadata = "{}")
        )) assertThrows(IllegalArgumentException::class.java) { XhsNote.from(other) }
    }

    @Test fun aSingleKnownLinkIdentifiesTheNoteNotTheTitleOrTheQueryString() {
        val direct = XhsLink.Direct(note)
        assertEquals(direct, XhsLink.fromText("笔记 · 作者 ${note.sourceUrl}?xsec_token=do-not-export 复制到小红书"))
        assertEquals(direct, XhsLink.fromText("https://www.xiaohongshu.com/discovery/item/$id，分享"))
        assertEquals(direct, XhsLink.fromText("https://www.xiaohongshu.com/user/profile/owner/$id/"))
        assertEquals(direct, XhsLink.fromText("${note.sourceUrl} ${note.sourceUrl}"))
        assertEquals(note, resolveNoteLink(direct) { error("直接链接不需要联网") })
        assertNull(XhsLink.fromText("${note.sourceUrl} https://xiaohongshu.com/explore/another"))
        assertNull(XhsLink.fromText("只有标题"))
        assertNull(XhsLink.fromText("https://www.xiaohongshu.com/user/profile/author"))
        assertNull(XhsLink.fromText("https://www.xiaohongshu.com.other.test/explore/$id"))
        assertNull(XhsLink.fromText("https://www.xiaohongshu.com@127.0.0.1/explore/$id"))
        assertNull(XhsLink.fromText("https://www.xiaohongshu.com/explore/$id%2Fother"))
    }

    @Test fun shortLinkCanOnlyRedirectToValidatedNoteOrAnotherKnownShortLink() {
        val short = XhsLink.fromText("短链接 http://xhslink.com/o/short_ID?token=private 复制后打开")!!
        val requested = mutableListOf<String>()
        val resolved = resolveNoteLink(short) {
            requested += it
            if (requested.size == 1) "https://xhslink.com/a/another" else note.sourceUrl + "?signed=secret"
        }
        assertEquals(note, resolved)
        assertEquals(listOf("https://xhslink.com/o/short_ID", "https://xhslink.com/a/another"), requested)
        for (blocked in listOf("https://localhost:8080/path", "https://xhslink.com/o/short_ID", null)) {
            var calls = 0
            assertThrows(IllegalArgumentException::class.java) {
                resolveNoteLink(short) { calls++; blocked }
            }
            assertEquals(1, calls)
        }
        var calls = 0
        assertThrows(IllegalArgumentException::class.java) {
            resolveNoteLink(short) { "https://xhslink.com/o/path${++calls}" }
        }
        assertEquals(3, calls)
    }

    @Test fun imageHostsAreIsolatedFromTheZhihuAndNasPolicies() {
        assertEquals(first, XhsNote.photoUrl(first.replace("https:", "http:")))
        assertEquals(second, XhsNote.photoUrl(second.removePrefix("https:")))
        assertEquals("https://ci.xiaohongshu.com/path", XhsNote.photoUrl("https://ci.xiaohongshu.com/path#fragment"))
        listOf(
            "https://notxhscdn.com/file", "https://xhscdn.com.fake.test/file", "https://xhscdn.com:8443/file",
            "https://user:password@xhscdn.com/file", "https://127.0.0.1/file", "file:///tmp/secret",
            "https://pic1.zhimg.com/photo", "javascript:alert(1)", "data:image/png;base64,xxx"
        ).forEach { assertNull(it, XhsNote.photoUrl(it)) }
        assertNull(AnswerClip.photoUrl(first))
    }

    private fun image(text: String) = XhsWeb.Image(
        temp.newFile().apply { writeText(text) }, "image/jpeg"
    )

    @Test fun exportKeepsPhotoOrderAndTextOnlyOnceWithoutFetchesOrPrivateMetadata() {
        val clip = XhsNote.from(record)
        val out = ByteArrayOutputStream()
        val files = mapOf(first to image("A"), second to image("B"))
        val missing = XhsWeb.write(clip, XhsOptions.all(clip), files, out)
        assertTrue(missing.isEmpty())
        val raw = out.toString("UTF-8")
        val doc = Jsoup.parse(raw)
        assertEquals(listOf("A", "B", "A"), doc.select(".roll figure img").map {
            String(Base64.getDecoder().decode(it.attr("src").substringAfter(',')))
        })
        assertTrue(doc.select("script,iframe,form,link,object,video,audio,img[src^=http]").isEmpty())
        assertEquals(clip.title, doc.select("h1").single().text())
        assertEquals(clip.text, doc.select("main p").single().wholeText())
        assertEquals(clip.author, doc.select("header b").single().text())
        assertEquals(note.sourceUrl, doc.select("footer a").single().attr("href"))
        assertFalse(doc.select("header").text().contains("节选"))
        assertTrue(raw.contains("scroll-snap-type:x mandatory"))
        assertTrue(raw.contains("55vh"))
        assertTrue(raw.contains("max(55vh,min(75vw,220px))"))
        assertTrue(raw.contains("object-fit:contain"))
        assertTrue(raw.contains("prefers-color-scheme:dark"))
        assertTrue(raw.contains("default-src 'none'"))
        assertTrue(raw.indexOf("</section>") < raw.indexOf("<main>"))
        listOf("xhscdn.com", "do-not-export", "xsec_token", "example-private", "密评")
            .forEach { assertFalse(raw.contains(it)) }
    }

    @Test fun chooseNoncontiguousPositionsInReverseOrderAndOmitPrivateBody() {
        val clip = XhsNote.from(record)
        val selection = XhsOptions(linkedSetOf(2, 1), false, XhsQuality.COMPACT)
        val out = ByteArrayOutputStream()
        assertEquals(listOf(1, 2), selection.positions(clip))
        assertEquals(listOf(1), XhsWeb.write(clip, selection, mapOf(first to image("A")), out))
        val doc = Jsoup.parse(out.toString("UTF-8"))
        assertEquals(listOf("1 / 2", "2 / 2"), doc.select(".count").eachText())
        assertEquals("原笔记第 2 张图未加载", doc.select("#pic1 .missing").text())
        assertEquals(1, doc.select("#pic2 img").size)
        assertTrue(doc.select("header").text().contains("节选"))
        assertFalse(doc.text().contains("段落一"))
        assertTrue(doc.select("#pic1 nav a[href=#pic2]").isNotEmpty())
        assertTrue(doc.select("#pic2 nav a[href=#pic1]").isNotEmpty())
    }

    @Test fun textOnlyAndEmptySelectionsAreDistinct() {
        val clip = XhsNote.from(record)
        val options = XhsOptions(emptySet(), true, XhsQuality.ORIGINAL)
        val out = ByteArrayOutputStream()
        XhsWeb.write(clip, options, emptyMap(), out)
        val doc = Jsoup.parse(out.toString("UTF-8"))
        assertTrue(doc.select("img,figure,section").isEmpty())
        assertTrue(doc.text().contains("段落一"))
        assertFalse(options.copy(includeText = false).validFor(clip))
        assertFalse(options.validFor(clip.copy(text = "")))
    }

    @Test fun sizingNeverUpscalesOrFlattensLongScreenshots() {
        for (q in XhsQuality.entries) {
            assertEquals(320 to 220, q.size(320, 220))
            for ((w, h) in listOf(1024 to 9800, 8000 to 6000, 1080 to 80000, 20000 to 500)) {
                val (x, y) = q.size(w, h)
                assertTrue(x in 1..q.maxWidth && y in 1..12_288)
                assertTrue(x.toLong() * y <= q.maxPixels)
                assertEquals(w.toDouble() / h, x.toDouble() / y, w.toDouble() / h * .05)
            }
        }
        val title = "../坏文件名?*<:|" + "😀".repeat(100)
        val file = XhsNote.from(record.copy(title = title)).filename
        assertFalse(file.startsWith("."))
        assertTrue(file.endsWith(".html"))
        assertTrue(file.toByteArray().size <= 200)
        assertFalse(file.contains('/'))
    }
}
