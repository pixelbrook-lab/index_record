package com.melonhu.indexrecord.nas

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.melonhu.indexrecord.search.SearchFacets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException

internal class SearchHttpFailure(val code: Int) : IOException("NAS HTTP $code")

/** The endpoint probe is shared with uploads. Do not let an obsolete query join a blocking probe
 * or a large response decoder. The HTTP call itself belongs to this coroutine, not the resolver. */
internal suspend fun <T> OkHttpClient.searchRequest(
    resolver: NasEndpointResolver,
    config: NasConfigSnapshot,
    build: (String) -> Request.Builder,
    decode: (JsonObject) -> T
): T = suspendCancellableCoroutine { continuation ->
    val archive = NasSearchAccess.header(config)?.takeIf { it.isNotBlank() }
    val floor = NasSearchAccess.minimum(config)
    fun checkAccess() {
        if (!NasSearchAccess.allowed(config) ||
            archive != NasSearchAccess.header(config)?.takeIf { it.isNotBlank() }) throw SearchHttpFailure(409)
    }
    Dispatchers.IO.dispatch(continuation.context) {
        try {
            if (!continuation.isActive) return@dispatch
            checkAccess()
            val endpoint = resolver.resolve(config) ?: throw IOException("NAS 地址不可用")
            if (!continuation.isActive) return@dispatch
            checkAccess()
            val request = build(endpoint.baseUrl)
                .header("Authorization", "Bearer ${config.bearerToken}")
                .apply {
                    if (archive != null) {
                        header("X-Archive-Id", archive)
                        if (floor != null) header("X-Archive-Min-Generation", floor.toString())
                    }
                }
                .build()
            val call = newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            if (!continuation.isActive) return@dispatch
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWith(Result.failure(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching {
                        response.use {
                            if (!continuation.isActive) return
                            if (!it.isSuccessful) {
                                if (it.code == 409 && archive == NasSearchAccess.header(config)) NasSearchAccess.conflict(config)
                                throw SearchHttpFailure(it.code)
                            }
                            val obj = JsonParser.parseReader(it.body?.charStream() ?: throw IOException("空响应")).asJsonObject
                            if (!continuation.isActive) return
                            val returned = obj.get("archiveId")?.takeIf { item -> item.isJsonPrimitive }?.asString
                            if (archive != null && !returned.isNullOrBlank() && archive != returned) {
                                if (archive == NasSearchAccess.header(config)) NasSearchAccess.conflict(config)
                                throw SearchHttpFailure(409)
                            }
                            checkAccess()
                            decode(obj)
                        }
                    }
                    if (continuation.isActive) continuation.resumeWith(result)
                }
            })
        } catch (e: Exception) {
            if (continuation.isActive) continuation.resumeWith(Result.failure(e))
        }
    }
}

/** NAS 1.3 supplied nested objects in /platforms, later servers supply qualified keys directly. */
internal fun parseSearchFacets(obj: JsonObject): SearchFacets {
    fun keys(name: String, field: String) = obj.get(name)?.takeIf { it.isJsonArray }?.asJsonArray
        ?.mapNotNull { el ->
            val raw = if (el.isJsonObject) el.asJsonObject.get(field) else el
            raw?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.takeIf { it.isNotBlank() }
        }.orEmpty()
    val types = keys("types", "key").filter { it.substringBefore(':').isNotEmpty() && it.substringAfter(':', "").isNotEmpty() }.toSet()
    return SearchFacets(keys("platforms", "platform").toSet() + types.map { it.substringBefore(':') }, types)
}
