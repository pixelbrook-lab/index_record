package com.melonhu.indexrecord.logic

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import com.melonhu.indexrecord.BuildConfig
import com.melonhu.indexrecord.logic.export.*
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean

internal class RecordExportManager(
    context: Context,
    private val source: ExportSource = ObjectBoxExportSource()
) {
    private val app = context.applicationContext
    private val state = File(app.noBackupFilesDir, "archive-progress")

    fun exportMarkdownZip(
        outputStream: OutputStream,
        onProgress: (processed: Int, total: Int) -> Unit = { _, _ -> }
    ): MarkdownZipExportResult =
        MarkdownZipExporter(source).export(outputStream, onProgress = onProgress)

    private fun write(file: File, base: BackupCursor?, includeRaw: Boolean, progress: (Int, Int) -> Unit) =
        file.outputStream().use {
            IncrementalArchiveWriter(source).write(
                it, base, includeRaw, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE, onProgress = progress
            )
        }

    fun exportManual(
        uri: Uri, staged: File, includeRaw: Boolean,
        progress: (Int, Int) -> Unit, publish: (File) -> Unit
    ): ArchiveExportResult {
        val id = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull()
        val target = BackupChannel.manualDestination(uri.authority, id) + "/raw=" + includeRaw
        return BackupChannel(state, false).deliver(target,
            build = { base -> write(staged, base, includeRaw, progress) },
            publish = { publish(staged) }
        )
    }

    fun automatic(config: AutoBackupConfig, tree: Uri?): Boolean {
        val root = File(app.getExternalFilesDir(null) ?: app.filesDir, "index_record_export")
        val destination = tree?.toString() ?: root.absolutePath
        val channel = BackupChannel(state, true)
        if (!AutoBackupPolicy.isDue(config, System.currentTimeMillis(), channel.lastSuccess(destination))) return false
        val directory = if (tree == null) root else app.cacheDir
        check(directory.isDirectory || directory.mkdirs())
        val stage = File.createTempFile(".index-backup-", ".part", directory)
        try {
            channel.deliver(destination,
                build = { base -> write(stage, base, false) { _, _ -> } },
                publish = { result ->
                    val name = AutoBackupPolicy.archiveFileName(result.cursor.lastExportAt, result.incremental)
                    if (tree == null) {
                        val target = File(root, name)
                        if (target.exists()) throw IOException("Backup already exists")
                        Files.move(stage.toPath(), target.toPath())
                    } else {
                        publishToTree(tree, name, stage)
                    }
                }
            )
            return true
        } finally {
            stage.delete()
        }
    }

    private fun publishToTree(tree: Uri, name: String, stage: File) {
        val resolver = app.contentResolver
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val file = DocumentsContract.createDocument(resolver, parent, "application/zip", name)
            ?: throw IOException("Could not create backup")
        val output = resolver.openOutputStream(file, "wt") ?: throw IOException("Cannot open backup")
        output.use { dest -> stage.inputStream().use { check(it.copyTo(dest) == stage.length()) } }
    }
}

internal object AutoBackupRunner {
    private const val PREFS_NAME = "record_export"
    private const val KEY_ENABLED = "auto_backup_enabled"
    private const val KEY_INTERVAL_HOURS = "auto_backup_interval_hours"
    private const val TREE = "auto_backup_tree"
    private const val FAILED = "auto_backup_failed"
    private val running = AtomicBoolean()

    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, false)
    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }
    fun intervalHours(context: Context): Int =
        AutoBackupPolicy.normalizeInterval(prefs(context).getInt(KEY_INTERVAL_HOURS, 24))
    fun setIntervalHours(context: Context, hours: Int) {
        prefs(context).edit().putInt(KEY_INTERVAL_HOURS, AutoBackupPolicy.normalizeInterval(hours)).apply()
    }

    fun tree(context: Context) = prefs(context).getString(TREE, null)?.let(Uri::parse)
    fun failed(context: Context) = prefs(context).getBoolean(FAILED, false)

    fun setTree(context: Context, uri: Uri?) {
        val old = tree(context)
        val resolver = context.contentResolver
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        if (uri != null) {
            resolver.takePersistableUriPermission(uri, flags)
            check(resolver.persistedUriPermissions.any { it.uri == uri && it.isWritePermission })
        }
        prefs(context).edit().putString(TREE, uri?.toString()).remove(FAILED).apply()
        if (old != null && old != uri) runCatching { resolver.releasePersistableUriPermission(old, flags) }
    }

    fun runIfDue(context: Context) {
        val app = context.applicationContext
        if (!isEnabled(app) || !running.compareAndSet(false, true)) return
        val target = tree(app)
        Thread {
            try {
                val config = AutoBackupConfig(enabled = true, intervalHours = intervalHours(app))
                if (RecordExportManager(app).automatic(config, target) && tree(app) == target) {
                    prefs(app).edit().remove(FAILED).apply()
                }
            } catch (e: Exception) {
                if (tree(app) == target) prefs(app).edit().putBoolean(FAILED, true).apply()
                Log.w("AutoBackup", "Backup failed: " + e.javaClass.simpleName)
            } finally {
                running.set(false)
            }
        }.apply {
            name = "index_record_auto_backup"
            priority = Thread.MIN_PRIORITY
        }.start()
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
