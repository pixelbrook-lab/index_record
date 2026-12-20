package com.pixelbrook.indexrecord.drop

import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import java.io.File
import java.io.FileNotFoundException

internal const val AUTHORITY = "com.pixelbrook.indexrecord.drop.documents"
internal fun Context.prefs() = getSharedPreferences("inbox", Context.MODE_PRIVATE)
internal fun Context.pairing() = prefs().getString("pair",null)?.let { Pairing.parse(it) }
internal fun Context.queue(pair: Pairing) = DropQueue(File(noBackupFilesDir,"spool"),pair.scope)

class InboxProvider : DocumentsProvider() {
    private val columns = arrayOf(Document.COLUMN_DOCUMENT_ID,Document.COLUMN_DISPLAY_NAME,
        Document.COLUMN_MIME_TYPE,Document.COLUMN_SIZE,Document.COLUMN_FLAGS,Document.COLUMN_LAST_MODIFIED)
    private val callbacks by lazy { Handler(HandlerThread("zip-close").apply { start() }.looper) }
    private val app get() = requireNotNull(context)
    private fun queue() = app.queue(app.pairing() ?: throw FileNotFoundException("请先配对"))
    override fun onCreate() = true

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val cols = projection ?: arrayOf(Root.COLUMN_ROOT_ID,Root.COLUMN_DOCUMENT_ID,Root.COLUMN_TITLE,
            Root.COLUMN_ICON,Root.COLUMN_FLAGS,Root.COLUMN_MIME_TYPES,Root.COLUMN_SUMMARY)
        val result = MatrixCursor(cols)
        val pair = app.pairing() ?: return result
        val root = app.queue(pair).root
        result.addRow(cols.map { when(it) {
            Root.COLUMN_ROOT_ID,Root.COLUMN_DOCUMENT_ID -> root
            Root.COLUMN_TITLE -> app.getString(R.string.root_name)
            Root.COLUMN_SUMMARY -> "投递备份 ZIP · " + pair.origin.substringAfter("://")
            Root.COLUMN_ICON -> R.drawable.drop_icon
            Root.COLUMN_FLAGS -> Root.FLAG_SUPPORTS_CREATE or Root.FLAG_SUPPORTS_IS_CHILD
            Root.COLUMN_MIME_TYPES -> "application/zip"
            else -> null
        } })
        return result
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val cols = projection ?: columns
        val queue = queue()
        val item = if (documentId == queue.root) null else queue.resolve(documentId)
        val result = MatrixCursor(cols)
        result.addRow(cols.map { when(it) {
            Document.COLUMN_DOCUMENT_ID -> documentId
            Document.COLUMN_DISPLAY_NAME -> item?.name ?: app.getString(R.string.root_name)
            Document.COLUMN_MIME_TYPE -> if (item == null) Document.MIME_TYPE_DIR else "application/zip"
            Document.COLUMN_SIZE -> item?.let { maxOf(it.zip.length(),it.partial.length()) }
            Document.COLUMN_LAST_MODIFIED -> item?.created
            Document.COLUMN_FLAGS -> when {
                item == null -> Document.FLAG_DIR_SUPPORTS_CREATE
                item.waiting.isFile -> Document.FLAG_SUPPORTS_WRITE
                else -> 0
            }
            else -> null
        } })
        return result
    }

    // Write-only destination. Another app must not be able to enumerate existing backups.
    override fun queryChildDocuments(parentDocumentId:String,projection:Array<out String>?,sortOrder:String?):Cursor {
        if (parentDocumentId != queue().root) throw FileNotFoundException()
        return MatrixCursor(projection ?: columns)
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
        val queue = queue()
        return parentDocumentId == queue.root && runCatching { queue.resolve(documentId) }.isSuccess
    }

    override fun createDocument(parentDocumentId:String, mimeType:String, displayName:String):String {
        val queue = queue()
        if (parentDocumentId != queue.root || mimeType !in setOf("application/zip","application/x-zip-compressed"))
            throw FileNotFoundException("只接收小茵备份")
        return queue.create(displayName).id
    }

    override fun openDocument(documentId:String, mode:String, signal:CancellationSignal?):ParcelFileDescriptor {
        signal?.throwIfCanceled()
        if (mode !in setOf("w","wt","rw","rwt")) throw FileNotFoundException("仅用于投递新文件")
        val item = queue().resolve(documentId)
        val file = item.begin()
        val flags = ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_TRUNCATE
        return ParcelFileDescriptor.open(file,flags,callbacks) { error ->
            try {
                item.seal(error != null)
                if (error == null) TransferService.schedule(app)
            } catch (_: Exception) {
                item.status("投递未完成，打开归档助手重试")
            }
        }
    }
}
