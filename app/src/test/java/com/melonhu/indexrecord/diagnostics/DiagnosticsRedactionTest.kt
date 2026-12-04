package com.melonhu.indexrecord.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticsRedactionTest {

    @Test
    fun urlDropsQueryAndFragment() {
        val redacted = DiagnosticsRedaction.url(
            "https://www.zhihu.com/question/123456/answer/987654321?utm_source=feed&token=abc#comment"
        )
        assertFalse(redacted.contains("utm_source"))
        assertFalse(redacted.contains("token"))
        assertFalse(redacted.contains("#comment"))
        assertEquals("https://www.zhihu.com/question/#/answer/#", redacted)
    }

    @Test
    fun urlKeepsSemanticSegments() {
        val redacted = DiagnosticsRedaction.url("https://www.douban.com/group/topic/301234567/")
        // group、topic 这类段是接口语义的一部分，保留才能定位到解析器；
        // 纯数字段的帖子 ID 必须换掉。
        assertEquals("https://www.douban.com/group/topic/#", redacted)
    }

    @Test
    fun urlMasksLongTokenWithDigits() {
        val redacted = DiagnosticsRedaction.url("https://x.com/i/api/graphql/AbC123dEf456GhI789/post")
        assertTrue(redacted.endsWith("/graphql/#"))
        assertFalse(redacted.contains("AbC123dEf456GhI789"))
    }

    @Test
    fun urlCapsSegmentCount() {
        val redacted = DiagnosticsRedaction.url(
            "https://example.com/a/b/c/d/e/f/g/h",
            maxSegments = 3
        )
        assertEquals("https://example.com/a/b/c", redacted)
    }

    @Test
    fun urlHandlesNonStandardInput() {
        assertEquals("", DiagnosticsRedaction.url("   "))
        assertEquals(
            "content://provider/raw_payload/abc",
            DiagnosticsRedaction.url("content://provider/raw_payload/abc")
        )
    }

    @Test
    fun messageRemovesLinksEmailsAndLongIds() {
        val redacted = DiagnosticsRedaction.message(
            "failed to decode https://www.zhihu.com/api/v4/answers/123456789 for user@example.com id=98765432"
        )
        assertFalse(redacted.contains("zhihu.com"))
        assertFalse(redacted.contains("user@example.com"))
        assertFalse(redacted.contains("123456789"))
        assertTrue(redacted.contains("[url]"))
        assertTrue(redacted.contains("[email]"))
    }

    @Test
    fun messageCollapsesWhitespaceAndTruncates() {
        val redacted = DiagnosticsRedaction.message("line1\n\n   line2\t\tline3", maxLength = 40)
        assertEquals("line1 line2 line3", redacted)
        assertEquals("#abcdef", DiagnosticsRedaction.message("0123456789abcdef", maxLength = 10))
    }

    @Test
    fun truncateKeepsSurrogatePairsIntact() {
        val emoji = "😀".repeat(6)
        val truncated = DiagnosticsRedaction.truncate(emoji, 5)
        assertEquals(4, truncated.length)
        assertFalse(Character.isHighSurrogate(truncated.last()))
    }

    @Test
    fun codecRejectsUnknownEnvelope() {
        // 编解码层不应该把「版本对不上」当成崩溃理由，直接丢弃即可。
        assertNull(DiagnosticsCodec.decode("{\"v\":99,\"k\":\"recv\",\"t\":1,\"h\":\"x\"}"))
        assertNull(DiagnosticsCodec.decode("not json at all"))
        assertNull(DiagnosticsCodec.decode(""))
    }
}
