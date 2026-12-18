package com.melonhu.indexrecord.parser.zhihu

import com.google.gson.JsonParser
import com.melonhu.indexrecord.data.model.RawData
import com.melonhu.indexrecord.parser.ParseResult
import com.melonhu.indexrecord.parser.ParserRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ZhihuAnswerParserTest {

    @Test
    fun appviewPaidAnswerExtractsPaidInfoContent() {
        val url = "https://www.zhihu.com/appview/v2/answer/2045931031727796871"
        val html = """
            <!doctype html><html><body>
            <script id="js-initialData" type="text/json">
            {
              "initialState": {
                "answers": {
                  "2045931031727796871": {
                    "id": "2045931031727796871",
                    "answerType": "paid",
                    "content": "",
                    "paidInfo": {
                      "content": "<p>我是工地上的水鬼。</p>\n<p>那天，工头开价上来 10 万，上不来 150 万捞钻头。</p>",
                      "hasPurchased": false,
                      "isOfficial": true,
                      "type": "paid_column"
                    },
                    "author": "guai-qi-yi-wen-lu",
                    "question": {
                      "id": "618464171",
                      "title": "有哪些超级好看的悬疑故事？"
                    },
                    "voteupCount": 2146,
                    "commentCount": 56,
                    "createdTime": 1780567969,
                    "updatedTime": 1780567970,
                    "ipInfo": "北京"
                  }
                },
                "user": {
                  "guai-qi-yi-wen-lu": {
                    "id": "0cef05dcc5f645abc336656a08fd659d",
                    "name": "怪奇异闻录",
                    "avatarUrl": "https://picx.zhimg.com/avatar.jpg",
                    "headline": ""
                  }
                }
              }
            }
            </script>
            </body></html>
        """.trimIndent()

        val raw = RawData(url = "$url?omni=1", json = html, hostApp = "com.zhihu.android", timestamp = 1796362249693L)
        val result = ParserRegistry.parseResult(raw, url)
        assertTrue(result is ParseResult.Success)
        val record = (result as ParseResult.Success).records.single()

        assertEquals("zhihu_answer_2045931031727796871", record.platformId)
        assertEquals("zhihu_question_618464171", record.parentId)
        assertEquals("有哪些超级好看的悬疑故事？", record.title)
        assertEquals("怪奇异闻录", record.authorName)
        assertTrue(record.content.contains("我是工地上的水鬼。"))
        assertTrue(record.content.contains("那天，工头开价上来 10 万，上不来 150 万捞钻头。"))
        val extra = JsonParser.parseString(record.extraMetadata).asJsonObject
        assertEquals("618464171", extra.get("question_id").asString)
        assertEquals(2146, extra.get("voteup_count").asInt)
    }

    @Test
    fun appviewNormalAnswerStillPrefersContent() {
        val url = "https://www.zhihu.com/appview/v2/answer/100"
        val html = """
            <script id="js-initialData" type="text/json">
            {
              "initialState": {
                "answers": {
                  "100": {
                    "id": "100",
                    "content": "<p>普通回答正文</p>",
                    "paidInfo": { "content": "<p>不应覆盖正文</p>" },
                    "question": { "id": "1", "title": "问题" }
                  }
                }
              }
            }
            </script>
        """.trimIndent()

        val record = ZhihuAnswerParser.parse(RawData(url = url, json = html, hostApp = "com.zhihu.android"), url).single()
        assertEquals("普通回答正文", record.content)
        assertEquals("zhihu_question_1", record.parentId)
    }

    @Test
    fun appviewAnswerHandlesNullTimestampsAndBlankQuestionIdSafely() {
        val url = "https://www.zhihu.com/appview/v2/answer/200"
        val html = """
            <script id="js-initialData" type="text/json">
            {
              "initialState": {
                "answers": {
                  "200": {
                    "id": "200",
                    "content": "<p>时间戳为空的回答</p>",
                    "question": { "id": "", "title": "无问题ID" },
                    "createdTime": null,
                    "updatedTime": null,
                    "voteupCount": null
                  }
                }
              }
            }
            </script>
        """.trimIndent()
        val raw = RawData(url = url, json = html, hostApp = "com.zhihu.android", timestamp = 1797500123456L)
        val record = ZhihuAnswerParser.parse(raw, url).single()
        assertEquals("zhihu_answer_200", record.platformId)
        assertEquals("", record.parentId)
        assertEquals(1797500123456L, record.publishTime)
        assertEquals("时间戳为空的回答", record.content)
        val extra = JsonParser.parseString(record.extraMetadata).asJsonObject
        assertTrue(!extra.has("created") && !extra.has("updated") && !extra.has("voteup_count"))
    }

    @Test
    fun jsonV4PaidAnswerExtractsPaidInfoContent() {
        val url = "https://www.zhihu.com/api/v4/answers/2045931031727796871"
        val json = """
            {
              "id": "2045931031727796871",
              "answer_type": "paid",
              "content": "",
              "paid_info": {
                "content": "<p>试读段落一</p><p>试读段落二</p>",
                "has_purchased": false,
                "type": "paid_column"
              },
              "author": {
                "id": "0cef05dcc5f645abc336656a08fd659d",
                "name": "怪奇异闻录"
              },
              "question": {
                "id": "618464171",
                "title": "有哪些超级好看的悬疑故事？"
              }
            }
        """.trimIndent()

        val record = ZhihuAnswerParser.parse(RawData(url = url, json = json, hostApp = "com.zhihu.android"), url).single()
        assertTrue(record.content.contains("试读段落一"))
        assertTrue(record.content.contains("试读段落二"))
    }

    @Test
    fun apiZhihuComV4AnswerUrlIsMatchedAndParsed() {
        val url = "https://api.zhihu.com/v4/answers/2116227615560299565"
        val json = """
            {
              "id": "2116227615560299565",
              "content": "<p>通过 api.zhihu.com/v4/answers 返回的正文</p>",
              "author": {
                "id": "author-1",
                "name": "测试答主"
              },
              "question": {
                "id": "999001",
                "title": "测试问题标题"
              },
              "voteup_count": 42
            }
        """.trimIndent()
        val raw = RawData(url = "$url?include=content", json = json, hostApp = "com.zhihu.android", timestamp = 1797500000000L)
        val result = ParserRegistry.parseResult(raw, url)
        assertTrue(result is ParseResult.Success)
        val record = (result as ParseResult.Success).records.single()
        assertEquals("zhihu_answer_2116227615560299565", record.platformId)
        assertEquals("zhihu_question_999001", record.parentId)
        assertEquals("测试问题标题", record.title)
        assertEquals("测试答主", record.authorName)
        assertTrue(record.content.contains("api.zhihu.com/v4/answers"))
    }

    @Test
    fun apiZhihuComV4AnswerMetadataWithoutContentDoesNotOverwriteBlank() {
        val url = "https://api.zhihu.com/v4/answers/2116227615560299565"
        val json = """{"id":"2116227615560299565","voteup_count":12,"author":null,"question":null}"""
        val raw = RawData(url = url, json = json, hostApp = "com.zhihu.android")
        val result = ParserRegistry.parseResult(raw, url)
        assertTrue(result is ParseResult.Success)
        assertTrue(result.records.isEmpty())
    }

    @Test
    fun emptyOrNonHtmlAppviewResponseConsumesRawInsteadOfRetryingForever() {
        val url = "https://www.zhihu.com/appview/v2/answer/2113340839921506051"
        val emptyResult = ParserRegistry.parseResult(RawData(url = url, json = "", hostApp = "com.zhihu.android"), url)
        assertTrue(emptyResult is ParseResult.Ignored)
        assertTrue(emptyResult.consumeRaw)

        val plainResult = ParserRegistry.parseResult(RawData(url = url, json = "not html", hostApp = "com.zhihu.android"), url)
        assertTrue(plainResult is ParseResult.Ignored)
        assertTrue(plainResult.consumeRaw)
    }
}
