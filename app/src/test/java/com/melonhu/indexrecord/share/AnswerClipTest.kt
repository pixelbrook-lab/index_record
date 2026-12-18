package com.melonhu.indexrecord.share

import com.google.gson.JsonObject
import com.melonhu.indexrecord.data.model.UniversalRecord
import org.junit.Assert.*
import org.junit.Test

class AnswerClipTest {
    private fun capture(body:String, expand:Boolean=false) = AnswerClip.parse(AnswerClip.compress(JsonObject().apply{
        addProperty("body",body);addProperty("title","纸张与印刷 - 知乎");addProperty("author","示例作者")
        addProperty("source","https://www.zhihu.com/question/3/answer/918?private=abc")
        addProperty("expand",expand)
    }.toString()),true)

    @Test fun oneAnswerKeepsStructuredBodyOnly(){
        val answer=capture("""<header>去掉顶栏</header><h2>分节标题</h2><p>一段<strong>重要</strong>文字</p>
            <blockquote><p>引自资料</p></blockquote><figure><img data-original="https://pic1.zhimg.com/a.jpg"><figcaption>插图</figcaption></figure>
            <pre><code>val total = 4</code></pre><button>收藏</button><div class="Comments">回复区</div><script>alert(1)</script>""")
        assertEquals("纸张与印刷",answer.title)
        assertEquals("https://www.zhihu.com/answer/918",answer.source)
        assertEquals("示例作者",answer.author)
        assertEquals("https://pic1.zhimg.com/a.jpg",answer.photos.single().url)
        val text=answer.blocks.filterIsInstance<AnswerClip.Paragraph>()
        assertTrue(text.any { it.kind==AnswerClip.Kind.HEADING })
        assertTrue(text.any { it.kind==AnswerClip.Kind.QUOTE })
        assertTrue(text.any { it.kind==AnswerClip.Kind.CODE })
        assertTrue(text.flatMap { it.runs }.any { it.bold && "重要" in it.value })
        val all=text.joinToString { it.runs.joinToString { r->r.value } }
        listOf("去掉顶栏","回复区","alert","收藏").forEach{assertFalse(it in all)}
    }

    @Test fun invalidAndTruncatedInputsDoNotBecomeArticles(){
        assertTrue(runCatching{capture("摘要",true)}.isFailure)
        assertTrue(runCatching{capture("<button>继续</button>")}.isFailure)
        assertTrue(runCatching{AnswerClip.parse(byteArrayOf(1,2,3),true)}.isFailure)
        assertTrue(runCatching{AnswerClip.compress("a".repeat(AnswerClip.MAX_BYTES+1))}.isFailure)
    }

    @Test fun downsamplingAlwaysStartsAtOneAndLimitsLongImages() {
        assertEquals(1,AnswerClip.sampleSize(1280,640))
        assertEquals(2,AnswerClip.sampleSize(2000,1000))
        val factor=AnswerClip.sampleSize(3200,24000)
        assertTrue(factor>0 && (factor and (factor-1))==0)
        assertTrue(3200L/factor*(24000/factor)<=3_200_000L)
        assertTrue(runCatching { AnswerClip.sampleSize(0,1) }.isFailure)
    }

    @Test fun imageFetchOnlyUsesTheZhihuCdn(){
        for(host in listOf("http://localhost/x","file:///data/foo","https://a.zhimg.com.fake.net/x",
                "https://zhimg.com@evil.org/x","https://foo:bar@pic1.zhimg.com/x","https://a.zhimg.com:8443/x")){
            assertNull(AnswerClip.photoUrl(host))
        }
        assertEquals("https://pic1.zhimg.com/a.jpg",AnswerClip.photoUrl("//pic1.zhimg.com/a.jpg#abc"))
    }

    @Test fun cachedAnswerDoesNotIncludePrivateMetadataOrComments(){
        val rec=UniversalRecord(platform="zhihu",platformId="zhihu_answer_22",recordType="answer",title="问/题:标题",
            authorName="笔名",content="## 第一章\n\n这是正文\n\n![图](https://pic1.zhimg.com/a.jpg)",contentFormat="markdown_math",
            extraMetadata="private-marker",sourceUrl="https://api.zhihu.com/answers/v2/22?key=private-marker")
        val raw=AnswerClip.bodyFromRecord(rec)
        assertFalse(raw.contains("private-marker"))
        val clip=AnswerClip.parse(AnswerClip.compress(raw),false)
        assertFalse(clip.fileName.contains("/"))
        assertEquals(1,clip.photos.size)
        assertTrue(runCatching{AnswerClip.bodyFromRecord(rec.copy(recordType="comment"))}.isFailure)
    }
}
