package com.melonhu.indexrecord.logic.export

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal data class AutoBackupConfig(
    val enabled: Boolean = false,
    val intervalHours: Int = 24,
    val incremental: Boolean = true,
    val includeRawData: Boolean = false
)

/**
 * 自动备份的判定逻辑。纯函数，不碰文件系统也不碰 Android，方便覆盖边界：
 * 首次启动、恰好到期、时钟回拨、未启用。
 */
internal object AutoBackupPolicy {
    const val MIN_INTERVAL_HOURS = 1
    const val MAX_INTERVAL_HOURS = 168
    private const val HOUR_MS = 3_600_000L
    private val FILE_STAMP_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.US)

    fun normalizeInterval(hours: Int): Int = hours.coerceIn(MIN_INTERVAL_HOURS, MAX_INTERVAL_HOURS)

    fun isDue(config: AutoBackupConfig, now: Long, lastBackupAt: Long): Boolean {
        if (!config.enabled) return false
        if (lastBackupAt <= 0L) return true
        // 时钟回拨或游标来自未来：重算一次，避免永久不再备份。
        if (lastBackupAt > now) return true
        return now - lastBackupAt >= normalizeInterval(config.intervalHours) * HOUR_MS
    }

    /** 返回下一次到期的绝对时间；从未备份过时返回 null，表示「可以立刻执行」。 */
    fun nextDueAt(config: AutoBackupConfig, lastBackupAt: Long): Long? {
        if (!config.enabled) return null
        if (lastBackupAt <= 0L) return null
        return lastBackupAt + normalizeInterval(config.intervalHours) * HOUR_MS
    }

    fun archiveFileName(now: Long, incremental: Boolean, zone: ZoneId = ZoneId.systemDefault()): String {
        val stamp = FILE_STAMP_FORMAT.format(Instant.ofEpochMilli(now).atZone(zone))
        val kind = if (incremental) "delta" else "full"
        return "index_record_backup_${kind}_$stamp.zip"
    }
}
