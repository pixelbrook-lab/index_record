package com.melonhu.indexrecord.ui.research

import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test

class ResearchModelsTest {
    @Test
    fun sourceAndProjectKeepCanonicalTargetAndCaptureTime() {
        val row = JsonParser.parseString("""
            {"repo":"example/project","url":"https://github.com/example/project",
             "state":"deployed","purpose":"归档测试","firstSeen":1600000000000,
             "lastSeen":1800000000000,"sourceCount":7,"sources":[
                {"id":42,"platform":"twitter","platformId":"twitter_status_120",
                 "title":"归档","excerpt":"使用体验","author":"作者","captureTime":1700000000000}]}
        """).asJsonObject
        val item = ResearchJson.project(row)
        assertEquals("deployed", item.state)
        assertEquals(7, item.sourceCount)
        assertEquals(1, item.sources.size)
        val ref = item.sources.single()
        assertEquals("twitter_status_120", ref.platformId)
        assertEquals(1_700_000_000_000L, ref.captureTime)
        assertTrue(ref.canOpen)
        assertFalse(ResearchJson.source(JsonParser.parseString("""{"id":99}""").asJsonObject).canOpen)
        assertEquals(setOf("none","try","deployed","using","retired","alternative"),
            ProjectState.entries.map { it.wire }.toSet())
        assertEquals(setOf("github","code","docker","model","paper","file","cloud","video","web"),
            AssetCategory.entries.map { it.wire }.toSet())
    }

    @Test
    fun folderIsPrivateByDefaultAndUsesExplicitGrantChanges() {
        val old = ResearchJson.folder(JsonParser.parseString(
            """{"id":4200000000,"name":"资料库","keyword":"模型","pinned":1}"""
        ).asJsonObject)
        assertFalse(old.mcpAllowed)
        val grant = ResearchJson.upsert(old, "  新名称  ", "模型，部署", true)
        assertEquals("新名称", grant.str("name"))
        assertEquals(4_200_000_000L, grant["id"].asLong)
        assertTrue(grant.flag("mcpAllowed"))
        val current = ResearchJson.folder(grant)
        assertTrue(current.mcpAllowed)
        // A concurrent revocation from the Web must survive an unrelated rename.
        assertFalse(ResearchJson.upsert(current, "专题改名", "模型", true).has("mcpAllowed"))
        val revoke = ResearchJson.upsert(current, "专题改名", "模型", false)
        assertTrue(revoke.has("mcpAllowed"))
        assertFalse(revoke.flag("mcpAllowed"))
        val newFolder = ResearchJson.upsert(null, "日常", "", false)
        assertFalse(newFolder.has("id"))
        assertFalse(newFolder.flag("mcpAllowed"))
    }

    @Test
    fun keywordAndRoleRulesMatchTheServer() {
        assertTrue(ResearchJson.validKeywords("  "))
        assertTrue(ResearchJson.validKeywords("a、b，c,d,e，a"))
        assertFalse(ResearchJson.validKeywords("一，二，三，四，五，六"))
        assertFalse(ResearchJson.validKeywords(",,、，"))
        assertFalse(ResearchJson.validKeywords("a".repeat(121)))
        val command = ResearchJson.pin("stage1st","stage1st_comment_1_2",true)
        assertEquals("stage1st_comment_1_2",command.str("platformId"))
        assertTrue(command.flag("pinned"))
        assertTrue(runCatching { ResearchJson.pin("", "stage1st_comment_1_2", true) }.isFailure)
    }

    @Test
    fun externalLinksRequireAnUnambiguousWebTarget() {
        val safe = "https://example.org/资料?id=42"
        assertEquals(safe, ResearchJson.browserUrl(safe))
        listOf("", "content://name/file","javascript:alert(1)","intent://open",
            "https://foo@example.org/path","https:///relative","https://example.org/\nunsafe")
            .forEach { assertNull(ResearchJson.browserUrl(it)) }
    }

    @Test
    fun annualHighlightsAreRowObjectsWithEventCounts() {
        val report = JsonParser.parseString("""
            {"months":[{"month":11,"captures":3,"activeOpens":2,"highlights":[
              {"platform":"zhihu","platformId":"zhihu_question_99","opens":2,"days":1}
            ]}]}
        """).asJsonObject
        val nov = report.rows("months").single()
        assertEquals(3, nov.num("captures"))
        assertEquals(2, nov.num("activeOpens"))
        val active = ResearchJson.source(nov.rows("highlights").single())
        assertEquals(2, active.opens)
        assertEquals(1, active.days)
    }
}
