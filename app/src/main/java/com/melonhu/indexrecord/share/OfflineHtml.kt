package com.melonhu.indexrecord.share

import java.io.File
import java.io.FilterOutputStream
import java.io.OutputStream
import java.util.Base64

internal object OfflineHtml {
    fun escape(s:String)=s.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;")
        .replace("\"","&quot;").replace("'","&#39;")

    fun base64(out:OutputStream, file:File) {
        val sink=object:FilterOutputStream(out){
            override fun close(){flush()}
            override fun write(b:ByteArray,off:Int,len:Int){out.write(b,off,len)}
        }
        Base64.getEncoder().wrap(sink).use { encoded -> file.inputStream().use { it.copyTo(encoded) } }
    }
}
