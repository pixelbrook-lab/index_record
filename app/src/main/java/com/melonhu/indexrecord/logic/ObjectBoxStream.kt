package com.melonhu.indexrecord.logic

import io.objectbox.Box
import io.objectbox.Property

internal const val OBJECTBOX_STREAM_CHUNK_SIZE = 500L

/**
 * 基于主键游标分块遍历（O(N)），避免 find(offset, limit) 在大数据量下的 O(N^2) 退化。
 */
internal inline fun <T> Box<T>.streamById(
    idProp: Property<T>,
    crossinline idOf: (T) -> Long,
    crossinline consumer: (T) -> Unit
) {
    val query = query().greater(idProp, 0L).order(idProp).build()
    try {
        var lastId = 0L
        while (true) {
            query.setParameter(idProp, lastId)
            val chunk = query.find(0L, OBJECTBOX_STREAM_CHUNK_SIZE)
            if (chunk.isEmpty()) break
            for (item in chunk) consumer(item)
            lastId = idOf(chunk.last())
        }
    } finally {
        query.close()
    }
}
