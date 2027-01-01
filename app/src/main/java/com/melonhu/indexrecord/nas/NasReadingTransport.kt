package com.melonhu.indexrecord.nas

import com.google.gson.JsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/** Reuse the archive headers, cancellation and identity checks used for search.
 * Reading data must also be bound to a verified, non-legacy archive. */
internal object NasReadingTransport {
    private val client by lazy {
        OkHttpClient.Builder()
            .followRedirects(false).followSslRedirects(false)
            .callTimeout(15, TimeUnit.SECONDS)
            .addNetworkInterceptor(NasTransportSecurityInterceptor)
            .build()
    }

    internal fun url(base: String, path: String, params: Map<String, String>): HttpUrl {
        val route = if (path.startsWith("/api/v1/")) path.removePrefix("/") else "api/v1/library/$path"
        require(route.split('/').all { it.isNotEmpty() && it != "." && it != ".." && it.none { c -> c in ":\\?#%" } })
        return base.trimEnd('/').toHttpUrl().newBuilder().addPathSegments(route).apply {
            params.forEach { (key, value) -> addQueryParameter(key, value) }
        }.build()
    }

    suspend fun get(
        cfg: NasConfigSnapshot, path: String, params: Map<String, String> = emptyMap(),
        expectedArchiveId: String? = null
    ): JsonObject = request(cfg, path, params, null, expectedArchiveId)

    suspend fun put(
        cfg: NasConfigSnapshot, path: String, payload: JsonObject, expectedArchiveId: String? = null
    ): JsonObject = request(cfg, path, emptyMap(), payload, expectedArchiveId)

    suspend fun delete(cfg: NasConfigSnapshot, path: String, expectedArchiveId: String): JsonObject =
        request(cfg, path, emptyMap(), null, expectedArchiveId, delete = true)

    private suspend fun request(
        cfg: NasConfigSnapshot, path: String, params: Map<String, String>, payload: JsonObject?,
        expectedArchiveId: String?, delete: Boolean = false
    ): JsonObject {
        val binding = NasSyncManager.archives.binding
        val archive = expectedArchiveId ?: binding.requireWrite(cfg).id
        fun verify() {
            val current = NasSettings.current()
            if (!cfg.sameArchiveConfig(current) || !cfg.detailFallbackEnabled || !current.detailFallbackEnabled ||
                binding.requireWrite(cfg).id != archive || binding.readId(cfg) != archive) {
                throw NasArchiveHoldException("资料库或详情回源设置已更改")
            }
        }
        verify()
        return client.searchRequest(NasSyncManager.resolver, cfg, { base ->
            verify()
            Request.Builder().url(url(base, path, params)).apply {
                if (delete) delete()
                else if (payload != null) put(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            }
        }) {
            verify()
            it
        }
    }
}
