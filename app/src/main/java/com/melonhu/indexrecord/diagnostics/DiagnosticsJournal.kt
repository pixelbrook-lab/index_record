package com.melonhu.indexrecord.diagnostics

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * 追加写的采集日志。一行一个 JSON 对象，读的时候逐行解码。
 *
 * 为什么不用数据库：诊断日志写失败的代价必须是零 —— 它记录的是「采集是否正常」，
 * 如果它自己依赖数据库，数据库出问题时恰好就丧失了诊断能力。
 * 代价是要自己做容量控制，所以超出阈值时只保留最近若干行。
 */
internal class DiagnosticsJournal(
    private val file: File,
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
    private val maxLines: Int = DEFAULT_MAX_LINES
) {
    private val lock = Any()

    companion object {
        const val DEFAULT_MAX_BYTES = 1_048_576L
        const val DEFAULT_MAX_LINES = 4_000
        const val FILE_NAME = "capture_journal.jsonl"
    }

    fun sizeBytes(): Long = synchronized(lock) {
        if (file.isFile) file.length() else 0L
    }

    /** 采集链路上的调用，绝不能因为日志失败而中断抓取，所以这里吞掉 IO 异常。 */
    fun append(line: String) {
        if (line.isBlank()) return
        val single = line.replace('\n', ' ').replace('\r', ' ')
        synchronized(lock) {
            try {
                file.parentFile?.mkdirs()
                FileOutputStream(file, true).use { out ->
                    out.write((single + "\n").toByteArray(StandardCharsets.UTF_8))
                }
            } catch (_: IOException) {
                return
            }
            rotateIfNeeded()
        }
    }

    fun rawLines(): List<String> = synchronized(lock) {
        readRawLinesLocked()
    }

    fun readEntries(limit: Int = maxLines): List<JournalEntry> = synchronized(lock) {
        val lines = readRawLinesLocked()
        if (lines.isEmpty()) return emptyList()
        val decoded = ArrayList<JournalEntry>(lines.size)
        lines.forEach { line ->
            DiagnosticsCodec.decode(line)?.let(decoded::add)
        }
        // 帧回传和解析事件来自不同进程，落盘顺序不保证严格有序。
        decoded.sortedBy { it.timestamp }.takeLast(limit.coerceAtLeast(1))
    }

    fun clear() = synchronized(lock) {
        runCatching { if (file.isFile) file.delete() }
        Unit
    }

    private fun readRawLinesLocked(): List<String> {
        if (!file.isFile) return emptyList()
        return try {
            Files.readAllLines(file.toPath(), StandardCharsets.UTF_8).filter { it.isNotBlank() }
        } catch (_: IOException) {
            emptyList()
        }
    }

    private fun rotateIfNeeded() {
        if (file.length() <= maxBytes) return
        val kept = readRawLinesLocked().takeLast(maxLines / 2)
        val temp = File(file.parentFile, file.name + ".tmp")
        try {
            file.parentFile?.mkdirs()
            temp.writeText(kept.joinToString("\n", postfix = "\n"), StandardCharsets.UTF_8)
            Files.move(
                temp.toPath(),
                file.toPath(),
                StandardCopyOption.REPLACE_EXISTING
            )
        } catch (_: IOException) {
            // 压缩失败就保持原样，下一轮再试；丢日志好过丢采集。
            runCatching { if (temp.isFile) temp.delete() }
        }
    }
}
