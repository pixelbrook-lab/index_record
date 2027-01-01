package com.melonhu.indexrecord.share

import com.melonhu.indexrecord.data.model.DetailRecord
import com.melonhu.indexrecord.data.model.RecordBodyFormat
import com.melonhu.indexrecord.data.model.UniversalRecord
import org.jsoup.Jsoup
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.time.ZoneId
import java.util.Base64

class ArchiveShareTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val utc = ZoneId.of("UTC")
    private val sampleCaptureMs = 1_736_950_200_000L // 2025-01-15 14:10 UTC
    private val samplePublishMs = 1_736_942_400_000L // 2025-01-15 12:00 UTC

    private fun renderHtml(
        doc: ArchiveShareDoc,
        images: Map<String, ArchiveEmbeddedImage> = emptyMap(),
        formulaRenderer: (String, Boolean) -> AnswerWeb.FormulaImage? = { _, _ -> null }
    ): Pair<String, ArchiveWebCounts> {
        val out = ByteArrayOutputStream()
        val counts = ArchiveShareWeb.write(
            doc = doc,
            images = images,
            out = out,
            zoneId = utc,
            formulaRenderer = formulaRenderer
        )
        return out.toString("UTF-8") to counts
    }

    private fun tempImage(name: String, bytes: ByteArray, mime: String = "image/jpeg"): ArchiveEmbeddedImage {
        val file = temp.newFile(name).apply { writeBytes(bytes) }
        return ArchiveEmbeddedImage(file = file, mime = mime, width = 800, height = 600)
    }

    @Test
    fun stage1stPostAndSingleFloorCleanHtmlAndSanitizeLinks() {
        val imgUrl = "https://img.stage1st.com/forum/202501/15/demo.jpg"
        val post = UniversalRecord(
            platform = "stage1st",
            recordType = "post",
            platformId = "stage1st_post_2201234",
            title = "S1 讨论帖 <测试>",
            authorName = "鹅厂路人",
            contentFormat = RecordBodyFormat.HTML.storageValue,
            content = """
                <header>顶部导航</header>
                <blockquote><p>引用前文内容</p></blockquote>
                <p>第一段正文 <strong>重点</strong></p>
                <p><a href="$imgUrl"><img src="$imgUrl" alt="现场配图"></a></p>
                <div class="Comments">不该出现的评论区</div>
                <div class="Recommendations">不该出现的推荐</div>
                <button>回复</button>
                <script>alert('xss')</script>
                <iframe src="https://evil.example/embed"></iframe>
            """.trimIndent(),
            sourceUrl = "https://bbs.saraba1st.com/2b/thread-2201234-1-1.html?sid=SECRET_SID&token=SECRET_TOK",
            captureTime = sampleCaptureMs,
            publishTime = samplePublishMs,
            extraMetadata = """{"tid":"2201234","forum_name":"外野","floor":1}"""
        )

        val doc = ArchiveShareDoc.fromRecord(post)
        assertEquals("Stage1st", doc.platformLabel)
        assertEquals("帖子", doc.typeLabel)
        assertEquals("第 1 楼", doc.floorLabel)
        assertEquals("https://bbs.saraba1st.com/2b/thread-2201234-1-1.html", doc.sourceUrl)
        assertEquals(listOf(imgUrl), doc.imageUrls)

        val imageBytes = "s1-jpeg-bytes".toByteArray()
        val (html, counts) = renderHtml(doc, mapOf(imgUrl to tempImage("s1.jpg", imageBytes)))
        assertEquals(1, counts.embedded)
        assertEquals(0, counts.totalMissing)

        val parsed = Jsoup.parse(html)
        assertEquals("S1 讨论帖 <测试>", parsed.select("h1").single().text())
        assertTrue(parsed.select("header .meta").text().contains("鹅厂路人"))
        assertTrue(parsed.select("header .kicker").text().contains("Stage1st"))
        assertTrue(parsed.select("header .meta").text().contains("2025-01-15 14:10"))
        assertEquals(
            "https://bbs.saraba1st.com/2b/thread-2201234-1-1.html",
            parsed.select("footer a").single().attr("href")
        )
        assertTrue(parsed.select("script,iframe,form,link,object,video,audio,img[src^=http]").isEmpty())
        listOf("顶部导航", "不该出现的评论区", "不该出现的推荐", "alert('xss')", "SECRET_SID", "SECRET_TOK", imgUrl)
            .forEach { forbidden -> assertFalse("Should not contain $forbidden", html.contains(forbidden)) }
        val encoded = parsed.select("figure img").single().attr("src").substringAfter("base64,")
        assertArrayEquals(imageBytes, Base64.getDecoder().decode(encoded))

        val reply = UniversalRecord(
            platform = "stage1st",
            recordType = "comment",
            platformId = "stage1st_comment_2201234_6001",
            parentId = "stage1st_post_2201234",
            title = "",
            authorName = "楼层坛友",
            contentFormat = RecordBodyFormat.HTML.storageValue,
            content = "<p>单层回复正文</p>",
            sourceUrl = "https://bbs.saraba1st.com/2b/forum.php?mod=redirect&goto=findpost&ptid=2201234&pid=6001&formhash=FH_SECRET&sid=S_SECRET",
            captureTime = sampleCaptureMs,
            extraMetadata = """{"tid":"2201234","pid":"6001","floor":42}"""
        )
        val replyDoc = ArchiveShareDoc.fromRecord(reply)
        assertEquals("第 42 楼", replyDoc.floorLabel)
        assertTrue(replyDoc.title.contains("第 42 楼"))
        assertEquals(
            "https://bbs.saraba1st.com/2b/forum.php?mod=redirect&goto=findpost&ptid=2201234&pid=6001",
            replyDoc.sourceUrl
        )
    }

    @Test
    fun ngaSingleFloorPreservesLouAndStripsAuthParams() {
        val attachUrl = "https://img.nga.cn/attachments/mon_202501/15/pic.png"
        val ngaReply = UniversalRecord(
            platform = "nga",
            recordType = "comment",
            platformId = "nga_comment_7788",
            parentId = "nga_post_39001",
            title = "",
            authorName = "NGA坛友",
            contentFormat = RecordBodyFormat.HTML.storageValue,
            content = """<blockquote>回复 楼主</blockquote><p>附上一张截图</p><p><img src="$attachUrl"/></p>""",
            sourceUrl = "https://ngabbs.com/read.php?tid=39001&pid=7788&ngaPassportCid=SECRET_CID&access_token=SECRET_AT&uid=99999&cookie=C_SECRET",
            captureTime = sampleCaptureMs,
            extraMetadata = """{"tid":"39001","pid":"7788","lou":15,"forum_name":"晴风村"}"""
        )

        val doc = ArchiveShareDoc.fromRecord(ngaReply)
        assertEquals("NGA", doc.platformLabel)
        assertEquals("第 15 楼", doc.floorLabel)
        assertEquals("https://ngabbs.com/read.php?tid=39001&pid=7788", doc.sourceUrl)
        assertEquals(listOf(attachUrl), doc.imageUrls)

        val (html, counts) = renderHtml(doc, emptyMap())
        assertEquals(0, counts.embedded)
        assertEquals(1, counts.missing)
        val parsed = Jsoup.parse(html)
        assertTrue(parsed.select("blockquote").text().contains("回复 楼主"))
        assertTrue(parsed.select(".missing-image").text().contains("配图未在本地缓存"))
        listOf("SECRET_CID", "SECRET_AT", "C_SECRET", attachUrl)
            .forEach { assertFalse(html.contains(it)) }
    }

    @Test
    fun tiebaMainFloorAndSubfloorPreserveTitleAndHidePrivateMetadata() {
        val imgUrl = "https://imgsa.baidu.com/forum/pic/item/tieba1.jpg"
        val floor = UniversalRecord(
            platform = "tieba",
            recordType = "floor",
            platformId = "tieba_post_999",
            parentId = "tieba_thread_123456",
            title = "",
            authorName = "吧友甲",
            contentFormat = RecordBodyFormat.MARKDOWN.storageValue,
            content = "这是第 8 楼内容\n\n![说明](<$imgUrl>)",
            sourceUrl = "https://tieba.baidu.com/p/123456?pid=999&bduss=SECRET_BDUSS&tbs=SECRET_TBS&from=share#999",
            captureTime = sampleCaptureMs,
            extraMetadata = """{"thread_id":"123456","thread_title":"游戏攻略汇总","floor":8,"ip_address":"上海私密IP","capture_url":"https://tiebac.baidu.com/c/f/pb/page?bduss=RAW_SECRET"}"""
        )

        val doc = ArchiveShareDoc.fromRecord(floor)
        assertEquals("贴吧", doc.platformLabel)
        assertEquals("楼层", doc.typeLabel)
        assertEquals("第 8 楼", doc.floorLabel)
        assertEquals("游戏攻略汇总（第 8 楼）", doc.title)
        assertEquals("https://tieba.baidu.com/p/123456?pid=999#999", doc.sourceUrl)

        val (html, counts) = renderHtml(doc, emptyMap())
        assertEquals(1, counts.missing)
        listOf("SECRET_BDUSS", "SECRET_TBS", "RAW_SECRET", "上海私密IP", "tiebac.baidu.com")
            .forEach { assertFalse("Leaked $it", html.contains(it)) }

        val subfloor = floor.copy(
            recordType = "comment",
            platformId = "tieba_post_1001",
            extraMetadata = """{"thread_id":"123456","thread_title":"游戏攻略汇总","floor":8,"sub_floor":2}"""
        )
        val subDoc = ArchiveShareDoc.fromRecord(subfloor)
        assertEquals("楼中楼", subDoc.typeLabel)
        assertEquals("第 8 楼 · 楼中楼 #2", subDoc.floorLabel)
    }

    @Test
    fun bilibiliOpusVideoAndCommentHandleExtraImagesAndGrpcSource() {
        val pic1 = "https://i0.hdslb.com/bfs/new_dyn/a.jpg"
        val pic2 = "https://i0.hdslb.com/bfs/new_dyn/b.png"
        val opus = UniversalRecord(
            platform = "bilibili",
            recordType = "opus",
            platformId = "bilibili_opus_11_100",
            title = "B站图文动态",
            authorName = "UP主",
            contentFormat = RecordBodyFormat.PLAIN_TEXT.storageValue,
            content = "第一行文字\n第二行文字",
            sourceUrl = "https://www.bilibili.com/opus/100?spm_id_from=333.999&vd_source=VD_SECRET&SESSDATA=SESS_SECRET&bili_jct=JCT_SECRET&buvid=BUVID_SECRET",
            captureTime = sampleCaptureMs,
            extraMetadata = """{"topic_type":11,"topic_id":"100","images":["$pic1","$pic2"]}"""
        )
        val opusDoc = ArchiveShareDoc.fromRecord(opus)
        assertEquals("Bilibili", opusDoc.platformLabel)
        assertEquals(listOf(pic1, pic2), opusDoc.imageUrls)
        assertEquals("https://www.bilibili.com/opus/100", opusDoc.sourceUrl)

        val video = UniversalRecord(
            platform = "bilibili",
            recordType = "video",
            platformId = "bilibili_video_170001",
            title = "视频简介",
            authorName = "UP主",
            contentFormat = RecordBodyFormat.PLAIN_TEXT.storageValue,
            content = "视频文字介绍",
            sourceUrl = "https://www.bilibili.com/video/BV1xx411c7mD?share_session_id=SH_SECRET&unique_k=UK_SECRET",
            captureTime = sampleCaptureMs,
            extraMetadata = """{"topic_type":1,"topic_id":"170001","cover":"https://i0.hdslb.com/cover.jpg"}"""
        )
        val videoDoc = ArchiveShareDoc.fromRecord(video)
        assertEquals(listOf("https://i0.hdslb.com/cover.jpg"), videoDoc.imageUrls)
        assertEquals("https://www.bilibili.com/video/BV1xx411c7mD", videoDoc.sourceUrl)

        val comment = UniversalRecord(
            platform = "bilibili",
            recordType = "comment",
            platformId = "bilibili_comment_1_170001_55",
            parentId = "bilibili_video_170001",
            title = "",
            authorName = "评论用户",
            contentFormat = RecordBodyFormat.PLAIN_TEXT.storageValue,
            content = "一条 B 站评论",
            sourceUrl = "https://grpc.biliapi.net/bilibili.main.community.reply.v1.Reply/MainList",
            captureTime = sampleCaptureMs,
            extraMetadata = """{"topic_type":1,"topic_id":"170001"}"""
        )
        val commentDoc = ArchiveShareDoc.fromRecord(comment)
        assertEquals("https://www.bilibili.com/video/av170001", commentDoc.sourceUrl)
        assertFalse(commentDoc.sourceUrl.contains("grpc.biliapi.net"))
    }

    @Test
    fun weiboStatusAndCommentAvoidAppSchemeAndStripTrackingParams() {
        val img = "https://wx1.sinaimg.cn/large/demo.jpg"
        val status = UniversalRecord(
            platform = "weibo",
            recordType = "status",
            platformId = "weibo_status_50001",
            title = "",
            authorName = "微博作者",
            contentFormat = RecordBodyFormat.MARKDOWN.storageValue,
            content = "今日随笔内容\n\n![]($img)",
            sourceUrl = "https://m.weibo.cn/detail/50001?gsid=GSID_SECRET&from=10E00&wm=3333&luicode=10000011",
            captureTime = sampleCaptureMs,
            extraMetadata = """{"app_scheme":"sinaweibo://detail/?mblogid=50001&id=50001","region_name":"北京私密定位","images":["$img"]}"""
        )
        val doc = ArchiveShareDoc.fromRecord(status)
        assertEquals("微博", doc.platformLabel)
        assertEquals("https://m.weibo.cn/detail/50001", doc.sourceUrl)
        assertEquals(listOf(img), doc.imageUrls)

        val (html, _) = renderHtml(doc, emptyMap())
        listOf("sinaweibo://", "GSID_SECRET", "北京私密定位", "luicode")
            .forEach { assertFalse("Should not contain $it", html.contains(it)) }

        val comment = UniversalRecord(
            platform = "weibo",
            recordType = "comment",
            platformId = "weibo_comment_888",
            parentId = "weibo_status_50001",
            authorName = "热评网友",
            contentFormat = RecordBodyFormat.PLAIN_TEXT.storageValue,
            content = "评论正文",
            sourceUrl = "https://m.weibo.cn/detail/50001?cid=888&gsid=GSID_SECRET&mark_id=M_SECRET",
            captureTime = sampleCaptureMs,
            extraMetadata = """{"status_id":"50001"}"""
        )
        val commentDoc = ArchiveShareDoc.fromRecord(comment)
        assertEquals("https://m.weibo.cn/detail/50001?cid=888", commentDoc.sourceUrl)
    }

    @Test
    fun historicalDetailRecordAndLegacyFormatHandleEdgeCasesGracefully() {
        val snapshot = DetailRecord(
            id = 0L,
            platform = "custom_forum",
            recordType = "history_item",
            platformId = "custom_1",
            title = "历史快照标题",
            content = "旧版本正文内容\n包含换行与 <尖括号>",
            authorName = "",
            sourceUrl = "",
            captureTime = 0L,
            publishTime = 0L,
            extraMetadata = "{broken-json",
            contentFormat = "legacy_unknown_format"
        )

        assertTrue(ArchiveShareDoc.hasShareableContent(snapshot))
        val doc = ArchiveShareDoc.fromRecord(snapshot)
        assertEquals("作者未知", doc.author)
        assertEquals("custom_forum", doc.platformLabel)
        assertEquals("", doc.sourceUrl)

        val (html, counts) = renderHtml(doc, emptyMap())
        assertEquals(0, counts.totalMissing)
        val parsed = Jsoup.parse(html)
        assertTrue(parsed.select("header .meta").text().contains("收录时间：未知"))
        assertFalse(html.contains("1970"))
        assertTrue(parsed.select("footer").text().contains("原始链接：未记录"))
        assertTrue(html.contains("&lt;尖括号&gt;"))

        val completelyEmpty = DetailRecord(
            platform = "tieba",
            recordType = "comment",
            platformId = "empty_1",
            title = "",
            content = "   "
        )
        assertFalse(ArchiveShareDoc.hasShareableContent(completelyEmpty))
        assertThrows(IllegalArgumentException::class.java) {
            ArchiveShareDoc.fromRecord(completelyEmpty)
        }
    }

    @Test
    fun markdownAstSanitizationBlocksXssUnsafeSchemesAndBidiOverrides() {
        val record = DetailRecord(
            platform = "zhihu",
            recordType = "article",
            platformId = "zhihu_article_77",
            title = "安全测试 <script>evil()</script> \u202E反转",
            authorName = "作者\"&'<>",
            contentFormat = RecordBodyFormat.MARKDOWN_MATH.storageValue,
            content = """
                ## 章节一

                普通段落包含 <script>alert(1)</script> 与 [恶意脚本](javascript:alert(1)) 以及 [本地文件](file:///etc/passwd) 和 [安全链接](https://example.com/post?id=42&token=SECRET&utm_source=ad)。

                ![本地穿越](file:///etc/passwd)

                ![相对路径](../secret.png)

                ```kotlin
                val s = "<script>ok</script>"
                ```

                ${"$$"}E = mc^2${"$$"}
            """.trimIndent(),
            sourceUrl = "https://zhuanlan.zhihu.com/p/77?xsec_token=SECRET&utm_medium=social",
            captureTime = sampleCaptureMs
        )

        val doc = ArchiveShareDoc.fromRecord(record)
        assertFalse(doc.title.contains('\u202E'))
        assertEquals("https://zhuanlan.zhihu.com/p/77", doc.sourceUrl)
        assertTrue(doc.imageUrls.isEmpty())
        assertEquals(2, doc.totalImageSlots)

        val (html, counts) = renderHtml(doc, emptyMap())
        assertEquals(2, counts.missing)
        assertEquals(1, counts.mathFallbacks)
        assertTrue(html.contains("default-src 'none'; img-src data:; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'"))
        assertTrue(html.contains("""<meta name="referrer" content="no-referrer">"""))

        val parsed = Jsoup.parse(html)
        assertTrue(parsed.select("script,iframe,object,embed,link,form,video,audio").isEmpty())
        assertEquals(0, parsed.select("a[href^=javascript],a[href^=file],a[href^=data]").size)
        assertTrue(parsed.select("main").text().contains("恶意脚本"))
        assertTrue(parsed.select("main").text().contains("本地文件"))
        assertEquals(2, parsed.select(".missing-image").size)
        assertTrue(html.contains("&lt;script&gt;alert(1)&lt;/script&gt;"))
        assertFalse(html.contains("SECRET"))
        assertFalse(html.contains("file:///etc/passwd"))
        assertFalse(html.contains("../secret.png"))
        assertTrue(parsed.select("pre code").text().contains("E = mc^2"))
    }

    @Test
    fun urlSanitizerStripsPrivateParamsAndRetainsSafeContentLocators() {
        assertEquals(
            "https://ngabbs.com/read.php?tid=123&pid=456",
            ArchiveUrlSanitizer.sanitize(
                "https://ngabbs.com/read.php?tid=123&pid=456&access_token=abc&auth=1&xAuth=2&cookie=c&session_id=s&utm_campaign=x"
            )
        )
        assertEquals(
            "https://tieba.baidu.com/p/888?pid=999#999",
            ArchiveUrlSanitizer.sanitize(
                "https://tieba.baidu.com/p/888?pid=999&BDUSS=secret&stoken=secret&share_id=1#999"
            )
        )
        // Fragment containing private token must be stripped.
        assertEquals(
            "https://example.com/view",
            ArchiveUrlSanitizer.sanitize(
                "https://example.com/view?id=10&payload=eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.signature12345#access_token=secret"
            )
        )
        // Dangerous schemes and credentials in URL must be rejected.
        listOf(
            "javascript:alert(1)",
            "data:text/html,<script>1</script>",
            "file:///etc/passwd",
            "sinaweibo://detail/?id=1",
            "https://user:pass@bbs.saraba1st.com/2b/thread-1-1-1.html",
            "https://example.com/a\nnewline"
        ).forEach { unsafe ->
            assertNull("Expected null for $unsafe", ArchiveUrlSanitizer.sanitize(unsafe))
        }
    }

    @Test
    fun trustedCachePathValidationBlocksTraversalOutsideRootAndOversizedFiles() {
        val trustedRoot = temp.newFolder("trusted_cache")
        val nested = File(trustedRoot, "sub").apply { mkdirs() }
        val validFile = File(nested, "ok.img").apply { writeBytes(ByteArray(128) { 1 }) }
        val emptyFile = File(trustedRoot, "empty.img").apply { writeBytes(ByteArray(0)) }
        val outsideFile = temp.newFile("outside_secret.img").apply { writeText("TOP_SECRET") }
        val traversalPath = File(trustedRoot, "../${outsideFile.name}")

        assertNotNull(ArchiveImagePolicy.validateTrustedFile(validFile, listOf(trustedRoot)))
        assertNull(ArchiveImagePolicy.validateTrustedFile(emptyFile, listOf(trustedRoot)))
        assertNull(ArchiveImagePolicy.validateTrustedFile(nested, listOf(trustedRoot)))
        assertNull(ArchiveImagePolicy.validateTrustedFile(outsideFile, listOf(trustedRoot)))
        assertNull(ArchiveImagePolicy.validateTrustedFile(traversalPath, listOf(trustedRoot)))
        assertNull(ArchiveImagePolicy.validateTrustedFile(validFile, listOf(trustedRoot), maxBytes = 64L))

        // Best-effort symlink check when host filesystem permits creating symbolic links.
        val symlink = File(trustedRoot, "escape_link.img").toPath()
        val createdLink = runCatching { Files.createSymbolicLink(symlink, outsideFile.toPath()) }.isSuccess
        if (createdLink) {
            assertNull(ArchiveImagePolicy.validateTrustedFile(symlink.toFile(), listOf(trustedRoot)))
        }
    }

    @Test
    fun imageDimensionAndSizePoliciesEnforceBoundsWithoutUpscaling() {
        assertEquals(640 to 480, ArchiveImagePolicy.computeTargetDimensions(640, 480))
        for ((w, h) in listOf(4000 to 3000, 1080 to 24000, 8000 to 500, 12000 to 12000)) {
            val (tw, th) = ArchiveImagePolicy.computeTargetDimensions(w, h)
            assertTrue(tw in 1..ArchiveImagePolicy.MAX_OUTPUT_WIDTH)
            assertTrue(th in 1..ArchiveImagePolicy.MAX_OUTPUT_HEIGHT)
            assertTrue(tw.toLong() * th.toLong() <= ArchiveImagePolicy.MAX_OUTPUT_PIXELS)
            assertEquals(w.toDouble() / h.toDouble(), tw.toDouble() / th.toDouble(), (w.toDouble() / h.toDouble()) * 0.05)
            val sample = ArchiveImagePolicy.computeSampleSize(w, h, tw, th)
            assertTrue(sample >= 1 && (sample and (sample - 1)) == 0)
        }
    }

    @Test
    fun prepareWithLookupEmbedsOnlyTrustedCacheAndMarksMissingTraversalAndOverLimit() {
        val trustedRoot = temp.newFolder("cache_root")
        val outputDir = temp.newFolder("share_out")
        val cachedPayload = "TRUSTED_LOCAL_PNG_DATA".toByteArray()
        val cachedFile = File(trustedRoot, "cached_1.img").apply { writeBytes(cachedPayload) }
        val outsideSecret = temp.newFile("secret_outside.img").apply { writeText("NEVER_EMBED_ME") }

        val urlHit = "https://img.nga.cn/attachments/hit.png"
        val urlTraversal = "https://img.nga.cn/attachments/evil.png"
        val urlMiss = "https://img.nga.cn/attachments/miss.png"

        val record = DetailRecord(
            platform = "nga",
            recordType = "post",
            platformId = "nga_post_10",
            title = "../危险标题?*<:|" + "😀".repeat(60),
            authorName = "测试作者",
            contentFormat = RecordBodyFormat.MARKDOWN.storageValue,
            content = "前文\n\n![图1]($urlHit)\n\n![图2]($urlTraversal)\n\n![图3]($urlMiss)\n\n后文",
            sourceUrl = "https://ngabbs.com/read.php?tid=10&token=SECRET",
            captureTime = sampleCaptureMs
        )

        val doc = ArchiveShareDoc.fromRecord(record)
        assertFalse(doc.fileName.startsWith("."))
        assertFalse(doc.fileName.contains("/"))
        assertFalse(doc.fileName.contains(".."))
        assertTrue(doc.fileName.endsWith(".html"))

        val ready = ArchiveShareFiles.prepareWithLookup(
            doc = doc,
            outputDir = outputDir,
            includeImages = true,
            trustedRoots = listOf(trustedRoot),
            lookupCachedFile = { key, _ ->
                when (key) {
                    urlHit -> cachedFile
                    urlTraversal -> File(trustedRoot, "../${outsideSecret.name}")
                    else -> null
                }
            },
            processImage = { source, dest, _ ->
                source.copyTo(dest, overwrite = true)
                ArchiveEmbeddedImage(dest, "image/png", width = 640, height = 480)
            },
            zoneId = utc
        )

        assertTrue(ready.file.isFile)
        assertEquals(1, ready.counts.embedded)
        assertEquals(2, ready.counts.missing)
        // Intermediate .work-* folder must be cleaned up.
        assertEquals(listOf(ready.file.name), outputDir.list()?.toList())

        val html = ready.file.readText(Charsets.UTF_8)
        val parsed = Jsoup.parse(html)
        assertEquals(1, parsed.select("figure img").size)
        assertEquals(2, parsed.select(".missing-image").size)
        val decoded = Base64.getDecoder().decode(parsed.select("figure img").single().attr("src").substringAfter("base64,"))
        assertArrayEquals(cachedPayload, decoded)
        assertFalse(html.contains("NEVER_EMBED_ME"))
        assertFalse(html.contains(urlHit))
        assertFalse(html.contains(cachedFile.absolutePath))

        // Over image count limit (MAX_IMAGES + 1 distinct URLs) must mark the extra image clearly.
        val manyImages = (1..(ArchiveShareDoc.MAX_IMAGES + 1))
            .joinToString("\n\n") { "![](https://img.stage1st.com/p$it.jpg)" }
        val overDoc = ArchiveShareDoc.fromRecord(
            DetailRecord(
                platform = "stage1st",
                recordType = "post",
                platformId = "stage1st_post_99",
                title = "多图测试",
                authorName = "作者",
                contentFormat = RecordBodyFormat.MARKDOWN.storageValue,
                content = manyImages,
                captureTime = sampleCaptureMs
            )
        )
        assertEquals(ArchiveShareDoc.MAX_IMAGES, overDoc.imageUrls.size)
        val (overHtml, overCounts) = renderHtml(overDoc, emptyMap())
        assertEquals(ArchiveShareDoc.MAX_IMAGES, overCounts.missing)
        assertEquals(1, overCounts.overLimit)
        assertTrue(overHtml.contains("超出单篇数量上限"))

        // Text-only mode (includeImages = false) skips cache embedding and keeps explicit missing markers.
        val textOnlyDir = temp.newFolder("share_text_only")
        val textOnlyReady = ArchiveShareFiles.prepareWithLookup(
            doc = doc,
            outputDir = textOnlyDir,
            includeImages = false,
            trustedRoots = listOf(trustedRoot),
            lookupCachedFile = { _, _ -> error("includeImages=false must not read cached files") },
            processImage = { _, _, _ -> error("includeImages=false must not process images") },
            zoneId = utc
        )
        assertEquals(0, textOnlyReady.counts.embedded)
        assertEquals(3, textOnlyReady.counts.missing)
    }

    @Test
    fun markdownThumbnailDoesNotLinkBackToRemoteOriginal() {
        val record = DetailRecord(
            platform = "nga", recordType = "comment", platformId = "nga_comment_7",
            contentFormat = "markdown",
            content = "[**![](https://images.example/preview.png)**](https://files.example/full?x=OPAQUE)\n\n" +
                "[项目说明](https://github.com/example/demo?ref=PRIVATE)"
        )
        val (html, counts) = renderHtml(ArchiveShareDoc.fromRecord(record))
        assertEquals(1, counts.missing)
        assertFalse(html.contains("images.example"))
        assertFalse(html.contains("files.example"))
        assertFalse(html.contains("OPAQUE"))
        assertFalse(html.contains("PRIVATE"))
        assertEquals("https://github.com/example/demo", Jsoup.parse(html).select("main a").single().attr("href"))
    }

    @Test
    fun signedImageKeysAndPlainTextLoginUrlsNeverLeakIntoTheDocument() {
        val post = DetailRecord(
            platform = "nga", recordType = "comment", platformId = "nga_comment_93",
            title = "https://ngabbs.com/read.php?tid=3&ssokey=NONCE_SECRET",
            content = """<p>先看 https://example.com/abc?first=SECRET_ONE&amp;second=SECRET_TWO#private</p>
                <p>Authorization: Bearer NOT_A_PUBLIC_VALUE</p>
                <p>Cookie: foo=abc; anything=PRIVATE</p>
                <a href="https://example.com/info?futureField=SECRET_THREE#ignored">点击查看</a>
                <img src="https://example.org/a.jpg?opaque=SECRET_FOUR" alt="示意"/>
                <p>结束</p>""",
            contentFormat = "html",
            sourceUrl = "https://ngabbs.com/read.php?tid=42&pid=93&unknown=SECRET_FIVE#SECRET_SIX",
            extraMetadata = """{"password":"SECRET_SEVEN","lou":7}"""
        )
        val doc = ArchiveShareDoc.fromRecord(post, historical = true)
        val url = doc.imageUrls.single()
        assertTrue(url.contains("SECRET_FOUR")) // cache lookup needs the original key
        val (result, _) = renderHtml(doc, mapOf(url to tempImage("pixels.jpg", byteArrayOf(1,2,3))))
        val html = Jsoup.parse(result)
        assertTrue(html.text().contains("历史快照"))
        assertTrue(html.text().contains("未核实"))
        assertTrue(html.text().contains("结束"))
        assertEquals("https://example.com/info", html.select("main a").single().attr("href"))
        assertEquals("https://ngabbs.com/read.php?tid=42&pid=93", html.select("footer a").single().attr("href"))
        listOf("SECRET", "NOT_A_PUBLIC_VALUE", "PRIVATE", "ssokey", "#ignored").forEach { privateText ->
            assertFalse(result.contains(privateText) || doc.fileName.contains(privateText))
        }
    }

    @Test
    fun archivedZhihuExcerptRetainsItsOwnIdentityAndNotice() {
        val snapshot = DetailRecord(
            platform = "zhihu", recordType = "answer", platformId = "zhihu_answer_345",
            content = "早期版本", captureTime = sampleCaptureMs, extraMetadata = """{"zhihu_body":"excerpt"}"""
        )
        val doc = ArchiveShareDoc.fromRecord(snapshot, historical = true)
        val (html, _) = renderHtml(doc)
        assertTrue(html.contains("历史快照"))
        assertTrue(html.contains("仅收录了回答摘要"))
        assertTrue(html.contains("早期版本"))
        assertTrue(html.contains("2025-01-15 14:10"))
        assertFalse(html.contains("分享全文"))
        val newer = snapshot.copy(content = "修改完的版本", extraMetadata = """{"zhihu_body":"partial"}""")
        assertTrue(renderHtml(ArchiveShareDoc.fromRecord(newer)).first.contains("未展开完整"))
        assertFalse(html.contains(newer.content))
    }
}
