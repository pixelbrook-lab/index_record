package com.melonhu.indexrecord.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ImageCacheTrimTest {

    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    @Test
    fun unlimitedLimitDeletesNothing() {
        val dir = tempFolder.newFolder("cache")
        val f1 = writeImg(dir, "a.img", 100, 1000L)
        val f2 = writeImg(dir, "b.img", 100, 2000L)

        val freed = trimImageCacheDirectory(dir, maxBytes = 0L)
        assertEquals(0L, freed)
        assertTrue(f1.exists())
        assertTrue(f2.exists())
    }

    @Test
    fun trimsOldestFilesAndPreservesProtectedFile() {
        val dir = tempFolder.newFolder("cache2")
        val oldest = writeImg(dir, "1.img", 60, 1000L)
        val protectedOld = writeImg(dir, "2.img", 60, 2000L)
        val middle = writeImg(dir, "3.img", 60, 3000L)
        val newest = writeImg(dir, "4.img", 60, 4000L)

        val freed = trimImageCacheDirectory(dir, maxBytes = 120L, preserveFile = protectedOld)
        assertEquals(120L, freed)
        assertFalse(oldest.exists())
        assertTrue(protectedOld.exists())
        assertFalse(middle.exists())
        assertTrue(newest.exists())
    }

    private fun writeImg(dir: File, name: String, sizeBytes: Int, lastModified: Long): File {
        val f = File(dir, name)
        f.writeBytes(ByteArray(sizeBytes))
        f.setLastModified(lastModified)
        return f
    }
}
