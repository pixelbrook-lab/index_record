package com.melonhu.indexrecord.logic.export

import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * 把一条记录渲染成带 YAML front-matter 的 Markdown 文件。
 *
 * 设计取舍：
 * - front-matter 字段刻意使用稳定的英文键名，直接可被 Obsidian / Logseq 的
 *   properties 与 Dataview 识别，不需要额外的模板。
 * - 文件名由「捕获日期 + 标题 + 身份哈希」组成。身份哈希来自 platform + recordType +
 *   platformId，因此同一内容在任意设备上导出都得到同一个文件名，重复导出不会产生副本。
 * - 正文按 contentFormat 解释；未知格式回退为纯文本而不是抛异常——单条坏数据
 *   不应该让整库导出中断。
 */
internal object MarkdownExport {
    private const val MAX_SLUG_LENGTH = 48
    private val FILE_STAMP_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd", Locale.US)
    private val TIMESTAMP_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US)
    private val ILLEGAL_FILE_CHARS = charArrayOf('\\', '/', ':', '*', '?', '"', '<', '>', '|')
    private val WHITESPACE = Regex("\\s+")
    private val RESERVED_FILE_NAMES: Set<String> = buildSet {
        addAll(listOf("CON", "PRN", "AUX", "NUL"))
        for (index in 1..9) {
            add("COM$index")
            add("LPT$index")
        }
    }
    private val HEX_CHARS = "0123456789abcdef".toCharArray()
    private val SHA256_LOCAL = ThreadLocal.withInitial { MessageDigest.getInstance("SHA-256") }
    private val PLATFORM_SLUG_CACHE = ConcurrentHashMap<String, String>()

    fun render(record: ExportRecord, zone: ZoneId = ZoneId.systemDefault()): String {
        val title = record.title.trim()
        val body = bodyOf(record)
        val initialCapacity = (body.length + 512).coerceIn(512, 65_536)
        return StringBuilder(initialCapacity).apply {
            append("---\n")
            append(yamlEntry("title", title.ifBlank { fallbackTitle(record) }))
            append(yamlEntry("platform", record.platform))
            append(yamlEntry("record_type", record.recordType))
            record.sourceApp?.takeIf { it.isNotBlank() }?.let { append(yamlEntry("source_app", it)) }
            append(yamlEntry("author", record.authorName.ifBlank { "作者未知" }))
            if (record.authorId.isNotBlank()) append(yamlEntry("author_id", record.authorId))
            if (record.sourceUrl.isNotBlank()) append(yamlEntry("url", record.sourceUrl))
            formatTime(record.publishTime, zone)?.let { append(yamlEntry("published_at", it)) }
            formatTime(record.captureTime, zone)?.let { append(yamlEntry("captured_at", it)) }
            append(yamlEntry("record_id", record.platformId))
            append(yamlEntry("local_id", record.id.toString()))
            if (record.parentId.isNotBlank()) append(yamlEntry("parent_id", record.parentId))
            append(yamlEntry("content_format", record.contentFormat))
            append("tags:\n")
            append("  - index-record\n")
            append("  - ").append(yamlQuote(record.platform)).append('\n')
            append("  - ").append(yamlQuote(record.recordType)).append('\n')
            append("---\n\n")
            if (title.isNotBlank()) {
                append("# ").append(singleLine(title)).append("\n\n")
            }
            if (body.isNotBlank()) {
                append(body).append('\n')
            }
            if (record.sourceUrl.isNotBlank()) {
                append("\n> 原文：<").append(record.sourceUrl).append(">\n")
            }
        }.toString()
    }

    /**
     * 发布日期 + 标题 + 身份哈希；不含本地数据库 id，跨设备可复现。
     *
     * 日期取 **publishTime** 而不是 captureTime：同一条内容被反复阅读捕获时，
     * captureTime 每天都在变，用它会每天生成一个新文件，把「存档」变成「副本堆」。
     * 没有发布时间的记录（如评论）直接省略日期段，文件名保持永久稳定。
     */
    fun fileName(record: ExportRecord, zone: ZoneId = ZoneId.systemDefault()): String {
        val slug = slugify(record.title.ifBlank { record.recordType })
        val platform = slugifyPlatform(record.platform)
        val datePrefix = if (record.publishTime > 0L) {
            FILE_STAMP_FORMAT.format(Instant.ofEpochMilli(record.publishTime).atZone(zone)) + "_"
        } else {
            ""
        }
        return "${datePrefix}${platform}_${slug}__${shortHash(record.identityKey)}.md"
    }

    fun slugifyPlatform(platform: String): String =
        PLATFORM_SLUG_CACHE.getOrPut(platform) { slugify(platform) }

    /**
     * 内容指纹只覆盖「会改变阅读价值」的字段，不含 captureTime：
     * 同一条内容被重复捕获时不应该重写文件，否则每次刷新都会产生全库写入。
     */
    fun contentFingerprint(record: ExportRecord): String {
        val digest = SHA256_LOCAL.get()!!.apply { reset() }
        fun feed(value: String) {
            digest.update(value.toByteArray(Charsets.UTF_8))
            digest.update(0)
        }
        feed(record.identityKey)
        feed(record.title)
        feed(record.content)
        feed(record.contentFormat)
        feed(record.authorName)
        feed(record.sourceUrl)
        feed(record.publishTime.toString())
        feed(record.parentId)
        return toHex(digest.digest(), 32)
    }

    fun bodyOf(record: ExportRecord): String {
        val normalized = record.content.replace("\r\n", "\n").replace('\r', '\n')
        val converted = when (record.contentFormat) {
            RecordBodyFormats.HTML -> HtmlToMarkdown.convert(normalized)
            else -> normalized
        }
        return converted.trim()
    }

    fun slugify(raw: String): String {
        val builder = StringBuilder(raw.length)
        for (character in raw) {
            when {
                character in ILLEGAL_FILE_CHARS -> builder.append('-')
                character.code < 0x20 || character.code == 0x7F -> builder.append(' ')
                else -> builder.append(character)
            }
        }
        var slug = builder.toString().replace(WHITESPACE, " ").trim().trimEnd('.', ' ')
        if (slug.length > MAX_SLUG_LENGTH) {
            var cut = MAX_SLUG_LENGTH
            if (cut > 0 && Character.isHighSurrogate(slug[cut - 1])) cut -= 1
            slug = slug.substring(0, cut).trim().trimEnd('.', ' ')
        }
        if (slug.isEmpty()) slug = "untitled"
        if (slug.uppercase(Locale.US) in RESERVED_FILE_NAMES) slug = "_$slug"
        return slug
    }

    private fun fallbackTitle(record: ExportRecord): String =
        record.recordType.ifBlank { "无标题" }

    private fun singleLine(value: String): String = value.replace(WHITESPACE, " ").trim()

    private fun formatTime(epochMillis: Long, zone: ZoneId): String? =
        if (epochMillis <= 0L) null else TIMESTAMP_FORMAT.format(Instant.ofEpochMilli(epochMillis).atZone(zone))

    private fun yamlEntry(key: String, value: String): String = "$key: ${yamlQuote(value)}\n"

    /** YAML 双引号标量；标题里的冒号、引号与换行必须转义，否则整块 front-matter 解析失败。 */
    private fun yamlQuote(value: String): String = buildString(value.length + 2) {
        append('"')
        for (character in value) {
            when (character) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (character.code < 0x20 || character.code == 0x7F) {
                    append(String.format(Locale.US, "\\u%04x", character.code))
                } else {
                    append(character)
                }
            }
        }
        append('"')
    }

    private fun shortHash(value: String): String {
        val digest = SHA256_LOCAL.get()!!.apply { reset() }
        return toHex(digest.digest(value.toByteArray(Charsets.UTF_8)), 6)
    }

    private fun toHex(bytes: ByteArray, byteCount: Int): String {
        val count = minOf(bytes.size, byteCount)
        val out = CharArray(count * 2)
        for (i in 0 until count) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = HEX_CHARS[v ushr 4]
            out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(out)
    }
}
