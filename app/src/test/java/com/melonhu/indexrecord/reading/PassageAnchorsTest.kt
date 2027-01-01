package com.melonhu.indexrecord.reading

import com.melonhu.indexrecord.data.model.RecordIdentity
import org.junit.Assert.*
import org.junit.Test

class PassageAnchorsTest {
    private val id=ShelfKey("demo",RecordIdentity.of("stage1st","stage1st_post_1"))
    @Test fun repeatedPassageUsesActualContextAfterReflow() {
        val text = listOf("红色封面第一章", "相同的正文", "另一篇完全不同的出处","相同的正文","此处继续")
        val saved=PassageAnchors.save(id,"position",text,3,0,120,"title",9876)!!
        val changed=listOf("插入前言")+text.take(3)+listOf("相同的\n正 文","此处继续")
        assertEquals(PassageAnchors.Spot(4,0),PassageAnchors.resolve(changed,saved))
        assertNull(PassageAnchors.resolve(listOf("相同的正文","相同的正文"),saved.copy(before="",after="")))
        assertNull(PassageAnchors.resolve(listOf("已修改"),saved))
    }
    @Test fun longParagraphOffsetsNeverSplitSurrogatePairs() {
        val blocks=listOf("字".repeat(599)+"😀"+"测试".repeat(500))
        val pieces=PassageAnchors.parts(blocks)
        assertEquals(blocks[0],pieces.joinToString(""){ it.quote })
        assertTrue(pieces.none { it.quote.first().isLowSurrogate() || it.quote.last().isHighSurrogate() })
        val saved=PassageAnchors.save(id,"position",blocks,0,599,30,"title",123)!!
        assertEquals(PassageAnchors.Spot(0,599),PassageAnchors.resolve(blocks,saved))
    }
}
