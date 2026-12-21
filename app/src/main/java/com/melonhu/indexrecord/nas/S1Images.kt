package com.melonhu.indexrecord.nas

import android.content.Context
import android.graphics.BitmapFactory
import com.melonhu.indexrecord.data.model.RecordContent
import com.melonhu.indexrecord.data.model.bodyFormat
import com.melonhu.indexrecord.markdown.collectImageUrls
import com.melonhu.indexrecord.markdown.contentToMdAst
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Response
import okhttp3.ResponseBody
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import java.io.File
import java.io.InputStream
import java.util.UUID

/** Full-size forum attachments only. Never pair thumbnails, signed URLs or similarly named files. */
internal object S1Images {
    const val MAX_BYTES = 16L * 1024 * 1024
    private val path = Regex("""/forum/\d{6}/\d{1,2}/[A-Za-z0-9_-]+\.(?:jpe?g|png|webp|gif)""", RegexOption.IGNORE_CASE)

    // A displayed placeholder should retry only when that attachment becomes available.
    private val _available = MutableStateFlow<Pair<String,Set<String>>>("" to emptySet())
    val available = _available.asStateFlow()

    fun markStored(archive: String, raw: String) {
        val path = key(raw) ?: return
        _available.update { (library, existing) ->
            val recent = if (library == archive) existing else emptySet()
            if (path in recent) archive to recent
            else archive to (recent.takeLastKeys() + path)
        }
    }

    private fun Set<String>.takeLastKeys() = if (size < 128) this else drop(size - 127).toSet()

    fun preferSaved(archive:String?, raw:String):Boolean {
        val (id, entries) = available.value
        return id == archive && key(raw) in entries
    }

    fun key(raw: String): String? {
        val url = raw.toHttpUrlOrNull() ?: return null
        if (url.host !in setOf("img.stage1st.com","img.saraba1st.com") ||
            url.username.isNotEmpty() || url.password.isNotEmpty() ||
            url.port != (if (url.isHttps) 443 else 80) || url.query != null || url.fragment != null ||
            !path.matches(url.encodedPath)) return null
        return url.encodedPath
    }

    fun sources(record: RecordContent): List<String> {
        if(record.platform!="stage1st") return emptyList()
        val fmt=record.bodyFormat()
        return runCatching {
            contentToMdAst(record.content, fmt.renderingFormat, fmt.enableMath).collectImageUrls()
                .filter { key(it)!=null }.distinctBy { key(it) }.take(100)
        }.getOrDefault(emptyList())
    }

    fun stage(context: Context, archive: String, url: String, input: InputStream): Boolean {
        require(key(url)!=null)
        val token="s1_"+UUID.randomUUID().toString().replace("-", "")
        val file=File(NasMediaRelayManager.stagingDir(context), "$token.bin")
        var accepted=false
        try {
            file.outputStream().buffered().use { dest->
                val buffer=ByteArray(16*1024)
                var size=0L
                while(true) {
                    val n=input.read(buffer)
                    if(n<0)break
                    size+=n
                    if(size>MAX_BYTES) return false
                    dest.write(buffer,0,n)
                }
            }
            accepted=publish(context,archive,url,token,file)
            return accepted
        }finally{ if(!accepted)file.delete() }
    }

    private fun publish(context: Context, archive:String, url:String, token:String, file:File):Boolean {
        val image=BitmapFactory.Options().apply { inJustDecodeBounds=true }
        BitmapFactory.decodeFile(file.absolutePath,image)
        val type=image.outMimeType?:return false
        if(image.outHeight<1 || image.outWidth<1 || image.outHeight.toLong()*image.outWidth>100_000_000L ||
            type !in setOf("image/jpeg","image/png","image/gif","image/webp"))return false
        return NasMediaRelayManager.enqueueFromProvider(context,token,url,"stage1st",type,archive)
    }

    /** Mirror completed image reads in Index Record itself. The reader must not block on NAS. */
    fun onImage(context:Context, archive:String, raw:String, response:Response):Response {
        val source=key(raw)?:return response
        if (response.code!=200 || key(response.request.url.toString())!=source ||
            NasMediaRelayManager.isUrlRecentlyHandled(raw))return response
        val body=response.body?:return response
        val len=body.contentLength()
        if (len==0L || len>MAX_BYTES || body.contentType()?.type!="image") return response
        val token="s1_"+UUID.randomUUID().toString().replace("-","")
        val file=File(NasMediaRelayManager.stagingDir(context), "$token.bin")
        val copy=runCatching{file.outputStream().buffered()}.getOrNull()?:return response
        val stream = object:ForwardingSource(body.source()){
            var remaining=if(len<0L)MAX_BYTES else len
            var writing=true
            fun end(complete:Boolean){
                if(!writing)return
                writing=false
                val ok=runCatching{
                    copy.close()
                    complete && publish(context,archive,raw,token,file)
                }.getOrDefault(false)
                if(!ok)file.delete()
            }
            override fun read(sink:Buffer,byteCount:Long):Long{
                val n=try{super.read(sink,byteCount)}catch(e:Exception){end(false);throw e}
                if(writing) {
                    if(n<0 || n>remaining) end(n<0 && len<0 && remaining<MAX_BYTES)
                    else try{
                        sink.copyTo(copy,sink.size-n,n)
                        remaining-=n
                        if(remaining==0L && len>=0)end(true)
                    }catch(_:Exception){ end(false) }
                }
                return n
            }
            override fun close(){end(false);super.close()}
        }.buffer()
        val wrapped=object:ResponseBody(){
            override fun contentType()=body.contentType()
            override fun contentLength()=len
            override fun source()=stream
        }
        return response.newBuilder().body(wrapped).build()
    }
}
