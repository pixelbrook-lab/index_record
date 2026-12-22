package com.melonhu.indexrecord.nas

import com.google.gson.JsonObject
import com.melonhu.indexrecord.data.model.RecordIdentity
import com.melonhu.indexrecord.reading.ShelfKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

internal data class VersionImage(val position: Int, val state: String, val sha: String?)

internal data class ArchiveVersion(
    val number: Long, val status: String, val capturedAt: Long, val lastSeen: Long,
    val times: Int, val title: String, val body: String, val floor: Long?,
    val references: List<String>, val imageCount: Int, val storedCount: Int, val images: List<VersionImage>
)

internal data class ArchivedPage(
    val status: String, val total: Int, val page: Int, val complete: Boolean,
    val lastReadable: Long?, val items: List<ArchiveVersion>
)

/** The version API supplies plain text and the original media identity independently.
 * A missing historical image may never fall back to the current CDN URL. */
internal object NasVersionHistory {
    const val PAGE_SIZE = 20
    private const val MAX_VERSION = 4503599627370496L
    private const val MAX_IMAGE = 32L * 1024 * 1024
    private val hashFormat = Regex("[a-fA-F0-9]{64}")
    private val client by lazy {
        OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .callTimeout(25, TimeUnit.SECONDS).addNetworkInterceptor(NasTransportSecurityInterceptor).build()
    }

    private fun params(id: RecordIdentity) = mapOf("platform" to id.platform, "platformId" to id.contentId)

    suspend fun get(key: ShelfKey, page: Int, version: Long?): ArchivedPage = withContext(Dispatchers.IO) {
        require(page >= 0 && (version == null || version in 1L..MAX_VERSION))
        val path = if (version == null) "history" else "history/$version"
        val args = if (version == null) params(key.identity) + mapOf(
            "page" to page.toString(), "size" to PAGE_SIZE.toString()) else params(key.identity)
        val result = NasReadingTransport.get(NasSettings.current(), path, args, key.archive)
        parse(key, result, version).also { if (version == null) check(it.page == page) }
    }

    internal fun parse(key: ShelfKey, result: JsonObject, version: Long?): ArchivedPage {
        check(result["archiveId"].asString == key.archive)
        check(result["platform"].asString == key.identity.platform &&
            result["platformId"].asString == key.identity.contentId)
        val rows = result.getAsJsonArray("items").map { entry ->
            val row = entry.asJsonObject
            val images = row.getAsJsonArray("images")?.mapIndexed { i, raw ->
                val image = raw.asJsonObject
                check(image["position"].asInt == i)
                val state = image["state"].asString
                val sha = image["sha256"]?.takeIf { it.isJsonPrimitive }?.asString
                if (state == "stored") check(sha != null && hashFormat.matches(sha))
                VersionImage(i, state, sha)
            }.orEmpty()
            val number = row["version"].asLong
            val count = row["imageCount"].asInt
            check(number in 1L..MAX_VERSION && count >= 0)
            if (version != null) check(version == number && images.size == count)
            ArchiveVersion(number, row["status"].asString, row["capturedAt"].asLong,
                row["lastSeenAt"].asLong, row["observations"].asInt, row["title"].asString,
                row[if (version == null) "preview" else "body"].asString,
                row["floor"]?.takeIf { it.isJsonPrimitive }?.asLong,
                row.getAsJsonArray("references").map { it.asString },
                count, row["storedCount"].asInt, images)
        }
        if (version != null) check(rows.size == 1)
        check(rows.map { it.number }.distinct().size == rows.size)
        val last = result["lastReadableVersion"]?.takeIf { it.isJsonPrimitive }?.asLong
        require(last == null || last in 1L..MAX_VERSION)
        return ArchivedPage(result["status"].asString, result["total"].asInt,
            result["page"].asInt, result["complete"].asBoolean, last, rows)
    }

    /** Write only a checked, bounded stream to a private, transient file. */
    internal fun copyImage(input: InputStream, file: File, sha: String, budget: Long = MAX_IMAGE) {
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        try {
            file.outputStream().use { stream ->
                val buffer = ByteArray(32 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    size += n
                    if (size > budget) throw IOException("归档图片超过预览大小")
                    digest.update(buffer, 0, n)
                    stream.write(buffer, 0, n)
                }
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            if (size == 0L || !sha.equals(actual, ignoreCase = true)) throw IOException("归档图片校验失败")
        } catch (failure: Throwable) {
            file.delete()
            throw failure
        }
    }

    /** No credential or source URL goes to the image renderer. A changed binding or bad
     * hash fails closed. A damaged image is not an archive handover. */
    suspend fun loadImage(key: ShelfKey, version: Long, image: VersionImage, file: File) =
        withContext(Dispatchers.IO) {
            require(version in 1L..MAX_VERSION && image.position >= 0 && image.state == "stored")
            val sha = requireNotNull(image.sha)
            val cfg = NasSettings.current()
            fun checkAccess(): NasArchiveIdentity {
                val latest = NasSettings.current()
                val mark = NasSyncManager.archives.binding.requireWrite(cfg)
                check(mark.id == key.archive && !mark.legacy && latest.detailFallbackEnabled && cfg.sameArchiveConfig(latest))
                return mark
            }
            checkAccess()
            val base = NasSyncManager.apiClient.resolveBaseUrl(cfg) ?: throw IOException("暂时无法连接")
            require(NasEndpointResolver.isEndpointUrlPermitted(base))
            val route = "history/$version/images/${image.position}"
            val generation = checkAccess().generation
            val request = Request.Builder().url(NasReadingTransport.url(base, route, params(key.identity)))
                .header("Authorization", "Bearer ${cfg.bearerToken}")
                .header("X-Archive-Id", key.archive)
                .header("X-Archive-Min-Generation", generation.toString()).build()
            client.newCall(request).execute().use { response ->
                val body = response.body ?: throw IOException("归档图片无内容")
                if (response.code != 200 || body.contentType()?.type != "image" || body.contentLength() > MAX_IMAGE) {
                    throw IOException("归档图片暂时无法预览")
                }
                checkAccess()
                body.byteStream().use { copyImage(it, file, sha) }
                checkAccess()
            }
            Unit
        }
}
