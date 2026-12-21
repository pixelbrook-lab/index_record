package com.melonhu.indexrecord.nas

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.melonhu.indexrecord.data.model.UniversalRecord
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class MediaStatusTest {
    @get:Rule val tmp = TemporaryFolder()
    private val url="https://img.stage1st.com/forum/202612/21/a_9.jpg"
    @Test fun forumOriginalOnly(){
        val mirror=url.replace("stage1st","saraba1st")
        assertEquals("/forum/202612/21/a_9.jpg",S1Images.key(url))
        assertEquals(S1Images.key(url),S1Images.key(mirror))
        listOf(url+"?token=ignore",url+"#x",url.replace("img.","avatar."),
            url.replace("forum/","smiley/"),url.replace("img.","img.example.org/"),url.replace("jpg","svg"))
            .forEach {assertNull(S1Images.key(it))}
        val r=UniversalRecord(platform="stage1st",recordType="post",platformId="stage1st_post_3",
            contentFormat="html",content="<p><img src='$url'><img src='$mirror'><img src='https://static.saraba1st.com/image/smiley/face2017/001.png'></p>")
        assertEquals(listOf(url),S1Images.sources(r))
    }
    @Test fun oldOutboxUpgradeRetainsRowsAndHasNoInventedTime(){
        val f=File(tmp.root,"old.sqlite")
        BundledSQLiteDriver().open(f.path).use { conn ->
            conn.prepare("CREATE TABLE pending(seq INTEGER PRIMARY KEY AUTOINCREMENT,kind INTEGER NOT NULL,row_id INTEGER NOT NULL,fresh INTEGER NOT NULL,UNIQUE(kind,row_id))").use{it.step()}
            conn.prepare("INSERT INTO pending VALUES(1,1,9,1)").use{it.step()}
        }
        NasOutbox(f).use { queue->
            assertEquals(1L,queue.status().pendingRecords)
            assertEquals(0L,queue.status().oldestWaitingAt)
            queue.enqueue(longArrayOf(9),longArrayOf(28))
            assertEquals(1L,queue.status().pendingSnapshots)
            assertTrue(queue.status().oldestWaitingAt>0L)
        }
        NasOutbox(f).use { queue -> assertTrue(queue.status().oldestWaitingAt>0L) }
    }

    @Test fun pendingImageCannotMigrateSilentlyWithConfig()=runBlocking {
        val dir=tmp.newFolder()
        val bin=File(dir,"local.bin").apply{writeBytes(byteArrayOf(1,2))}
        File(dir,"local.meta").writeText(url+"\nimage/jpeg\nstage1st\nold-id")
        val cfg=NasConfigSnapshot(enabled=true,lanBaseUrl="http://192.168.1.100:8787",bearerToken="test",mediaRelayEnabled=true)
        val prev=NasSearchAccess.header
        val mgr=NasMediaRelayManager
        try{
            NasSearchAccess.header={"new-id"}
            mgr.drainDirectoryLocked(dir,{cfg},{true},{_,_->error("no upload to other archive")},{_,_->error("wrong archive")})
            assertTrue(bin.exists())
            NasSearchAccess.header={"old-id"}
            mgr.drainDirectoryLocked(dir,{cfg},{false},{_,_->error("not on wifi")},{_,_->error("no wifi")})
            assertTrue(bin.exists())
            mgr.drainDirectoryLocked(dir,{cfg},{true},{_,_->emptySet()},{_,item->
                assertEquals("old-id",item.archive)
                NasMediaUploadResult(true)
            })
            assertFalse(bin.exists())
        }finally{NasSearchAccess.header=prev;mgr.resetForTest()}
    }
}
