package com.melonhu.indexrecord.sync

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.util.Log
import io.objectbox.Box
import com.melonhu.indexrecord.ObjectBox
import com.melonhu.indexrecord.data.model.RawData
import com.melonhu.indexrecord.diagnostics.DiagnosticProtocol
import com.melonhu.indexrecord.logic.DiagnosticsRecorder
import java.io.FileInputStream


object RecordSyncBridge : Binder() {
    private const val TAG = "RecordSyncBridge"
    const val DESCRIPTOR = "com.melonhu.indexrecord.sync.IRecordSyncBridge"
    const val TRANSACTION_SYNC_FILE = Binder.FIRST_CALL_TRANSACTION + 1
    const val TRANSACTION_SYNC_STRING = Binder.FIRST_CALL_TRANSACTION + 2

    private var rawDataBox: Box<RawData>? = null

    fun init(context: Context) {
        try {
            ObjectBox.init(context)
            if (ObjectBox.store != null) {
                rawDataBox = ObjectBox.store.boxFor(RawData::class.java)
            }
            // 宿主进程可能先于 App.onCreate 送达诊断帧，这里保证单例已就绪。
            DiagnosticsRecorder.init(context)
        } catch (e: Exception) {
            Log.e(TAG, "Error initializing RecordSyncBridge", e)
        }
    }

    fun attachToBundle(bundle: Bundle) {
        bundle.putBinder("sync_binder", this)
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        when (code) {
            TRANSACTION_SYNC_FILE -> {
                data.enforceInterface(DESCRIPTOR)
                val url = data.readString().orEmpty()
                val hostApp = data.readString().orEmpty()
                val timestamp = data.readLong()
                val hasPfd = data.readInt() != 0
                val pfd = if (hasPfd) {
                    ParcelFileDescriptor.CREATOR.createFromParcel(data)
                } else null

                var success = false
                if (pfd != null) {
                    try {
                        val json = FileInputStream(pfd.fileDescriptor).use { fis ->
                            val bytes = fis.readBytes()
                            RawPayloadCodec.encode(bytes, hostApp)
                        }
                        success = saveRawData(url, hostApp, json, timestamp)
                    } catch (e: Exception) {
                        Log.e(TAG, "Error reading payload from PFD", e)
                    } finally {
                        try { pfd.close() } catch (_: Exception) {}
                    }
                }

                reply?.writeNoException()
                reply?.writeInt(if (success) 1 else 0)
                return true
            }
            TRANSACTION_SYNC_STRING -> {
                data.enforceInterface(DESCRIPTOR)
                val url = data.readString().orEmpty()
                val hostApp = data.readString().orEmpty()
                val timestamp = data.readLong()
                val json = data.readString().orEmpty()

                val success = saveRawData(url, hostApp, json, timestamp)
                reply?.writeNoException()
                reply?.writeInt(if (success) 1 else 0)
                return true
            }
            else -> return super.onTransact(code, data, reply, flags)
        }
    }

    private fun saveRawData(url: String, hostApp: String, json: String, timestamp: Long): Boolean {
        // 诊断帧走同一条通道，但不入库：它描述的是「采集链路本身」。
        if (DiagnosticProtocol.isDiagnosticUrl(url)) {
            DiagnosticsRecorder.recordFrame(url, json)
            return true
        }
        if (json.isBlank()) return false
        DiagnosticsRecorder.recordReceived(hostApp)
        val box = rawDataBox ?: run {
            try {
                if (ObjectBox.store != null) {
                    ObjectBox.store.boxFor(RawData::class.java).also { rawDataBox = it }
                } else null
            } catch (_: Exception) {
                null
            }
        } ?: return false

        return try {
            val entity = RawData(
                url = url,
                json = json,
                hostApp = hostApp,
                timestamp = if (timestamp > 0) timestamp else System.currentTimeMillis()
            )
            box.put(entity)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Error inserting RawData entity", e)
            false
        }
    }
}
