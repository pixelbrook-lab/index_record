package com.melonhu.indexrecord.logic.export

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.io.IOException
import java.time.ZoneId

internal data class VaultExportResult(
    val totalRecords: Int,
    val written: Int,
    val unchanged: Int,
    val failed: Int,
    val removedStale: Int
)

internal data class MarkdownIndexEntry(val file: String, val fingerprint: String)

internal interface VaultDirectory {
    val displayPath: String
    fun exists(name: String): Boolean
    fun readTextOrNull(name: String): String?
    fun writeFile(name: String, content: String)
    fun delete(name: String): Boolean
}

internal class FileVaultDirectory(private val directory: File) : VaultDirectory {
    init {
        if (!directory.isDirectory && !directory.mkdirs()) {
            throw IOException("无法创建导出目录: ${directory.absolutePath}")
        }
    }

    override val displayPath: String
        get() = directory.absolutePath

    override fun exists(name: String): Boolean = File(directory, name).isFile

    override fun readTextOrNull(name: String): String? {
        val target = File(directory, name)
        return if (target.isFile) target.readText(Charsets.UTF_8) else null
    }

    override fun writeFile(name: String, content: String) {
        val target = File(directory, name)
        val temporary = File(directory, "$name.tmp")
        temporary.writeText(content, Charsets.UTF_8)
        if (!temporary.renameTo(target)) {
            if (target.exists() && !target.delete()) {
                temporary.delete()
                throw IOException("无法覆盖已有文件: ${target.absolutePath}")
            }
            if (!temporary.renameTo(target)) {
                temporary.delete()
                throw IOException("无法写入文件: ${target.absolutePath}")
            }
        }
    }

    override fun delete(name: String): Boolean = File(directory, name).takeIf { it.isFile }?.delete() == true
}

/**
 * 把一个库导出成 Markdown 文件夹（每篇一个 .md），并维护增量索引。
 *
 * 增量判定用内容指纹而不是文件 mtime：mtime 会被同步盘、备份工具、杀软改写，
 * 指纹只随正文/标题/作者等语义字段变化。索引文件与导出目录同放，拷贝时一起走。
 */
internal class MarkdownVaultExporter(
    private val source: ExportSource,
    private val zone: ZoneId = ZoneId.systemDefault(),
    private val removeStale: Boolean = false
) {
    fun export(directory: File): VaultExportResult = export(FileVaultDirectory(directory))

    fun export(directory: VaultDirectory): VaultExportResult {
        val entries = loadIndex(directory)
        val seen = HashSet<String>(entries.size)

        var total = 0
        var written = 0
        var unchanged = 0
        var failed = 0

        source.readTx {
            source.forEachRecord { record ->
                total++
                val key = record.identityKey
                seen.add(key)
                try {
                    val fileName = MarkdownExport.fileName(record, zone)
                    val fingerprint = MarkdownExport.contentFingerprint(record)
                    val previous = entries[key]

                    if (previous != null && previous.fingerprint == fingerprint && directory.exists(fileName)) {
                        unchanged++
                    } else {
                        directory.writeFile(fileName, MarkdownExport.render(record, zone))
                        written++
                        if (previous != null && previous.file != fileName) {
                            directory.delete(previous.file)
                        }
                        entries[key] = MarkdownIndexEntry(fileName, fingerprint)
                    }
                } catch (error: Exception) {
                    failed++
                }
            }
        }

        var removedStale = 0
        if (removeStale) {
            val iterator = entries.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (entry.key in seen) continue
                if (directory.delete(entry.value.file)) removedStale++
                iterator.remove()
            }
        }

        saveIndex(directory, entries)
        return VaultExportResult(
            totalRecords = total,
            written = written,
            unchanged = unchanged,
            failed = failed,
            removedStale = removedStale
        )
    }

    private fun loadIndex(directory: VaultDirectory): MutableMap<String, MarkdownIndexEntry> {
        val entries = LinkedHashMap<String, MarkdownIndexEntry>()
        val rawText = directory.readTextOrNull(INDEX_FILE_NAME) ?: return entries
        val parsed = runCatching { JsonParser.parseString(rawText).asJsonObject }.getOrNull()
            ?: return entries
        val rawEntries = parsed.getAsJsonObject("entries") ?: return entries
        for ((key, value) in rawEntries.entrySet()) {
            val item = value.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val name = item.get("file")?.takeIf { it.isJsonPrimitive }?.asString ?: continue
            val fingerprint = item.get("fingerprint")?.takeIf { it.isJsonPrimitive }?.asString ?: continue
            entries[key] = MarkdownIndexEntry(name, fingerprint)
        }
        return entries
    }

    private fun saveIndex(directory: VaultDirectory, entries: Map<String, MarkdownIndexEntry>) {
        val payload = JsonObject().apply {
            addProperty("version", INDEX_VERSION)
            addProperty("updatedAt", System.currentTimeMillis())
            add("entries", JsonObject().apply {
                for ((key, entry) in entries) {
                    add(key, JsonObject().apply {
                        addProperty("file", entry.file)
                        addProperty("fingerprint", entry.fingerprint)
                    })
                }
            })
        }
        directory.writeFile(INDEX_FILE_NAME, payload.toString())
    }

    companion object {
        const val INDEX_FILE_NAME = ".index_record_markdown.json"
        private const val INDEX_VERSION = 1
    }
}
