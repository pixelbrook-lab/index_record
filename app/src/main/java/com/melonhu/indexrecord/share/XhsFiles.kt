package com.melonhu.indexrecord.share

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.os.Build
import coil.imageLoader
import com.melonhu.indexrecord.nas.NasArchivedPictures
import com.melonhu.indexrecord.ObjectBox
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.UniversalRecord_
import com.melonhu.indexrecord.data.model.XiaohongshuNote
import com.melonhu.indexrecord.search.ImageSearchProcessor
import io.objectbox.query.QueryBuilder.StringOrder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

private val client by lazy {
    // This client never uses the NAS proxy, host login state or an automatic redirect.
    OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .connectTimeout(4, TimeUnit.SECONDS).readTimeout(7, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS).retryOnConnectionFailure(false).build()
}

/** Resolve only the link the user supplied. Never search for nearby titles or guess the current feed entry. */
internal suspend fun sharedXhsNote(link: XhsLink): XhsNote = withContext(Dispatchers.IO) {
    val note = resolveNoteLink(link) { url ->
        val request = Request.Builder().url(url).get().build()
        client.newCall(request).execute().use { r ->
            if (r.isRedirect) r.header("Location")?.let { request.url.resolve(it)?.toString() } else null
        }
    }
    val query = ObjectBox.store.boxFor(UniversalRecord::class.java).query()
        .equal(UniversalRecord_.platform, "xiaohongshu", StringOrder.CASE_SENSITIVE)
        .equal(UniversalRecord_.platformId, note.parentId, StringOrder.CASE_SENSITIVE)
        .build()
    try {
        // A fresh capture can still be queued when Android opens the sharing target.
        val row = withTimeoutOrNull(3000) {
            var match = query.findFirst()
            while (match == null) {
                delay(300)
                match = query.findFirst()
            }
            match
        }
        XhsNote.from(requireNotNull(row) { "手机尚未收录这篇笔记。请在小红书打开图文详情，回小茵刷新后重试。" })
    } finally {
        query.close()
    }
}

internal fun resolveNoteLink(initial: XhsLink, redirect: (String) -> String?): XiaohongshuNote {
    var link: XhsLink? = initial
    val seen = mutableSetOf<String>()
    while (link is XhsLink.Short && seen.size < 3 && seen.add(link.url)) {
        link = redirect(link.url)?.let(XhsLink::fromUrl)
    }
    return requireNotNull((link as? XhsLink.Direct)?.note) {
        "短链接未能定位到具体笔记。请从已收录的图文详情页分享。"
    }
}

/** Temporary originals are reused while selecting photos or changing quality. */
internal class XhsFiles(private val app: Context) {
    data class Ready(
        val file: File,
        val missing: List<Int>,
        val included: Int,
        val thumbnails: List<File?>
    )

    private data class Original(val file: File, val width: Int, val height: Int, val mime: String)

    private val workspace = File(app.cacheDir, "answer-images/${UUID.randomUUID()}")
    private val imageCache by lazy { ImageSearchProcessor(app) }

    private fun inspect(file: File): Original? {
        if (!file.isFile || file.length() !in 1L..MAX_PHOTO) return null
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, options)
        val w = options.outWidth
        val h = options.outHeight
        if (w <= 0 || h <= 0 || w.toLong() * h > 100_000_000L) return null
        val mime = options.outMimeType ?: return null
        if (mime !in WEB_TYPES && mime !in setOf("image/heic", "image/heif", "image/avif")) return null
        return Original(file, w, h, mime)
    }

    @OptIn(coil.annotation.ExperimentalCoilApi::class)
    private fun fetch(url: String, file: File, budget: AtomicInteger): Original? {
        if (XhsNote.photoUrl(url) != url) return null
        inspect(file)?.let { return it }
        val tmp = File(file.parentFile, file.name + ".tmp")
        fun fromDisk(source: File): Original? {
            val image = inspect(source) ?: return null
            if (budget.addAndGet(-source.length().toInt()) < 0) return null
            source.inputStream().use { input -> tmp.outputStream().use { out -> input.copyTo(out) } }
            return if (tmp.renameTo(file)) image.copy(file = file) else null
        }
        try {
            // Use only exact cache keys. A signed but expired address may still have a local copy.
            try {
                fromDisk(imageCache.cachedFileFor(url))?.let { return it }
                app.imageLoader.diskCache?.openSnapshot(url)?.use { snapshot ->
                    fromDisk(snapshot.data.toFile())?.let { return it }
                }
            } catch (_: IOException) {
                // A cache entry may have been evicted while reading it.
            }
            if (budget.get() <= 0) return null
            val request = Request.Builder().url(url)
                .header("Referer", "https://www.xiaohongshu.com/")
                .header("Accept", "image/webp,image/jpeg,image/png,image/*")
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val body = response.body ?: return null
                if (body.contentLength() > MAX_PHOTO) return null
                tmp.outputStream().use { out ->
                    val input = body.byteStream()
                    val buffer = ByteArray(16 * 1024)
                    var written = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        written += n
                        if (written > MAX_PHOTO || budget.addAndGet(-n) < 0) return null
                        out.write(buffer, 0, n)
                    }
                }
            }
            val image = inspect(tmp) ?: return null
            return if (tmp.renameTo(file)) image.copy(file = file) else null
        } finally {
            tmp.delete()
        }
    }

    private fun convert(src: Original, quality: XhsQuality): XhsWeb.Image? {
        if (quality == XhsQuality.ORIGINAL && src.mime in WEB_TYPES) {
            return XhsWeb.Image(src.file, src.mime)
        }
        val dest = File(workspace, "${src.file.name}-${quality.name}.jpg")
        if (dest.isFile) return XhsWeb.Image(dest, "image/jpeg")
        val bitmap = if (Build.VERSION.SDK_INT >= 28) {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(src.file)) { decoder, info, _ ->
                val (w, h) = quality.size(info.size.width, info.size.height)
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.setTargetSize(w, h)
            }
        } else {
            val (w, h) = quality.size(src.width, src.height)
            var sample = 1
            while (src.width / sample > w || src.height / sample > h) sample *= 2
            BitmapFactory.decodeFile(src.file.path, BitmapFactory.Options().apply { inSampleSize = sample })
                ?: return null
        }
        val tmp = File(workspace, dest.name + ".tmp")
        try {
            val flattened = if (bitmap.hasAlpha()) {
                Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888).also {
                    Canvas(it).apply {
                        drawColor(Color.WHITE)
                        drawBitmap(bitmap, 0f, 0f, null)
                    }
                }
            } else bitmap
            try {
                tmp.outputStream().buffered().use { stream ->
                    if (!flattened.compress(Bitmap.CompressFormat.JPEG, quality.jpeg, stream)) return null
                }
            } finally {
                if (flattened !== bitmap) flattened.recycle()
            }
            if (!tmp.renameTo(dest)) return null
            return XhsWeb.Image(dest, "image/jpeg")
        } finally {
            tmp.delete()
            bitmap.recycle()
        }
    }

    suspend fun prepare(note: XhsNote, options: XhsOptions, useNas: Boolean = false, progress: (String) -> Unit): Ready =
        withContext(Dispatchers.IO) {
            AnswerFiles.prune(app)
            check(workspace.isDirectory || workspace.mkdirs())
            val archive = if (useNas) NasArchivedPictures.archive() else null
            val positions = options.positions(note)
            val images = positions.map { note.images[it] }.filter { it.isNotEmpty() }.distinct()
            val slots = note.images.distinct().withIndex().associate { it.value to File(workspace, "p${it.index}") }
            val originals = java.util.concurrent.ConcurrentHashMap<String, Original>()
            val budget = AtomicInteger(MAX_IMAGES - workspace.listFiles().orEmpty()
                .filter { it.extension.isEmpty() }.sumOf { it.length() }.coerceAtMost(MAX_IMAGES.toLong()).toInt())
            val complete = AtomicInteger()
            val limit = Semaphore(3)
            withTimeoutOrNull(45_000L) {
                images.map { url ->
                    async {
                        limit.withPermit {
                            ensureActive()
                            try {
                                val slot = slots.getValue(url)
                                val image = if (!useNas) fetch(url, slot, budget) else {
                                    inspect(slot) ?: archive?.takeIf { XhsNote.photoUrl(url) == url }?.let {
                                        NasArchivedPictures.restore(url, slot, MAX_PHOTO, budget, it)?.let(::inspect)
                                    }
                                }
                                if (image != null) originals[url] = image
                            } catch (_: IOException) { /* shown as a missing image */ }
                            progress("加载图片  ${complete.incrementAndGet()} / ${images.size}")
                        }
                    }
                }.awaitAll()
            }
            val encoded = mutableMapOf<String, XhsWeb.Image>()
            images.forEachIndexed { i, url ->
                currentCoroutineContext().ensureActive()
                progress("整理图集  ${i + 1} / ${images.size}")
                val original = originals[url] ?: return@forEachIndexed
                try {
                    convert(original, options.quality)?.let { encoded[url] = it }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Unsupported or damaged images keep a numbered placeholder.
                }
            }
            progress("生成离线网页…")
            val target = File(app.cacheDir, "answer-shares/${UUID.randomUUID()}")
            check(target.mkdirs())
            val file = File(target, note.filename)
            val active = currentCoroutineContext()
            try {
                val missing = file.outputStream().buffered().use {
                    XhsWeb.write(note, options, encoded, it) { active.ensureActive() }
                }
                active.ensureActive()
                Ready(file, missing, positions.size - missing.size, note.images.map { slots[it]?.takeIf(File::isFile) })
            } catch (error: Throwable) {
                file.delete()
                target.delete()
                throw error
            }
        }

    fun clear() {
        workspace.listFiles()?.forEach(File::delete)
        workspace.delete()
    }

    companion object {
        private const val MAX_PHOTO = 16L * 1024 * 1024
        private const val MAX_IMAGES = 96 * 1024 * 1024
        private val WEB_TYPES = setOf("image/jpeg", "image/png", "image/gif", "image/webp")
    }
}
