package com.melonhu.indexrecord.reading

import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/** All media names are computed, never taken from an imported id, URL or file name. */
internal class OfflineFiles(private val root: File, private val inspect: (File) -> Boolean) {
    companion object {
        const val MAX_FILE = 32L * 1024 * 1024
        const val MAX_RECORD = 256L * 1024 * 1024
        private fun hash(vararg values: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
            for (value in values) {
                val bytes = value.toByteArray()
                digest.update(bytes.size.toString().toByteArray())
                digest.update(':'.code.toByte())
                digest.update(bytes)
            }
            return digest.digest().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
        }
    }

    private fun dir(key: ShelfKey) = File(root, hash(key.archive, key.identity.platform, key.identity.contentId))

    fun file(key: ShelfKey, url: String) = File(dir(key), hash(url))

    fun valid(file: File) = file.isFile && file.length() in 1L..MAX_FILE && inspect(file)

    fun available(item: OfflineRecord): Map<String, File> =
        item.urls.associateWith { file(item.summary.key, it) }.filterValues(::valid)

    /** Only called while exclusively updating this one key. A crash before the rename leaves
     * at most a .part file, which the renderer ignores and the next save will remove. */
    fun copy(target: File, input: InputStream, size: Long, budget: Long): Boolean {
        val limit = minOf(MAX_FILE, budget)
        if (size > limit || size == 0L || limit <= 0L) return false
        target.parentFile?.mkdirs()
        val part = File(target.parentFile, target.name + ".part")
        try {
            FileOutputStream(part).use { output ->
                val buffer = ByteArray(32 * 1024)
                var written = 0L
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    written += n
                    if (written > limit) return false
                    output.write(buffer, 0, n)
                }
                if (size > 0 && size != written) return false
                output.fd.sync()
            }
            if (!valid(part)) return false
            Files.move(part.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING)
            return true
        } finally {
            part.delete()
        }
    }

    fun retainOnly(key: ShelfKey, urls: List<String>) {
        val folder = dir(key)
        if (!folder.exists()) return
        val keep = urls.mapTo(HashSet()) { hash(it) }
        for (file in checkNotNull(folder.listFiles())) {
            if (file.isFile && file.name !in keep) check(file.delete() || !file.exists())
        }
        if (keep.isEmpty()) check(folder.delete() || !folder.exists())
    }
}
