package com.melonhu.indexrecord.logic

import android.content.Context
import com.melonhu.indexrecord.BuildConfig
import com.melonhu.indexrecord.logic.export.ArchiveExportResult
import com.melonhu.indexrecord.logic.export.AutoBackupConfig
import com.melonhu.indexrecord.logic.export.AutoBackupPolicy
import com.melonhu.indexrecord.logic.export.BackupCursor
import com.melonhu.indexrecord.logic.export.BackupCursorStore
import com.melonhu.indexrecord.logic.export.ExportSource
import com.melonhu.indexrecord.logic.export.IncrementalArchiveWriter
import com.melonhu.indexrecord.logic.export.MarkdownZipExportResult
import com.melonhu.indexrecord.logic.export.MarkdownZipExporter
import java.io.File
import java.io.OutputStream

/**
 * 导出功能的 Android 入口：负责选目录、落盘、维护游标。
 * 真正的导出/增量判定都在 logic/export 下，与 Android 无关。
 */
internal class RecordExportManager(
    context: Context,
    private val source: ExportSource = ObjectBoxExportSource()
) {
    private val appContext = context.applicationContext
    private val cursorStore = BackupCursorStore(File(root(), CURSOR_FILE))

    /** 应用专属外部目录，用于自动备份等无需交互的增量存档。 */
    fun exportRoot(): File = root().also { it.mkdirs() }

    fun exportMarkdownZip(
        outputStream: OutputStream,
        onProgress: (processed: Int, total: Int) -> Unit = { _, _ -> }
    ): MarkdownZipExportResult =
        MarkdownZipExporter(source).export(outputStream, onProgress = onProgress)

    fun exportArchive(
        outputStream: OutputStream,
        incremental: Boolean,
        includeRawData: Boolean,
        saveCursor: Boolean = true,
        onProgress: (processed: Int, total: Int) -> Unit = { _, _ -> }
    ): ArchiveExportResult {
        val base = if (incremental) cursorStore.load() else null
        val result = IncrementalArchiveWriter(source).write(
            outputStream = outputStream,
            base = base,
            includeRawData = includeRawData,
            appVersionName = BuildConfig.VERSION_NAME,
            appVersionCode = BuildConfig.VERSION_CODE,
            onProgress = onProgress
        )
        if (saveCursor) {
            cursorStore.save(result.cursor)
        }
        return result
    }

    fun commitArchiveCursor(cursor: BackupCursor) {
        cursorStore.save(cursor)
    }

    fun lastExportAt(): Long = cursorStore.load()?.lastExportAt ?: 0L

    fun autoBackupFile(now: Long = System.currentTimeMillis()): File =
        File(root(), AutoBackupPolicy.archiveFileName(now, incremental = true))

    private fun root(): File =
        File(appContext.getExternalFilesDir(null) ?: appContext.filesDir, ROOT_DIR)

    private companion object {
        const val ROOT_DIR = "index_record_export"
        const val CURSOR_FILE = "backup-cursor.json"
    }
}

/**
 * 启动时检查一次自动备份。
 *
 * 刻意不引入 WorkManager：这个功能的目的是「别让数据只有一份副本」，不是精确准点；
 * 为一个自托管归档工具增加常驻调度依赖并不划算。代价是只有打开 App 才会触发。
 */
internal object AutoBackupRunner {
    private const val PREFS_NAME = "record_export"
    private const val KEY_ENABLED = "auto_backup_enabled"
    private const val KEY_INTERVAL_HOURS = "auto_backup_interval_hours"
    private const val DEFAULT_INTERVAL_HOURS = 24

    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun intervalHours(context: Context): Int =
        AutoBackupPolicy.normalizeInterval(prefs(context).getInt(KEY_INTERVAL_HOURS, DEFAULT_INTERVAL_HOURS))

    fun setIntervalHours(context: Context, hours: Int) {
        prefs(context).edit().putInt(KEY_INTERVAL_HOURS, AutoBackupPolicy.normalizeInterval(hours)).apply()
    }

    fun runIfDue(context: Context) {
        val appContext = context.applicationContext
        val config = AutoBackupConfig(
            enabled = isEnabled(appContext),
            intervalHours = intervalHours(appContext),
            incremental = true
        )
        if (!config.enabled) return

        val manager = RecordExportManager(appContext)
        if (!AutoBackupPolicy.isDue(config, System.currentTimeMillis(), manager.lastExportAt())) return
        Thread {
            runCatching {
                val target = manager.autoBackupFile()
                target.parentFile?.mkdirs()
                target.outputStream().use { stream ->
                    manager.exportArchive(stream, incremental = true, includeRawData = false)
                }
            }
        }.apply {
            name = "index_record_auto_backup"
            priority = Thread.MIN_PRIORITY
        }.start()
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
