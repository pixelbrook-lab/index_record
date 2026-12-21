package com.melonhu.indexrecord.reading

import android.content.Context
import android.graphics.BitmapFactory
import coil.imageLoader
import com.melonhu.indexrecord.nas.NasApiClient
import com.melonhu.indexrecord.nas.NasEndpointResolver
import com.melonhu.indexrecord.nas.NasImageProxyInterceptor
import com.melonhu.indexrecord.nas.NasImageProxyMode
import com.melonhu.indexrecord.nas.NasSettings
import com.melonhu.indexrecord.nas.NasSyncManager
import com.melonhu.indexrecord.nas.NasTransportSecurityInterceptor
import com.melonhu.indexrecord.network.PlatformImageInterceptor
import com.melonhu.indexrecord.search.ImageSearchProcessor
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/** The reader can always open its own files, even after both normal image caches are cleared. */
internal class OfflinePhotos(private val app: Context, root: File) {
    val files = OfflineFiles(root) { file ->
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        bounds.outWidth > 0 && bounds.outHeight > 0 &&
            bounds.outWidth.toLong() * bounds.outHeight <= 100_000_000 &&
            bounds.outMimeType?.startsWith("image/") == true
    }
    private val cache by lazy { ImageSearchProcessor(app) }
    private val nas by lazy {
        OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .callTimeout(15, TimeUnit.SECONDS).addNetworkInterceptor(NasTransportSecurityInterceptor).build()
    }
    private val origin by lazy {
        nas.newBuilder().dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = Dns.SYSTEM.lookup(hostname)
                .filter(::publicAddress).ifEmpty { throw UnknownHostException("仅支持公网图片") }
        }).addNetworkInterceptor { chain ->
            // Literal IP hosts can bypass a custom DNS implementation.
            val ip = chain.connection()?.socket()?.inetAddress
            if (ip == null || !publicAddress(ip)) throw UnknownHostException("仅支持公网图片")
            chain.proceed(chain.request())
        }.build()
    }

    private fun publicAddress(ip: InetAddress): Boolean {
        val bytes = ip.address
        return !ip.isAnyLocalAddress && !ip.isLoopbackAddress && !ip.isLinkLocalAddress &&
            !ip.isSiteLocalAddress && !ip.isMulticastAddress &&
            !(bytes.size == 16 && bytes[0].toInt() and 0xfe == 0xfc) &&
            !(bytes.size == 4 && bytes[0].toInt() == 100 && bytes[1].toInt() and 0xc0 == 64)
    }

    @OptIn(coil.annotation.ExperimentalCoilApi::class)
    private fun cached(url: String, target: File, budget: Long): Boolean {
        fun local(source: File) = source.isFile && source.inputStream().use {
            files.copy(target, it, source.length(), budget)
        }
        if (runCatching { local(cache.cachedFileFor(url)) }.getOrDefault(false)) return true
        return runCatching {
            app.imageLoader.diskCache?.openSnapshot(url)?.use { local(it.data.toFile()) } == true
        }.getOrDefault(false)
    }

    private fun download(client: OkHttpClient, request: Request, target: File, budget: Long): Boolean =
        runCatching {
            client.newCall(request).execute().use { response ->
                val body = response.body
                response.code == 200 && body != null &&
                    files.copy(target, body.byteStream(), body.contentLength(), budget)
            }
        }.getOrDefault(false)

    /** Use an explicit full-size NAS request, not the UI's thumbnail proxy. Never put a
     * credential on a captured URL, including URLs that happen to name the NAS itself. */
    private fun archived(key: ShelfKey, url: String, target: File, budget: Long): Boolean {
        val cfg = NasSettings.current()
        if (!cfg.detailFallbackEnabled || !cfg.isConfigured || cfg.imageProxyMode == NasImageProxyMode.OFF) return false
        val binding = NasSyncManager.archives.binding
        if (binding.readId(cfg) != key.archive) return false
        val base = NasSyncManager.apiClient.resolveBaseUrl(cfg) ?: return false
        if (!NasEndpointResolver.isEndpointUrlPermitted(base) || cfg != NasSettings.current()) return false
        val mark = binding.requireWrite(cfg)
        if (key.archive != mark.id) return false
        val request = Request.Builder().url(NasApiClient.buildMediaProxyUrl(base, url, thumb = false))
            .header("Authorization", "Bearer ${cfg.bearerToken}")
            .header("X-Archive-Id", mark.id)
            .header("X-Archive-Min-Generation", mark.generation.toString()).build()
        return download(nas, request, target, budget)
    }

    fun save(key: ShelfKey, url: String, budget: Long): Boolean {
        val target = files.file(key, url)
        if (files.valid(target)) return true
        if (budget <= 0L || url.length > 8192) return false
        val parsed = url.toHttpUrlOrNull() ?: return false
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return false
        val cfg = NasSettings.current()
        if (NasImageProxyInterceptor.isNasOwnUrl(url, cfg)) return false
        val preferArchive = cfg.imageProxyMode == NasImageProxyMode.PREFER_NAS_THUMB
        fun archive() = runCatching { archived(key, url, target, budget) }.getOrDefault(false)
        if (preferArchive && archive()) return true
        if (!preferArchive && cached(url, target, budget)) return true
        val req = PlatformImageInterceptor.rewrite(Request.Builder().url(parsed).build())
        if (req.url.isHttps && req.url.port == 443 && download(origin, req, target, budget)) return true
        return if (preferArchive) cached(url, target, budget) else archive()
    }
}
