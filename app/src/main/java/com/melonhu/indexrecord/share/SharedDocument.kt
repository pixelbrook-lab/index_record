package com.melonhu.indexrecord.share

import android.app.Activity
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * The Xiaomi chooser may route through the dual-app resolver. WeChat cannot always
 * resolve our app's FileProvider there. Publish the explicitly shared document via
 * Android's Downloads provider, keeping the file name and its real extension.
 */
internal object SharedDocument {
    suspend fun send(host: Activity, file: File, fmt: String, asFile: Boolean, label: String) {
        val contentUri = uri(host.applicationContext, file, fmt, asFile)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = intentType(fmt, asFile)
            putExtra(Intent.EXTRA_STREAM, contentUri)
            putExtra(Intent.EXTRA_TITLE, file.name)
            clipData = ClipData.newUri(host.contentResolver, file.name, contentUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        host.startActivity(Intent.createChooser(send, label).apply {
            clipData = send.clipData
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        })
    }

    fun mime(fmt:String)=when(fmt) {
        "pdf" -> "application/pdf"
        "html" -> "text/html"
        "md" -> "text/markdown"
        else -> throw IllegalArgumentException("不支持的格式")
    }

    fun intentType(fmt:String, asFile:Boolean):String =
        if(asFile && (fmt=="html" || fmt=="md")) "application/octet-stream" else mime(fmt)

    suspend fun uri(context:Context, file:File, fmt:String, asFile:Boolean):Uri = withContext(Dispatchers.IO) {
        require(file.extension==fmt && file.isFile && file.length()>0)
        if(!asFile || Build.VERSION.SDK_INT<Build.VERSION_CODES.Q) {
            return@withContext FileProvider.getUriForFile(context,context.packageName+".fileprovider",file)
        }
        val table=MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val resolver=context.contentResolver
        val folder=Environment.DIRECTORY_DOWNLOADS+"/小茵分享/"
        val columns=arrayOf(MediaStore.MediaColumns._ID,MediaStore.MediaColumns.SIZE)
        val name=file.name
        val hash by lazy { digest(file.inputStream()) }
        // Reuse only our own unmodified copy. Never replace or delete a user's file.
        val same=runCatching {
            resolver.query(table,columns,
                "_display_name = ? AND relative_path = ? AND owner_package_name = ? AND is_pending = 0",
                arrayOf(name,folder,context.packageName),null)?.use { cursor->
                var existing:Uri?=null
                while(cursor.moveToNext()){
                    if(cursor.getLong(1)!=file.length())continue
                    val candidate=android.content.ContentUris.withAppendedId(table,cursor.getLong(0))
                    if(resolver.openInputStream(candidate)?.let{digest(it).contentEquals(hash)}==true){
                        existing=candidate;break
                    }
                }
                existing
            }
        }.getOrNull()
        if(same!=null)return@withContext same
        val values=ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME,name)
            put(MediaStore.MediaColumns.MIME_TYPE,mime(fmt))
            put(MediaStore.MediaColumns.RELATIVE_PATH,folder)
            put(MediaStore.MediaColumns.IS_PENDING,1)
        }
        val target=resolver.insert(table,values)?:throw IOException("无法创建下载文件")
        try {
            val copied=resolver.openOutputStream(target,"w")?.use{out->file.inputStream().use { it.copyTo(out) }}
            check(copied==file.length())
            check(resolver.openInputStream(target)?.let{digest(it).contentEquals(hash)}==true)
            val publish=ContentValues().apply {put(MediaStore.MediaColumns.IS_PENDING,0)}
            check(resolver.update(target,publish,null,null)==1)
            target
        } catch (error:Throwable) {
            runCatching{resolver.delete(target,null,null)}
            throw error
        }
    }

    private fun digest(input:java.io.InputStream):ByteArray=input.use { stream ->
        val hash=MessageDigest.getInstance("SHA-256")
        val buffer=ByteArray(32768)
        while(true){
            val size=stream.read(buffer)
            if(size<0)break
            hash.update(buffer,0,size)
        }
        hash.digest()
    }
}
