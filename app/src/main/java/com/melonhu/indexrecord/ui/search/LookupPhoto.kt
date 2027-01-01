package com.melonhu.indexrecord.ui.search

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal class LookupPhoto(
    val preview: ByteArray,
    val sha256: String,
    val width: Int,
    val height: Int
)

private const val MAX_BYTES = 32 * 1024 * 1024

/** Decode once with a strict memory limit. Never forward the granted URI or the original EXIF. */
internal suspend fun readLookupPhoto(context: Context, uri: Uri, onPreview: (LookupPhoto) -> Unit): List<String> =
    withContext(Dispatchers.IO) {
        require(uri.scheme == "content" && !uri.authority.isNullOrBlank())
        val own = context.packageManager.resolveContentProvider(uri.authority!!, 0)?.packageName
        require(own != context.packageName)
        val raw = context.contentResolver.openInputStream(uri)?.use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(32 * 1024)
            while (true) {
                ensureActive()
                val read = input.read(buffer)
                if (read < 0) break
                require(read > 0 && output.size() + read <= MAX_BYTES)
                output.write(buffer, 0, read)
            }
            output.toByteArray()
        } ?: error("无法读取图片")
        val sha = MessageDigest.getInstance("SHA-256").digest(raw).joinToString("") { "%02x".format(it) }
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(raw, 0, raw.size, options)
        val w = options.outWidth
        val h = options.outHeight
        require(w > 0 && h > 0)
        options.inJustDecodeBounds = false
        options.inSampleSize = 1
        while (maxOf(w, h) / options.inSampleSize > 2400) options.inSampleSize *= 2
        val decoded = BitmapFactory.decodeByteArray(raw, 0, raw.size, options) ?: error("图片格式不支持")
        val orientation = runCatching {
            ExifInterface(ByteArrayInputStream(raw))
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        val angle = when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90, ExifInterface.ORIENTATION_TRANSVERSE -> 90
            ExifInterface.ORIENTATION_ROTATE_180, ExifInterface.ORIENTATION_FLIP_VERTICAL -> 180
            ExifInterface.ORIENTATION_ROTATE_270, ExifInterface.ORIENTATION_TRANSPOSE -> 270
            else -> 0
        }
        val flipped = orientation == ExifInterface.ORIENTATION_FLIP_HORIZONTAL ||
            orientation == ExifInterface.ORIENTATION_FLIP_VERTICAL ||
            orientation == ExifInterface.ORIENTATION_TRANSVERSE || orientation == ExifInterface.ORIENTATION_TRANSPOSE
        val bitmap = if (angle == 0 && !flipped) decoded else {
            val transform = Matrix().apply {
                if (flipped) setScale(-1f, 1f)
                postRotate(angle.toFloat())
            }
            Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, transform, true)
                .also { if (it !== decoded) decoded.recycle() }
        }
        try {
            ensureActive()
            val ratio = minOf(1f, 960f / maxOf(bitmap.width, bitmap.height))
            val scaled = Bitmap.createScaledBitmap(
                bitmap, maxOf(1, (bitmap.width * ratio).toInt()), maxOf(1, (bitmap.height * ratio).toInt()), true
            )
            val preview = try {
                ByteArrayOutputStream().use {
                    check(scaled.compress(Bitmap.CompressFormat.JPEG, 86, it))
                    it.toByteArray()
                }
            } finally {
                if (scaled !== bitmap) scaled.recycle()
            }
            withContext(Dispatchers.Main.immediate) { onPreview(LookupPhoto(preview, sha, w, h)) }
            ensureActive()
            // OCR stays on the phone. The user chooses whether to search for a line afterwards.
            runCatching {
                val recognizer = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
                try {
                    lookupLines(Tasks.await(recognizer.process(InputImage.fromBitmap(bitmap, 0))).text)
                } finally {
                    recognizer.close()
                }
            }.getOrDefault(emptyList())
        } finally {
            bitmap.recycle()
        }
    }
