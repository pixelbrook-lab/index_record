package com.melonhu.indexrecord.nas

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Revalidate the exact library on every request, including facet lookups and late responses. */
internal object NasSearchAccess {
    @Volatile var allowed: (NasConfigSnapshot) -> Boolean = { true }
    @Volatile var header: (NasConfigSnapshot) -> String? = { null }

    private val generation = MutableStateFlow(0L)
    val revision = generation.asStateFlow()
    fun invalidate() { generation.update { it + 1 } }
}
