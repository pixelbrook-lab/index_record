package com.melonhu.indexrecord.nas

import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.URI

/**
 * Transparent OkHttp image proxy hook:
 * - OFF: zero overhead pass-through.
 * - FALLBACK_ON_404: tries original platform CDN first without probing NAS; only resolves NAS endpoint
 *   when origin fails with IOException or 403/404/410.
 * - PREFER_NAS_THUMB: routes images directly through NAS WebP thumbnail proxy (saving mobile data & preventing hotlink failure), falling back to origin on NAS error.
 */
internal object NasImageProxyInterceptor {

    internal fun intercept(
        chain: Interceptor.Chain,
        rewriteOrigin: (Request) -> Request,
        configProvider: () -> NasConfigSnapshot = { NasSettings.current() },
        baseUrlProvider: (NasConfigSnapshot) -> String? = { NasSyncManager.apiClient.resolveBaseUrl(it) }
    ): Response {
        val original = chain.request()
        val cfg = configProvider()
        if (!cfg.isConfigured || cfg.imageProxyMode == NasImageProxyMode.OFF) {
            return chain.proceed(rewriteOrigin(original))
        }

        val urlStr = original.url.toString()
        val own = isNasOwnUrl(urlStr, cfg)
        if (!NasSearchAccess.allowed(cfg)) {
            if (own) throw IOException("尚未确认资料库身份")
            return chain.proceed(rewriteOrigin(original))
        }
        if (own) {
            // Attach Bearer token only when origin matches configured NAS endpoint AND transport is permitted
            val withAuth = if (original.header("Authorization").isNullOrBlank() &&
                NasEndpointResolver.isEndpointUrlPermitted(urlStr)
            ) {
                original.newBuilder()
                    .header("Authorization", "Bearer ${cfg.bearerToken}")
                    .removeHeader("Referer")
                    .withExpectedArchive(cfg)
                    .build()
            } else {
                original
            }
            return chain.proceed(withAuth)
        }

        val preferOriginal = cfg.detailFallbackEnabled && urlStr.contains("/forum/") &&
            S1Images.preferSaved(NasSearchAccess.header(cfg),urlStr)
        if (cfg.imageProxyMode == NasImageProxyMode.PREFER_NAS_THUMB || preferOriginal) {
            val nasBase = baseUrlProvider(cfg)?.takeIf { NasEndpointResolver.isEndpointUrlPermitted(it) }
            if (nasBase.isNullOrBlank()) {
                return chain.proceed(rewriteOrigin(original))
            }
            val proxyReq = buildNasProxyRequest(original, nasBase, cfg, thumb = cfg.imageProxyMode == NasImageProxyMode.PREFER_NAS_THUMB)
            val proxyResp = runCatching { chain.proceed(proxyReq) }.getOrNull()
            if (proxyResp != null && proxyResp.isSuccessful) {
                return proxyResp
            }
            proxyResp?.close()
            return chain.proceed(rewriteOrigin(original))
        }

        // FALLBACK_ON_404 mode: origin first, lazily resolve NAS ONLY if origin fails or returns 403/404/410
        val rewrittenOrigin = rewriteOrigin(original)
        val originResp: Response = try {
            chain.proceed(rewrittenOrigin)
        } catch (ioe: IOException) {
            val nasBase = baseUrlProvider(cfg)?.takeIf { NasEndpointResolver.isEndpointUrlPermitted(it) }
            if (nasBase.isNullOrBlank()) throw ioe
            val fallbackReq = buildNasProxyRequest(original, nasBase, cfg, thumb = false)
            return runCatching { chain.proceed(fallbackReq) }.getOrElse { throw ioe }
        }

        if (originResp.isSuccessful || originResp.code !in setOf(403, 404, 410)) {
            return originResp
        }
        val nasBase = baseUrlProvider(cfg)?.takeIf { NasEndpointResolver.isEndpointUrlPermitted(it) }
        if (nasBase.isNullOrBlank()) {
            return originResp
        }
        originResp.close()
        val fallbackReq = buildNasProxyRequest(original, nasBase, cfg, thumb = false)
        return chain.proceed(fallbackReq)
    }

    internal fun isNasOwnUrl(url: String, config: NasConfigSnapshot): Boolean {
        val reqOrigin = extractOrigin(url) ?: return false
        val lanOrigin = extractOrigin(config.lanBaseUrl)
        val wanOrigin = extractOrigin(config.wanBaseUrl)
        return (lanOrigin != null && reqOrigin == lanOrigin) ||
            (wanOrigin != null && reqOrigin == wanOrigin)
    }

    private fun extractOrigin(rawUrl: String): String? = runCatching {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return null
        val uri = URI(trimmed)
        val scheme = uri.scheme?.lowercase() ?: return null
        val host = uri.host?.lowercase() ?: return null
        val port = if (uri.port > 0) uri.port else if (scheme == "https") 443 else 80
        "$scheme://$host:$port"
    }.getOrNull()

    private fun Request.Builder.withExpectedArchive(cfg: NasConfigSnapshot) = apply {
        if (!NasSearchAccess.allowed(cfg)) throw IOException("资料库已变化")
        NasSearchAccess.header(cfg)?.let { id ->
            header("X-Archive-Id", id)
            NasSearchAccess.minimum(cfg)?.let { header("X-Archive-Min-Generation", it.toString()) }
        }
    }

    private fun buildNasProxyRequest(
        original: Request,
        nasBaseUrl: String,
        config: NasConfigSnapshot,
        thumb: Boolean
    ): Request {
        val proxyUrl = NasApiClient.buildMediaProxyUrl(nasBaseUrl, original.url.toString(), thumb = thumb)
        return original.newBuilder()
            .url(proxyUrl)
            .header("Authorization", "Bearer ${config.bearerToken}")
            .withExpectedArchive(config)
            .removeHeader("Referer")
            .build()
    }
}
