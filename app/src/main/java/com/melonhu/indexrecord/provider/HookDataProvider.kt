package com.melonhu.indexrecord.provider

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import com.melonhu.indexrecord.ObjectBox
import com.melonhu.indexrecord.data.model.RawData
import com.melonhu.indexrecord.diagnostics.DiagnosticProtocol
import com.melonhu.indexrecord.logic.DiagnosticsRecorder
import com.melonhu.indexrecord.nas.NasMediaRelayManager
import com.melonhu.indexrecord.nas.NasSettings
import io.objectbox.Box
import java.io.File
import java.io.FileNotFoundException
import com.melonhu.indexrecord.sync.RawPayloadCodec

class HookDataProvider : ContentProvider() {

    companion object {
        const val AUTHORITY = "com.melonhu.indexrecord.provider"
        val URI: Uri by lazy { Uri.parse("content://$AUTHORITY/raw_data") }
        val PAYLOAD_URI: Uri by lazy { Uri.parse("content://$AUTHORITY/raw_payload") }
        val MEDIA_RELAY_URI: Uri by lazy { Uri.parse("content://$AUTHORITY/media_relay") }
        val MEDIA_PAYLOAD_URI: Uri by lazy { Uri.parse("content://$AUTHORITY/media_payload") }
        const val METHOD_GET_MEDIA_RELAY_CONFIG = "get_media_relay_config"
        private val SAFE_TOKEN_REGEX = Regex("^[A-Za-z0-9_-]{1,64}$")

        internal fun isSafeToken(token: String?): Boolean =
            !token.isNullOrBlank() && SAFE_TOKEN_REGEX.matches(token)
    }

    private lateinit var rawDataBox: Box<RawData>

    override fun onCreate(): Boolean {
        context?.let { ctx ->
            ObjectBox.init(ctx)
            rawDataBox = ObjectBox.store.boxFor(RawData::class.java)
            DiagnosticsRecorder.init(ctx)
        }
        return true
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        if (method == METHOD_GET_MEDIA_RELAY_CONFIG) {
            return try {
                enforceCallerAllowed()
                NasSettings.init(ctx)
                val cfg = NasSettings.current()
                Bundle().apply {
                    putBoolean("enabled", cfg.isConfigured && cfg.mediaRelayEnabled)
                    putBoolean("wifiOnly", cfg.mediaRelayWifiOnly)
                }
            } catch (_: SecurityException) {
                null
            }
        }
        return super.call(method, arg, extras)
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val ctx = context ?: return null
        val segments = uri.pathSegments ?: return null
        if (segments.size != 2) return null
        val bucket = segments[0]
        if (bucket != "raw_payload" && bucket != "media_payload") return null
        if (!mode.contains("w")) throw FileNotFoundException()
        enforceCallerAllowed()

        val token = segments[1]
        if (!isSafeToken(token)) throw FileNotFoundException("Invalid token")
        val dir = if (bucket == "media_payload") {
            NasMediaRelayManager.stagingDir(ctx)
        } else {
            File(ctx.cacheDir, "hook_payload").also { if (!it.exists()) it.mkdirs() }
        }
        val file = File(dir, "$token.bin")
        return ParcelFileDescriptor.open(
            file,
            ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE or ParcelFileDescriptor.MODE_WRITE_ONLY
        )
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? {
        values ?: return null
        val firstSegment = uri.pathSegments?.firstOrNull()
        if (firstSegment == "media_relay") {
            val ctx = context ?: return null
            return try {
                enforceCallerAllowed()
                val token = values.getAsString("payloadToken").orEmpty()
                val url = values.getAsString("url").orEmpty()
                val host = values.getAsString("hostApp").orEmpty()
                val contentType = values.getAsString("contentType").orEmpty()
                if (!isSafeToken(token) || url.isBlank()) return null
                val ok = NasMediaRelayManager.enqueueFromProvider(ctx, token, url, host, contentType)
                if (ok) Uri.withAppendedPath(uri, token) else null
            } catch (e: Exception) {
                e.printStackTrace()
                null
            }
        }
        if (!::rawDataBox.isInitialized) return null
        try {
            enforceCallerAllowed()
            val url = values.getAsString("url") ?: ""
            val host = values.getAsString("hostApp") ?: ""
            if (DiagnosticProtocol.isDiagnosticUrl(url)) {
                DiagnosticsRecorder.recordFrame(url, values.getAsString("json") ?: "")
                return Uri.withAppendedPath(uri, "diagnostic")
            }
            DiagnosticsRecorder.recordReceived(host)
            val timestamp = (values.getAsLong("timestamp")
                ?: values.getAsString("timestamp")?.toLongOrNull())
                ?: System.currentTimeMillis()
            val payloadToken = values.getAsString("payloadToken")
            val json = if (!payloadToken.isNullOrBlank()) {
                if (!isSafeToken(payloadToken)) return null
                val dir = File(context!!.cacheDir, "hook_payload")
                val file = File(dir, "$payloadToken.bin")
                if (!file.exists()) return null
                val bytes = file.readBytes()
                file.delete()
                RawPayloadCodec.encode(bytes, host)
            } else {
                values.getAsString("json") ?: ""
            }

            val entity = RawData(
                url = url,
                json = json,
                hostApp = host,
                timestamp = timestamp
            )
            val id = rawDataBox.put(entity)
            // 转存成功后由数据库变更订阅异步触发解析，不阻塞宿主的 Binder 调用。
            return Uri.withAppendedPath(uri, id.toString())
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return null
    }

    private fun enforceCallerAllowed() {
        val ctx = context ?: return
        val uid = Binder.getCallingUid()
        val pkgs = ctx.packageManager.getPackagesForUid(uid)?.toSet().orEmpty()
        val allow = com.melonhu.indexrecord.data.PlatformCatalog.hostPackages.toSet() + ctx.packageName
        if (pkgs.none { it in allow }) throw SecurityException("caller not allowed")
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
