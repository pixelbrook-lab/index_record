package com.melonhu.indexrecord.share

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.os.Build
import coil.imageLoader
import com.melonhu.indexrecord.data.model.RecordContent
import com.melonhu.indexrecord.data.model.identity
import com.melonhu.indexrecord.reading.*
import com.melonhu.indexrecord.search.ImageSearchProcessor
import kotlinx.coroutines.*
import java.io.File
import java.nio.file.Files
import java.time.ZoneId
import java.util.UUID
import kotlin.math.sqrt

internal object ArchiveImagePolicy {
    const val MAX_SOURCE_BYTES = 16L * 1024 * 1024
    const val MAX_SOURCE_PIXELS = 100_000_000L
    const val MAX_OUTPUT_WIDTH = 1600
    const val MAX_OUTPUT_HEIGHT = 8000
    const val MAX_OUTPUT_PIXELS = 3_200_000L
    const val MAX_EMBEDDED_IMAGE_BYTES = 2L * 1024 * 1024
    const val MAX_TOTAL_EMBEDDED_BYTES = 24L * 1024 * 1024
    val OUTPUT_MIMES = setOf("image/jpeg", "image/png")

    fun validateTrustedFile(candidate: File, trustedRoots: Collection<File>, maxBytes: Long = MAX_SOURCE_BYTES): File? {
        if (!candidate.isFile || candidate.length() !in 1L..maxBytes ||
            Files.isSymbolicLink(candidate.toPath())) return null
        val path = candidate.canonicalFile.toPath()
        return candidate.canonicalFile.takeIf { trustedRoots.any { it.isDirectory && path.startsWith(it.canonicalFile.toPath()) } }
    }

    fun computeTargetDimensions(
        width: Int,
        height: Int,
        maxWidth: Int = MAX_OUTPUT_WIDTH,
        maxHeight: Int = MAX_OUTPUT_HEIGHT,
        maxPixels: Long = MAX_OUTPUT_PIXELS
    ): Pair<Int, Int> {
        require(width > 0 && height > 0 && maxWidth > 0 && maxHeight > 0 && maxPixels > 0L)
        val scale = minOf(
            1.0,
            maxWidth.toDouble() / width.toDouble(),
            maxHeight.toDouble() / height.toDouble(),
            sqrt(maxPixels.toDouble() / (width.toDouble() * height.toDouble()))
        )
        if (scale >= 1.0) return width to height
        val targetW = (width * scale).toInt().coerceIn(1, maxWidth)
        val targetH = (height * scale).toInt().coerceIn(1, maxHeight)
        return targetW to targetH
    }

    fun computeSampleSize(srcWidth: Int, srcHeight: Int, targetWidth: Int, targetHeight: Int): Int {
        require(srcWidth > 0 && srcHeight > 0 && targetWidth > 0 && targetHeight > 0)
        var sample = 1
        while (srcWidth / (sample * 2) >= targetWidth && srcHeight / (sample * 2) >= targetHeight) {
            sample *= 2
        }
        return sample
    }

}

/** Read through existing disk caches only. Never call an image loader's fetch or a network fallback. */
internal object ArchiveShareFiles {
    data class Ready(val file: File, val doc: ArchiveShareDoc, val counts: ArchiveWebCounts)

    @OptIn(coil.annotation.ExperimentalCoilApi::class)
    suspend fun prepare(
        context: Context, record: RecordContent, historical: Boolean, includeImages: Boolean,
        progress: (String) -> Unit
    ): Ready = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        AnswerFiles.prune(app)
        val active = currentCoroutineContext()
        val doc = ArchiveShareDoc.fromRecord(record, historical)
        val offlineRoot = File(app.noBackupFilesDir, "reading/pictures")
        val offline = OfflineFiles(offlineRoot) { true }
        val archive = ReadingLibrary.access.value.archive.ifBlank { DEVICE_SHELF }
        val shelfKey = ShelfKey(archive, record.identity)
        val cache = if (includeImages && doc.imageUrls.isNotEmpty()) app.imageLoader.diskCache else null
        val indexed by lazy { ImageSearchProcessor(app) }
        val roots = listOf(offlineRoot, File(app.cacheDir, "search_image_cache"))
        val outputDir = File(app.cacheDir, "answer-shares/${UUID.randomUUID()}")
        try {
            prepareWithLookup(
                doc, outputDir, includeImages, roots,
                lookupCachedFile = { url, stage ->
                    val pin = offline.file(shelfKey, url)
                    when {
                        pin.isFile -> pin
                        indexed.cachedFileFor(url).isFile -> indexed.cachedFileFor(url)
                        else -> cache?.openSnapshot(url)?.use {
                            val original = ArchiveImagePolicy.validateTrustedFile(
                                it.data.toFile(), listOf(cache.directory.toFile())
                            )
                            original?.copyTo(stage, overwrite = true)
                        }
                    }
                },
                processImage = ::transcode,
                formulaRenderer = { formula, block -> AnswerFiles.equation(app, formula, block) },
                progress = progress, checkActive = { active.ensureActive() }
            )
        } catch (t: Throwable) {
            outputDir.deleteRecursively()
            throw t
        }
    }

    internal fun prepareWithLookup(
        doc: ArchiveShareDoc, outputDir: File, includeImages: Boolean, trustedRoots: Collection<File>,
        lookupCachedFile: (key: String, stage: File) -> File?,
        processImage: (source: File, dest: File, maxBytes: Long) -> ArchiveEmbeddedImage?,
        zoneId: ZoneId = ZoneId.systemDefault(),
        formulaRenderer: (String, Boolean) -> AnswerWeb.FormulaImage? = { _, _ -> null },
        progress: (String) -> Unit = {}, checkActive: () -> Unit = {}
    ): Ready {
        check(outputDir.isDirectory || outputDir.mkdirs())
        val file = File(outputDir, doc.fileName)
        require(file.canonicalFile.parentFile == outputDir.canonicalFile && !file.exists())
        val work = File(outputDir, ".work-${UUID.randomUUID()}")
        check(work.mkdir())
        try {
            val images = linkedMapOf<String, ArchiveEmbeddedImage>()
            var left = ArchiveImagePolicy.MAX_TOTAL_EMBEDDED_BYTES
            if (includeImages) for ((i, key) in doc.imageUrls.withIndex()) {
                checkActive()
                if (left <= 0) break
                val max = minOf(left, ArchiveImagePolicy.MAX_EMBEDDED_IMAGE_BYTES)
                progress("整理本地配图  ${i + 1} / ${doc.imageUrls.size}")
                val stage = File(work, "source")
                val dest = File(work, "photo-$i")
                try {
                    val candidate = lookupCachedFile(key, stage) ?: continue
                    val trusted = ArchiveImagePolicy.validateTrustedFile(candidate, trustedRoots + work) ?: continue
                    val image = processImage(trusted, dest, max) ?: continue
                    if (image.file == dest && dest.length() in 1L..max && image.mime in ArchiveImagePolicy.OUTPUT_MIMES) {
                        images[key] = image
                        left -= dest.length()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Invalid or evicted cache entries leave a visible gap in the document.
                } finally {
                    stage.delete()
                }
            }
            progress("生成离线网页…")
            val counts = file.outputStream().buffered().use { stream ->
                ArchiveShareWeb.write(doc, images, stream, zoneId, formulaRenderer, checkActive)
            }
            checkActive()
            return Ready(file, doc, counts)
        } catch (t: Throwable) {
            file.delete()
            throw t
        } finally {
            work.deleteRecursively()
        }
    }

    /** Always re-encode pixels, including small JPEGs. EXIF, GPS and the original container stay private. */
    private fun transcode(source: File, dest: File, maxBytes: Long): ArchiveEmbeddedImage? {
        val meta = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(source.path, meta)
        val w = meta.outWidth
        val h = meta.outHeight
        if (w !in 1..100_000 || h !in 1..100_000 || w.toLong() * h > ArchiveImagePolicy.MAX_SOURCE_PIXELS) return null
        val (tw, th) = ArchiveImagePolicy.computeTargetDimensions(w, h)
        val bitmap = decodeBoundedBitmap(source, w, h, tw, th) ?: return null
        try {
            if (bitmap.width.toLong() * bitmap.height > ArchiveImagePolicy.MAX_OUTPUT_PIXELS) return null
            val solid = if (bitmap.hasAlpha()) {
                Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888).also {
                    Canvas(it).apply { drawColor(Color.WHITE); drawBitmap(bitmap, 0f, 0f, null) }
                }
            } else bitmap
            try {
                for (quality in intArrayOf(88, 76, 65)) {
                    val ok = dest.outputStream().buffered().use { solid.compress(Bitmap.CompressFormat.JPEG, quality, it) }
                    if (ok && dest.length() in 1L..maxBytes)
                        return ArchiveEmbeddedImage(dest, "image/jpeg", solid.width, solid.height)
                }
                dest.delete()
                return null
            } finally {
                if (solid !== bitmap) solid.recycle()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun decodeBoundedBitmap(
        source: File,
        srcWidth: Int,
        srcHeight: Int,
        targetWidth: Int,
        targetHeight: Int
    ): Bitmap? {
        if (Build.VERSION.SDK_INT >= 28) {
            return runCatching {
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(source)) { decoder, info, _ ->
                    val iw = info.size.width
                    val ih = info.size.height
                    require(iw > 0 && ih > 0 && iw.toLong() * ih.toLong() <= ArchiveImagePolicy.MAX_SOURCE_PIXELS)
                    val (w, h) = ArchiveImagePolicy.computeTargetDimensions(iw, ih)
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    decoder.setTargetSize(w, h)
                }
            }.getOrNull()
        }
        val sample = ArchiveImagePolicy.computeSampleSize(srcWidth, srcHeight, targetWidth, targetHeight)
        val raw = BitmapFactory.decodeFile(
            source.path,
            BitmapFactory.Options().apply { inSampleSize = sample }
        ) ?: return null
        if (raw.width <= targetWidth && raw.height <= targetHeight) return raw
        val (scaledW, scaledH) = ArchiveImagePolicy.computeTargetDimensions(raw.width, raw.height)
        return try {
            val scaled = Bitmap.createScaledBitmap(raw, scaledW, scaledH, true)
            if (scaled !== raw) raw.recycle()
            scaled
        } catch (_: Exception) {
            raw.recycle()
            null
        }
    }

}
