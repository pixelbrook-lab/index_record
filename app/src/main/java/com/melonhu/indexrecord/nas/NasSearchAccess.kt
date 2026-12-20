package com.melonhu.indexrecord.nas

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Revalidate the exact library on every request, including facet lookups and late responses. */
internal object NasSearchAccess {
    @Volatile var allowed: (NasConfigSnapshot) -> Boolean = { true }
    @Volatile var header: (NasConfigSnapshot) -> String? = { null }

    @Volatile var minimum: (NasConfigSnapshot) -> Long? = { null }
    @Volatile var deniedReason: (NasConfigSnapshot) -> SearchIssue = { SearchIssue.LIBRARY_CHANGED }
    @Volatile var conflict: (NasConfigSnapshot) -> Unit = {}
    @Volatile var probeWhenUnknown: () -> Unit = {}
    @Volatile var sources: (NasConfigSnapshot) -> Set<String>? = { null }

    private val generation = MutableStateFlow(0L)
    val revision = generation.asStateFlow()
    fun invalidate() { generation.update { it + 1 } }
}
