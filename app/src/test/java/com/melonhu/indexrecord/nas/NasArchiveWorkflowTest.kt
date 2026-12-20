package com.melonhu.indexrecord.nas

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.melonhu.indexrecord.data.model.MyObjectBox
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.logic.toExportRecord
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class NasArchiveWorkflowTest {
    @get:Rule val temp = TemporaryFolder()
    private val record = UniversalRecord(
        platform = "stage1st", platformId = "stage1st_comment_17_7",
        recordType = "comment", content = "第七楼", captureTime = 45_000L
    )
    private val first = NasArchiveIdentity("39fc016b-fd0f-446a-8c13-875a76f0565d", 42, 1, 0)
    private val replacement = NasArchiveIdentity("0e1fb842-ea92-46d2-8728-258705f87342", 1, 0, 0)
    private fun NasArchiveIdentity.json() = JsonObject().apply {
        addProperty("archiveId", id)
        addProperty("archiveGeneration", generation)
        addProperty("recordsCount", records)
        addProperty("snapshotsCount", snapshots)
        addProperty("version", "1.4.0")
        addProperty("contentVerification", 1)
        addProperty("verifyBatchLimit", 1000)
    }

    @Test fun oldCursorUpgradeSwitchCancelAndRejectStalePreviewOnHttp() = runBlocking {
        val actual = AtomicReference(first)
        val sent = AtomicInteger()
        val checks = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath
            val source = actual.get()
            val response = source.json()
            var code = 200
            if (path.endsWith("/verify-content") || path.endsWith("/push")) {
                if (request.header("X-Archive-Id") != source.id ||
                    request.header("X-Archive-Min-Generation")?.toLongOrNull() != source.generation) code = 409
            }
            if (path.endsWith("/verify-content") && code == 200) {
                checks.incrementAndGet()
                response.addProperty("ok", true)
                response.addProperty("version", 1)
                val payload = Buffer().also { request.body!!.writeTo(it) }
                val body = JsonParser.parseString(payload.readUtf8()).asJsonObject
                if (body.getAsJsonArray("identities").size() != 1 || body.has("records")) code = 422
                response.add("digests", JsonArray().apply { add(NasArchiveIntegrity.recordDigest(record)) })
            }
            if (path.endsWith("/push")) {
                if (code == 200) sent.incrementAndGet()
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code)
                .message("fixture").body(response.toString().toResponseBody()).build()
        }.build()
        try {
            val cfg = NasConfigSnapshot(enabled = true, wanBaseUrl = "https://example.org",
                bearerToken = "test-only")
            val gate = NasArchiveBinding(File(temp.root, "archive.json"))
            val api = NasApiClient(syncClient = client, searchClient = client, binding = gate)
            val flow = NasArchiveWorkflow(gate, api) { cfg }
            val file = File(temp.root, "old.json")
            val ledger = NasSyncStateStore(file)
            val key = NasSyncCursorState.recordKey(record.platform, record.platformId)
            ledger.recordAcked(listOf(key), emptyList(), record.captureTime,
                recordCaptureTimes = mapOf(key to record.captureTime))
            fun install(plan: NasArchivePlan) {
                gate.rebind(cfg, plan.diff.target) { ledger.replaceVerified(plan.confirmed) }
            }
            MyObjectBox.builder().directory(temp.newFolder()).build().use { db ->
                db.boxFor(UniversalRecord::class.java).put(record)
                flow.beforeSync(cfg, ledger, db, {}) { install(it) }
                assertEquals(1, checks.get())
                assertEquals(first, gate.requireWrite(cfg))
                assertFalse(ledger.load().needsSync(record))
                actual.set(replacement)
                // A swap after a successful probe is still caught by the receiving endpoint.
                val raced = runCatching { api.pushBatch(cfg, listOf(record.toExportRecord()), emptyList()) }
                assertTrue(raced.exceptionOrNull() is NasArchiveHoldException)
                val paused = runCatching { flow.beforeSync(cfg, ledger, db, {}) { install(it) } }
                assertTrue(paused.exceptionOrNull() is NasArchiveHoldException)
                assertEquals(ArchiveCondition.CHANGED, gate.state.value.condition)
                val diff = flow.compare(cfg, ledger, db, false, {}) { install(it) }
                assertEquals(1L, diff.missingRecords)
                assertEquals(1, checks.get())
                flow.dismiss()
                assertTrue(runCatching { flow.confirm(cfg, diff) { install(it) } }.isFailure)
                val stale = flow.compare(cfg, ledger, db, false, {}) { install(it) }
                actual.set(first)
                assertTrue(runCatching { flow.confirm(cfg, stale) { install(it) } }.isFailure)
                assertTrue(ledger.load().ackedRecords.containsKey(key))
                actual.set(replacement)
                val choice = flow.compare(cfg, ledger, db, false, {}) { install(it) }
                flow.confirm(cfg, choice) { install(it) }
                assertEquals(0, sent.get())
                assertEquals(replacement, gate.requireWrite(cfg))
                assertTrue(ledger.load().needsSync(record))
                assertTrue(NasSyncStateStore(file).load().needsSync(record))
            }
        } finally {
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }
}
