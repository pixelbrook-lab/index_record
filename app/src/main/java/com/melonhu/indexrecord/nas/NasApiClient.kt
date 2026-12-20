package com.melonhu.indexrecord.nas

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.DiscussionFilter
import com.melonhu.indexrecord.data.model.DiscussionPage
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.logic.export.BackupArchiveFormat
import com.melonhu.indexrecord.logic.export.ExportRecord
import com.melonhu.indexrecord.logic.export.ExportSnapshot
import com.melonhu.indexrecord.search.HybridSearchOutput
import com.melonhu.indexrecord.search.MatchedOcrItem
import com.melonhu.indexrecord.search.MatchedVisualItem
import com.melonhu.indexrecord.search.SearchFilter
import com.melonhu.indexrecord.search.SearchFacets
import com.melonhu.indexrecord.search.SearchThread
import com.melonhu.indexrecord.search.SearchMatchSource
import com.melonhu.indexrecord.search.SearchResultItem
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream

internal data class NasCapabilities(
    val version: String,
    val protocolVersion: Int,
    val archiveVersion: Int,
    val searchSources: Set<String>,
    val mediaProxyEnabled: Boolean,
    val vectorReady: Boolean,
    val route: NasResolvedEndpoint.Route,
    val baseUrl: String,
    val latencyMs: Long,
    val contentVerification: Int = 0,
    val discussionTopology: Int = 0
)

internal data class NasPushResponse(
    val recordsInserted: Int,
    val recordsMerged: Int,
    val snapshotsInserted: Int,
    val ackedRecordKeys: List<String>,
    val ackedSnapshotKeys: List<String>,
    val serverTime: Long,
    val recordsRejected: List<Int> = emptyList(),
    val snapshotsRejected: List<Int> = emptyList()
)

internal data class NasVerifyResponse(
    val allPresent: Boolean,
    val found: List<String>,
    val missing: List<String>
)

internal data class NasRemoteDetail(
    val record: UniversalRecord,
    val relatedParent: UniversalRecord?,
    val comments: List<UniversalRecord>
)

internal sealed interface NasDetailFetchResult {
    data class Found(val detail: NasRemoteDetail) : NasDetailFetchResult
    data object NotFound : NasDetailFetchResult
    data class Error(val message: String, val cause: Throwable? = null) : NasDetailFetchResult
}

internal data class NasRemoteStatus(
    val version: String,
    val uptimeSeconds: Long,
    val overallStatus: String,
    val recordsCount: Int,
    val snapshotsCount: Int,
    val lastSyncAt: Long,
    val lastSyncDevice: String,
    val mediaEnabled: Boolean,
    val mediaTotal: Int,
    val mediaDone: Int,
    val mediaPending: Int,
    val mediaFailed: Int,
    val mediaGone: Int,
    val mediaBytes: Long,
    val ocrAvailable: Boolean,
    val ocrEnabled: Boolean,
    val ocrDone: Int,
    val ocrPending: Int,
    val ocrFailed: Int,
    val vectorProvider: String,
    val vectorModel: String,
    val vectorDimensions: Int,
    val vectorActiveChunks: Int,
    val vectorDone: Int,
    val vectorPending: Int,
    val vectorFailed: Int,
    val shadowActive: Boolean,
    val shadowProcessed: Int,
    val shadowTotal: Int,
    val shadowError: String,
    val totalDataBytes: Long,
    val diskFreeBytes: Long,
    val diskTotalBytes: Long,
    val diskFreePct: Double,
    val route: NasResolvedEndpoint.Route,
    val baseUrl: String,
    val latencyMs: Long,
    val mediaFailureSummary: String = ""
) {
    val totalFailedCount: Int
        get() = mediaFailed + ocrFailed + vectorFailed
}

internal data class NasRetryQueuesResponse(
    val mediaRetried: Int,
    val ocrRetried: Int,
    val vectorRetried: Int
) {
    val totalRetried: Int
        get() = mediaRetried + ocrRetried + vectorRetried
}

internal data class NasSearchExecution(
    val output: HybridSearchOutput,
    val serverLatencyMs: Long,
    val clientLatencyMs: Long,
    val embeddingModel: String
)

internal data class NasMediaUploadResult(
    val ok: Boolean,
    val revived: Boolean = false,
    val permanentRejection: Boolean = false,
    val sha256: String = "",
    val error: String = ""
)

internal class NasApiClient(
    private val resolver: NasEndpointResolver = NasEndpointResolver(),
    private val syncClient: OkHttpClient = OkHttpClient.Builder()
        .addNetworkInterceptor(NasTransportSecurityInterceptor)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(45, TimeUnit.SECONDS)
        .build(),
    private val mediaRelayClient: OkHttpClient = OkHttpClient.Builder()
        .addNetworkInterceptor(NasTransportSecurityInterceptor)
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build(),
    // Accommodates cold reload when NAS evicts idle SigLIP2 / Ollama embedding models while still failing fast offline
    private val searchClient: OkHttpClient = OkHttpClient.Builder()
        .addNetworkInterceptor(NasTransportSecurityInterceptor)
        .connectTimeout(3500, TimeUnit.MILLISECONDS)
        .readTimeout(15_000, TimeUnit.MILLISECONDS)
        .callTimeout(15_000, TimeUnit.MILLISECONDS)
        .build(),
    // Dedicated client with generous timeout for fetching large archived comment trees
    private val detailClient: OkHttpClient = OkHttpClient.Builder()
        .addNetworkInterceptor(NasTransportSecurityInterceptor)
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .build()
) {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    fun fetchCapabilities(config: NasConfigSnapshot, forceRefresh: Boolean = true): NasCapabilities {
        val endpoint = resolver.resolve(config, forceRefresh = forceRefresh)
            ?: throw IOException("NAS 地址未配置或公网地址未使用 HTTPS")
        val started = System.nanoTime()
        val req = Request.Builder()
            .url("${endpoint.baseUrl}/api/v1/capabilities")
            .header("Authorization", "Bearer ${config.bearerToken}")
            .get()
            .build()
        syncClient.newCall(req).execute().use { resp ->
            val bodyStr = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("NAS 鉴权或连接失败 (HTTP ${resp.code}): ${extractError(bodyStr)}")
            }
            val obj = JsonParser.parseString(bodyStr).asJsonObject
            val sources = obj.getAsJsonArray("searchSources")
                ?.mapNotNull { it.takeIf(JsonElement::isJsonPrimitive)?.asString }
                ?.toSet()
                .orEmpty()
            val latency = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started).coerceAtLeast(1L)
            return NasCapabilities(
                version = obj.stringOrEmpty("version"),
                protocolVersion = obj.intOrDefault("protocolVersion", 1),
                archiveVersion = obj.intOrDefault("archiveVersion", 1),
                searchSources = sources,
                mediaProxyEnabled = obj.boolOrDefault("mediaProxyEnabled", true),
                vectorReady = obj.boolOrDefault("vectorReady", false),
                contentVerification = obj.intOrDefault("contentVerification", 0),
                discussionTopology = obj.intOrDefault("discussionTopology", 0),
                route = endpoint.route,
                baseUrl = endpoint.baseUrl,
                latencyMs = latency
            )
        }
    }

    fun fetchSyncStatus(config: NasConfigSnapshot, forceRefresh: Boolean = false): NasRemoteStatus {
        val endpoint = resolver.resolve(config, forceRefresh = forceRefresh)
            ?: throw IOException("NAS 地址未配置或公网地址未使用 HTTPS")
        val started = System.nanoTime()
        val req = Request.Builder()
            .url("${endpoint.baseUrl}/api/v1/sync/status")
            .header("Authorization", "Bearer ${config.bearerToken}")
            .get()
            .build()
        searchClient.newCall(req).execute().use { resp ->
            val bodyStr = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("获取容器状态失败 (HTTP ${resp.code}): ${extractError(bodyStr)}")
            }
            val latency = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started).coerceAtLeast(1L)
            return parseSyncStatusResponse(bodyStr, endpoint.route, endpoint.baseUrl, latency)
        }
    }

    fun retryFailedQueues(config: NasConfigSnapshot, queue: String = "all"): NasRetryQueuesResponse {
        val endpoint = resolver.resolve(config, forceRefresh = true)
            ?: throw IOException("NAS 地址不可用")
        val payload = JsonObject().apply { addProperty("queue", queue) }
        val req = Request.Builder()
            .url("${endpoint.baseUrl}/api/v1/sync/retry-failed")
            .header("Authorization", "Bearer ${config.bearerToken}")
            .post(payload.toString().toRequestBody(jsonMediaType))
            .build()
        searchClient.newCall(req).execute().use { resp ->
            val bodyStr = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("重试失败队列受阻 (HTTP ${resp.code}): ${extractError(bodyStr)}")
            }
            val obj = JsonParser.parseString(bodyStr).asJsonObject
            val retried = obj.getAsJsonObject("retried") ?: JsonObject()
            return NasRetryQueuesResponse(
                mediaRetried = retried.intOrDefault("media", 0),
                ocrRetried = retried.intOrDefault("ocr", 0),
                vectorRetried = retried.intOrDefault("vector", 0)
            )
        }
    }

    fun pushBatch(
        config: NasConfigSnapshot,
        records: List<ExportRecord>,
        snapshots: List<ExportSnapshot>,
        deviceName: String = "android"
    ): NasPushResponse {
        val endpoint = resolver.resolve(config)
            ?: throw IOException("NAS 地址不可用")
        val gzBytes = buildGzipPushPayload(records, snapshots, deviceName)
        val req = Request.Builder()
            .url("${endpoint.baseUrl}/api/v1/sync/push")
            .header("Authorization", "Bearer ${config.bearerToken}")
            .header("Content-Encoding", "gzip")
            .header("X-Device-Name", deviceName)
            .post(gzBytes.toRequestBody(jsonMediaType))
            .build()

        syncClient.newCall(req).execute().use { resp ->
            val bodyStr = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("NAS 同步推送失败 (HTTP ${resp.code}): ${extractError(bodyStr)}")
            }
            return parsePushResponse(bodyStr)
        }
    }

    internal fun buildGzipPushPayload(
        records: List<ExportRecord>,
        snapshots: List<ExportSnapshot>,
        deviceName: String
    ): ByteArray {
        val baos = ByteArrayOutputStream(8192)
        GZIPOutputStream(baos).bufferedWriter(Charsets.UTF_8).use { writer ->
            writer.write("{\"protocolVersion\":1,\"archiveVersion\":")
            writer.write(BackupArchiveFormat.ARCHIVE_VERSION.toString())
            writer.write(",\"deviceName\":")
            writer.write(com.google.gson.JsonPrimitive(deviceName).toString())
            writer.write(",\"records\":[")
            records.forEachIndexed { idx, r ->
                if (idx > 0) writer.write(",")
                writer.write(BackupArchiveFormat.encodeRecord(r))
            }
            writer.write("],\"snapshots\":[")
            snapshots.forEachIndexed { idx, s ->
                if (idx > 0) writer.write(",")
                writer.write(BackupArchiveFormat.encodeSnapshot(s))
            }
            writer.write("]}")
        }
        return baos.toByteArray()
    }

    fun fetchContentDigests(
        config: NasConfigSnapshot,
        identities: List<Pair<String, String>> = emptyList(),
        snapshotKeys: List<String> = emptyList()
    ): List<String?> {
        require(identities.size + snapshotKeys.size in 1..NasArchiveIntegrity.BATCH_LIMIT)
        val endpoint = resolver.resolve(config) ?: throw IOException("无法连接 NAS 核对内容")
        val body = JsonObject().apply {
            add("identities", JsonArray().apply {
                for ((platform, platformId) in identities) add(JsonObject().apply {
                    addProperty("platform", platform)
                    addProperty("platformId", platformId)
                })
            })
            add("snapshotKeys", JsonArray().apply { snapshotKeys.forEach { add(it) } })
        }
        val req = Request.Builder()
            .url("${endpoint.baseUrl}/api/v1/sync/verify-content")
            .header("Authorization", "Bearer ${config.bearerToken}")
            .post(body.toString().toRequestBody(jsonMediaType))
            .build()
        syncClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("NAS 内容核验失败 (HTTP ${resp.code})")
            val obj = JsonParser.parseString(resp.body?.string().orEmpty()).asJsonObject
            check(obj.boolOrDefault("ok", false) && obj.intOrDefault("version", 0) == 1)
            return obj.getAsJsonArray("digests").map { item ->
                item.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
            }
        }
    }

    fun verifyArchived(
        config: NasConfigSnapshot,
        identities: List<Pair<String, String>>
    ): NasVerifyResponse {
        val endpoint = resolver.resolve(config, forceRefresh = true)
            ?: throw IOException("NAS 离线，无法核验远端归档")
        val body = JsonObject().apply {
            add("identities", JsonArray().apply {
                for ((platform, platformId) in identities) {
                    add(JsonObject().apply {
                        addProperty("platform", platform)
                        addProperty("platformId", platformId)
                    })
                }
            })
        }
        val req = Request.Builder()
            .url("${endpoint.baseUrl}/api/v1/sync/verify")
            .header("Authorization", "Bearer ${config.bearerToken}")
            .post(body.toString().toRequestBody(jsonMediaType))
            .build()

        searchClient.newCall(req).execute().use { resp ->
            val bodyStr = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("NAS 抽样核验失败 (HTTP ${resp.code}): ${extractError(bodyStr)}")
            }
            val obj = JsonParser.parseString(bodyStr).asJsonObject
            return NasVerifyResponse(
                allPresent = obj.boolOrDefault("allPresent", false),
                found = obj.stringList("found"),
                missing = obj.stringList("missing")
            )
        }
    }

    suspend fun searchFacets(config: NasConfigSnapshot): SearchFacets {
        suspend fun get(path: String) = searchClient.searchRequest(
            resolver, config, { Request.Builder().url("$it/api/v1/$path").get() }, ::parseSearchFacets
        )
        return try {
            get("search/facets")
        } catch (e: SearchHttpFailure) {
            if (e.code != 404 && e.code != 405) throw e
            get("platforms")
        }
    }

    suspend fun searchDetailed(
        config: NasConfigSnapshot,
        query: String,
        filter: SearchFilter,
        limit: Int,
        localIdResolver: (platform: String, platformId: String) -> Long? = { _, _ -> null }
    ): NasSearchExecution {
        val payload = JsonObject().apply {
            addProperty("query", query)
            addProperty("limit", limit.coerceIn(1, 200))
            addProperty("includeThreadContext", true)
            if (filter.author.isNotBlank()) addProperty("author", filter.author.trim())
            if (filter.onlyWithImages) addProperty("onlyWithImages", true)
            filter.startMillis?.let { addProperty("startMillis", it) }
            filter.endMillis?.let { addProperty("endMillis", it) }
            add("sources", JsonArray().apply { filter.sources.forEach { add(it.name) } })
            add("platforms", JsonArray().apply { filter.platforms.forEach { add(it) } })
            add("types", JsonArray().apply { filter.types.forEach { add(it) } })
        }
        val started = System.nanoTime()
        return searchClient.searchRequest(resolver, config, { base ->
            Request.Builder().url("$base/api/v1/search")
                .post(payload.toString().toRequestBody(jsonMediaType))
        }) { parsedObj ->
            val clientLatency = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started).coerceAtLeast(1L)
            NasSearchExecution(
                output = parseSearchResponse(parsedObj, localIdResolver),
                serverLatencyMs = parsedObj.longOrDefault("latency_ms", 0L),
                clientLatencyMs = clientLatency,
                embeddingModel = parsedObj.stringOrEmpty("embedding_model")
            )
        }
    }

    fun fetchDetailByIdentity(
        config: NasConfigSnapshot,
        platform: String,
        platformId: String
    ): NasRemoteDetail? = when (val res = fetchDetailByIdentityResult(config, platform, platformId)) {
        is NasDetailFetchResult.Found -> res.detail
        else -> null
    }

    fun fetchDetailByIdentityResult(
        config: NasConfigSnapshot,
        platform: String,
        platformId: String
    ): NasDetailFetchResult {
        val endpoint = resolver.resolve(config)
            ?: return NasDetailFetchResult.Error("NAS 地址未配置或不可用")
        val pEnc = URLEncoder.encode(platform, "UTF-8")
        val idEnc = URLEncoder.encode(platformId, "UTF-8")
        val req = Request.Builder()
            .url("${endpoint.baseUrl}/api/v1/records/by-identity?platform=$pEnc&platform_id=$idEnc")
            .header("Authorization", "Bearer ${config.bearerToken}")
            .get()
            .build()

        return try {
            detailClient.newCall(req).execute().use { resp ->
                if (resp.code == 404) return NasDetailFetchResult.NotFound
                val bodyStr = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return NasDetailFetchResult.Error("NAS 返回 HTTP ${resp.code}: ${extractError(bodyStr)}")
                }
                val obj = JsonParser.parseString(bodyStr).asJsonObject
                val recObj = obj.getAsJsonObject("record") ?: return NasDetailFetchResult.NotFound
                val main = parseRemoteRecord(recObj)
                val parent = obj.get("relatedParent")
                    ?.takeIf { it.isJsonObject }
                    ?.asJsonObject
                    ?.let { parseRemoteRecord(it) }
                val comments = obj.getAsJsonArray("comments")
                    ?.mapNotNull { el -> el.takeIf { it.isJsonObject }?.asJsonObject?.let { parseRemoteRecord(it) } }
                    .orEmpty()
                NasDetailFetchResult.Found(
                    NasRemoteDetail(record = main, relatedParent = parent, comments = comments)
                )
            }
        } catch (t: Throwable) {
            NasDetailFetchResult.Error(t.message ?: t.javaClass.simpleName, t)
        }
    }

    fun fetchDiscussion(
        config: NasConfigSnapshot,
        target: RecordIdentity,
        filter: DiscussionFilter,
        page: Int
    ): DiscussionPage? {
        val endpoint = resolver.resolve(config) ?: throw IOException("NAS 地址不可用")
        val request = Request.Builder()
            .url(discussionUrl(endpoint.baseUrl, target, filter, page))
            .header("Authorization", "Bearer ${config.bearerToken}")
            .build()
        return detailClient.newCall(request).execute().use { response ->
            if (response.code == 404) return null
            if (!response.isSuccessful) throw IOException("讨论目录返回 HTTP ${response.code}")
            parseDiscussionPage(response.body?.string().orEmpty(), target, page)
        }
    }

    fun resolveBaseUrl(config: NasConfigSnapshot): String? = resolver.resolve(config)?.baseUrl

    fun checkMediaExists(config: NasConfigSnapshot, urls: List<String>): Set<String> {
        if (urls.isEmpty()) return emptySet()
        val endpoint = resolver.resolve(config)
            ?: throw IOException("NAS 地址不可用")
        val arr = JsonArray()
        urls.take(100).forEach { arr.add(it) }
        val payload = JsonObject().apply { add("urls", arr) }
        val req = Request.Builder()
            .url("${endpoint.baseUrl}/api/v1/media/exists")
            .header("Authorization", "Bearer ${config.bearerToken}")
            .post(payload.toString().toRequestBody(jsonMediaType))
            .build()
        mediaRelayClient.newCall(req).execute().use { resp ->
            val bodyStr = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("NAS 媒体去重预检失败 (HTTP ${resp.code}): ${extractError(bodyStr)}")
            }
            val obj = JsonParser.parseString(bodyStr).asJsonObject
            return obj.stringList("existing").toSet()
        }
    }

    fun uploadRelayedMedia(
        config: NasConfigSnapshot,
        imageUrl: String,
        file: File,
        contentType: String
    ): NasMediaUploadResult {
        val endpoint = resolver.resolve(config)
            ?: throw IOException("NAS 地址不可用")
        val encodedUrl = URLEncoder.encode(imageUrl, "UTF-8")
        val safeMediaType = contentType.takeIf { it.startsWith("image/", ignoreCase = true) }
            ?.substringBefore(';')
            ?.trim()
            ?.toMediaTypeOrNull()
            ?: "application/octet-stream".toMediaType()
        val req = Request.Builder()
            .url("${endpoint.baseUrl}/api/v1/media/upload?url=$encodedUrl")
            .header("Authorization", "Bearer ${config.bearerToken}")
            .post(file.asRequestBody(safeMediaType))
            .build()
        mediaRelayClient.newCall(req).execute().use { resp ->
            val bodyStr = resp.body?.string().orEmpty()
            if (resp.isSuccessful) {
                val obj = runCatching { JsonParser.parseString(bodyStr).asJsonObject }.getOrNull()
                if (obj == null || !obj.boolOrDefault("ok", false)) throw IOException("NAS 未确认写入图片")
                return NasMediaUploadResult(
                    ok = true,
                    revived = obj.boolOrDefault("revived", false),
                    sha256 = obj.stringOrEmpty("sha256")
                )
            }
            if (resp.code == 400 || resp.code == 413 || resp.code == 422) {
                return NasMediaUploadResult(
                    ok = false,
                    permanentRejection = true,
                    error = "HTTP ${resp.code}: ${extractError(bodyStr)}"
                )
            }
            throw IOException("NAS 旁路传图失败 (HTTP ${resp.code}): ${extractError(bodyStr)}")
        }
    }

    companion object {
        internal fun parsePushResponse(body: String): NasPushResponse {
            val obj = JsonParser.parseString(body).asJsonObject
            if (!obj.boolOrDefault("ok", true)) throw IOException("NAS 未确认同步成功")
            return NasPushResponse(
                recordsInserted = obj.intOrDefault("recordsInserted", 0),
                recordsMerged = obj.intOrDefault("recordsMerged", 0),
                snapshotsInserted = obj.intOrDefault("snapshotsInserted", 0),
                ackedRecordKeys = obj.stringList("ackedRecordKeys"),
                ackedSnapshotKeys = obj.stringList("ackedSnapshotKeys"),
                serverTime = obj.longOrDefault("serverTime", System.currentTimeMillis()),
                recordsRejected = obj.rejectedIndices("recordsRejected"),
                snapshotsRejected = obj.rejectedIndices("snapshotsRejected")
            )
        }

        internal fun parseSyncStatusResponse(
            jsonText: String,
            route: NasResolvedEndpoint.Route,
            baseUrl: String,
            latencyMs: Long
        ): NasRemoteStatus {
            val obj = JsonParser.parseString(jsonText).asJsonObject
            val media = obj.get("media")?.takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()
            val ocr = obj.get("ocr")?.takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()
            val vec = obj.get("vector")?.takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()
            val storage = obj.get("storage")?.takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()
            return NasRemoteStatus(
                version = obj.stringOrEmpty("version"),
                uptimeSeconds = obj.longOrDefault("uptimeSeconds", 0L),
                overallStatus = obj.stringOrEmpty("overallStatus").ifBlank { "ok" },
                recordsCount = obj.intOrDefault("recordsCount", 0),
                snapshotsCount = obj.intOrDefault("snapshotsCount", 0),
                lastSyncAt = obj.longOrDefault("lastSyncAt", 0L),
                lastSyncDevice = obj.stringOrEmpty("lastSyncDevice"),
                mediaEnabled = media.boolOrDefault("enabled", true),
                mediaTotal = media.intOrDefault("total", 0),
                mediaDone = media.intOrDefault("done", 0),
                mediaPending = media.intOrDefault("pending", 0),
                mediaFailed = media.intOrDefault("failed", 0),
                mediaFailureSummary = media.getAsJsonObject("failureReasons")?.let { reasons ->
                    listOf("forbidden" to "源站拒绝访问", "dns" to "域名解析失败",
                        "rateLimited" to "访问过频", "other" to "其他原因").mapNotNull { (key, label) ->
                        reasons.intOrDefault(key, 0).takeIf { it > 0 }?.let { "$label $it 张" }
                    }.joinToString(" · ")
                }.orEmpty(),
                mediaGone = media.intOrDefault("gone", 0),
                mediaBytes = media.longOrDefault("bytes", 0L),
                ocrAvailable = ocr.boolOrDefault("available", false),
                ocrEnabled = ocr.boolOrDefault("enabled", false),
                ocrDone = ocr.intOrDefault("done", 0),
                ocrPending = ocr.intOrDefault("pending", 0),
                ocrFailed = ocr.intOrDefault("failed", 0),
                vectorProvider = vec.stringOrEmpty("provider"),
                vectorModel = vec.stringOrEmpty("model"),
                vectorDimensions = vec.intOrDefault("dimensions", 0),
                vectorActiveChunks = vec.intOrDefault("activeChunks", 0),
                vectorDone = vec.intOrDefault("done", 0),
                vectorPending = vec.intOrDefault("pending", 0),
                vectorFailed = vec.intOrDefault("failed", 0),
                shadowActive = vec.boolOrDefault("shadowActive", false),
                shadowProcessed = vec.intOrDefault("shadowProcessed", 0),
                shadowTotal = vec.intOrDefault("shadowTotal", 0),
                shadowError = vec.stringOrEmpty("shadowError"),
                totalDataBytes = storage.longOrDefault("totalDataBytes", 0L),
                diskFreeBytes = storage.longOrDefault("diskFreeBytes", 0L),
                diskTotalBytes = storage.longOrDefault("diskTotalBytes", 0L),
                diskFreePct = storage.doubleOrDefault("diskFreePct", 0.0),
                route = route,
                baseUrl = baseUrl,
                latencyMs = latencyMs
            )
        }

        internal fun buildMediaProxyUrl(baseUrl: String, originalUrl: String, thumb: Boolean): String {
            val encoded = URLEncoder.encode(originalUrl, "UTF-8")
            return "${baseUrl.trimEnd('/')}/api/v1/media/proxy?url=$encoded&thumb=${if (thumb) 1 else 0}"
        }

        internal fun parseSearchResponse(
            jsonText: String,
            localIdResolver: (platform: String, platformId: String) -> Long? = { _, _ -> null }
        ): HybridSearchOutput = parseSearchResponse(JsonParser.parseString(jsonText).asJsonObject, localIdResolver)

        private fun parseSearchResponse(
            obj: JsonObject,
            localIdResolver: (platform: String, platformId: String) -> Long?
        ): HybridSearchOutput {
            val query = obj.stringOrEmpty("query")
            val highlightTerms = obj.stringList("highlight_terms")
            val usedVector = obj.boolOrDefault("used_vector_search", false)
            val errorMsg = obj.get("error_message")?.takeIf { it.isJsonPrimitive }?.asString
            val rawResults = obj.getAsJsonArray("results") ?: JsonArray()

            val items = ArrayList<SearchResultItem>(rawResults.size())
            for (el in rawResults) {
                if (!el.isJsonObject) continue
                val hitObj = el.asJsonObject
                val recObj = hitObj.getAsJsonObject("record") ?: continue
                val record = parseRemoteRecord(recObj, localIdResolver)
                if (record.platform.isBlank() || record.platformId.isBlank()) continue
                val context = hitObj.get("context")?.takeIf { it.isJsonObject }?.asJsonObject
                    ?.takeIf { it.stringOrEmpty("platform") == record.platform &&
                        it.stringOrEmpty("platformId") == record.platformId && it.stringOrEmpty("threadId").isNotBlank() }
                val sources = hitObj.stringList("sources").mapNotNull { name ->
                    SearchMatchSource.entries.firstOrNull { it.name == name }
                }.toSet()
                val ocrItems = hitObj.getAsJsonArray("matchedOcrItems")?.mapNotNull { oEl ->
                    if (!oEl.isJsonObject) return@mapNotNull null
                    val o = oEl.asJsonObject
                    MatchedOcrItem(
                        imageUrl = o.stringOrEmpty("image_url"),
                        snippet = o.stringOrEmpty("snippet")
                    )
                }.orEmpty()
                val visItems = hitObj.getAsJsonArray("matchedVisualItems")?.mapNotNull { vEl ->
                    if (!vEl.isJsonObject) return@mapNotNull null
                    val v = vEl.asJsonObject
                    MatchedVisualItem(
                        imageUrl = v.stringOrEmpty("image_url"),
                        similarity = v.get("similarity")?.takeIf { it.isJsonPrimitive }?.asFloat ?: 0f
                    )
                }.orEmpty()

                items.add(
                    SearchResultItem(
                        record = record,
                        rrfScore = hitObj.get("rrfScore")?.takeIf { it.isJsonPrimitive }?.asDouble ?: 0.0,
                        sources = sources,
                        textExactSnippet = hitObj.get("textExactSnippet")?.takeIf { it.isJsonPrimitive }?.asString,
                        textSemanticSnippet = hitObj.get("textSemanticSnippet")?.takeIf { it.isJsonPrimitive }?.asString,
                        textSimilarity = hitObj.get("textSimilarity")?.takeIf { it.isJsonPrimitive }?.asFloat,
                        matchedOcrItems = ocrItems,
                        matchedVisualItems = visItems,
                        thread = context?.let {
                            SearchThread(
                                RecordIdentity.of(record.platform, it.stringOrEmpty("threadId")),
                                it.stringOrEmpty("threadTitle").ifBlank { it.stringOrEmpty("topicTitle") },
                                it.boolOrDefault("partial", false)
                            )
                        }
                    )
                )
            }

            return HybridSearchOutput(
                query = query,
                highlightTerms = highlightTerms,
                results = items,
                usedVectorSearch = usedVector,
                errorMessage = errorMsg
            )
        }

        /**
         * Maps NAS record JSON to UniversalRecord.
         * Uses local ObjectBox id when present; otherwise assigns deterministic negative `-nasId`
         * so Compose LazyColumn(key = { it.record.id }) never collides with 0L or positive ObjectBox IDs.
         */
        internal fun parseRemoteRecord(
            obj: JsonObject,
            localIdResolver: (platform: String, platformId: String) -> Long? = { _, _ -> null }
        ): UniversalRecord {
            val nasId = obj.longOrDefault("id", 0L).coerceAtLeast(1L)
            val platform = obj.stringOrEmpty("platform")
            val platformId = obj.stringOrEmpty("platformId")
            val resolvedId = localIdResolver(platform, platformId)?.takeIf { it > 0L } ?: -nasId
            return UniversalRecord(
                id = resolvedId,
                platform = platform,
                recordType = obj.stringOrEmpty("recordType"),
                sourceApp = obj.get("sourceApp")?.takeIf { it.isJsonPrimitive }?.asString,
                platformId = platformId,
                title = obj.stringOrEmpty("title"),
                content = obj.stringOrEmpty("content"),
                authorId = obj.stringOrEmpty("authorId"),
                authorName = obj.stringOrEmpty("authorName"),
                authorAvatar = obj.stringOrEmpty("authorAvatar"),
                sourceUrl = obj.stringOrEmpty("sourceUrl"),
                parentId = obj.stringOrEmpty("parentId"),
                publishTime = obj.longOrDefault("publishTime", 0L),
                captureTime = obj.longOrDefault("captureTime", 0L),
                extraMetadata = obj.stringOrEmpty("extraMetadata").ifBlank { "{}" },
                contentFormat = obj.stringOrEmpty("contentFormat").ifBlank { "plain_text" }
            )
        }

        private fun gzipBytes(raw: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            GZIPOutputStream(out).use { it.write(raw) }
            return out.toByteArray()
        }

        private fun extractError(body: String): String =
            runCatching {
                JsonParser.parseString(body).asJsonObject.get("detail")?.asString
            }.getOrNull() ?: body.take(120)
    }
}

private fun JsonObject.stringOrEmpty(key: String): String =
    get(key)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()

private fun JsonObject.intOrDefault(key: String, defaultValue: Int): Int =
    get(key)?.takeIf { it.isJsonPrimitive }?.asInt ?: defaultValue

private fun JsonObject.longOrDefault(key: String, defaultValue: Long): Long =
    get(key)?.takeIf { it.isJsonPrimitive }?.asLong ?: defaultValue

private fun JsonObject.boolOrDefault(key: String, defaultValue: Boolean): Boolean =
    get(key)?.takeIf { it.isJsonPrimitive }?.asBoolean ?: defaultValue

private fun JsonObject.doubleOrDefault(key: String, defaultValue: Double): Double =
    get(key)?.takeIf { it.isJsonPrimitive }?.asDouble ?: defaultValue

private fun JsonObject.stringList(key: String): List<String> =
    getAsJsonArray(key)?.mapNotNull { it.takeIf(JsonElement::isJsonPrimitive)?.asString }.orEmpty()

private fun JsonObject.rejectedIndices(key: String): List<Int> =
    getAsJsonArray(key)?.map { item ->
        if (item.isJsonObject) item.asJsonObject.intOrDefault("index", -1) else -1
    }.orEmpty()
