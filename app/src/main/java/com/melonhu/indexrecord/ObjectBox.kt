package com.melonhu.indexrecord

import android.content.Context
import android.os.Process
import android.util.Log
import com.melonhu.indexrecord.data.model.MyObjectBox // 编译后自动生成的
import io.objectbox.BoxStore
import io.objectbox.BoxStoreBuilder
import io.objectbox.android.AndroidObjectBrowser

/**
 * 全局单例，用于管理数据库连接
 */
internal object ArchiveCapacity {
    // The file grows with writes. The mapping must fit the process, including on a
    // 64-bit device running a 32-bit APK. Keep the existing limit in that case.
    fun limitKiB(is64Bit: Boolean): Long =
        if (is64Bit) 8L * 1024 * 1024 else BoxStoreBuilder.DEFAULT_MAX_DB_SIZE_KBYTE.toLong()

    fun configure(builder: BoxStoreBuilder, is64Bit: Boolean): BoxStoreBuilder =
        builder.maxSizeInKByte(limitKiB(is64Bit))

    fun nearingLimit(bytes: Long, limitKiB: Long) = bytes >= limitKiB * 1024L * 9 / 10
}

object ObjectBox {
    internal val limitKiB: Long get() = ArchiveCapacity.limitKiB(Process.is64Bit())
    lateinit var store: BoxStore
        private set

    val isInitialized: Boolean
        get() = ::store.isInitialized

    @Synchronized
    fun init(context: Context) {
        if (!::store.isInitialized) {
            store = ArchiveCapacity.configure(MyObjectBox.builder(), Process.is64Bit())
                .androidContext(context.applicationContext)
                .build()

            if (BuildConfig.DEBUG) {
                val started = AndroidObjectBrowser(store).start(context.applicationContext)
                Log.i("ObjectBox", "ObjectBrowser started: $started")
            }
        }
    }
}
