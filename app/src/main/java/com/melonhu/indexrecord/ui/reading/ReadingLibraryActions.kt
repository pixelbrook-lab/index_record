package com.melonhu.indexrecord.ui.reading

import androidx.compose.runtime.Composable
import com.melonhu.indexrecord.data.model.RecordContent
import com.melonhu.indexrecord.data.model.RecordIdentity

@Composable
internal fun ReadingActions(record: RecordContent) = Unit

@Composable
internal fun ReadingLibraryCollection(onOpen: (RecordIdentity) -> Unit) = Unit
