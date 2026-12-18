package com.melonhu.indexrecord.nas

import org.junit.Test
import org.junit.Assert.*
import kotlinx.coroutines.runBlocking

class PruneSafetyTest {
    @Test fun missingArchiveMustKeepWholeBatch() = runBlocking {
        val cfg = NasConfigSnapshot(enabled=true, lanBaseUrl="http://192.168.1.9:8787", bearerToken="irnas_test")
        val cap = NasCapabilities("1.0.0", 1, 1, setOf("TEXT_EXACT"), true, false, NasResolvedEndpoint.Route.LAN, cfg.lanBaseUrl, 5L)
        for (count in listOf(21, 202, 401, 402)) {
            val lost = when(count) { 21 -> "20"; 202 -> "201"; else -> "none" }
            val deleted = mutableListOf<Long>()
            val checked = mutableListOf<String>()
            NasSyncManager.executePruneColdRecords(cfg, (1..count).map{PruneCandidate(it.toLong(),"zhihu",it.toString(),1L)},30,
                {cap}, {_,pairs ->
                    require(pairs.size<=200)
                    checked.addAll(pairs.map{it.platformId})
                    val (missing,ok)=pairs.partition{it.platformId==lost}
                    if (count==402) NasVerifyResponse(true,emptyList(),emptyList()) else NasVerifyResponse(missing.isEmpty(),ok.map{"zhihu:"+it.platformId},missing.map{"zhihu:"+it.platformId})
                }, {deleted.addAll(it)})
            if (count==401) {
                assertEquals((1..count).map { it.toString() },checked)
                assertEquals((1..count).map { it.toLong() },deleted)
            } else assertTrue("checked=$checked missing=$lost deleted=$deleted",deleted.isEmpty())
        }
    }
}
