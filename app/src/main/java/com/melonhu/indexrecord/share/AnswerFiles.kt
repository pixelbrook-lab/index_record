package com.melonhu.indexrecord.share

import android.content.Context
import android.graphics.BitmapFactory
import android.text.TextUtils
import android.util.Base64
import android.util.Base64OutputStream
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** The article is supplied by the current screen. Only explicit Zhihu CDN images may be fetched. */
internal object AnswerFiles {
    private const val MAX_PHOTOS = 60
    private const val MAX_IMAGE = 10*1024*1024
    private const val MAX_TOTAL = 48*1024*1024
    private val cdn by lazy {
        OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .connectTimeout(4,TimeUnit.SECONDS).readTimeout(7,TimeUnit.SECONDS)
            .callTimeout(10,TimeUnit.SECONDS).retryOnConnectionFailure(false).build()
    }

    data class Ready(val file:File, val clip:AnswerClip, val pdf:AnswerPdf.Result, val images:Map<String,File>)

    fun prune(context: Context) {
        val before=System.currentTimeMillis()-24*60*60*1000L
        for (folder in listOf("answer-shares","answer-images")) File(context.cacheDir,folder).listFiles()?.filter { it.isDirectory && it.lastModified()<before &&
            it.name.matches(Regex("[0-9a-f-]{36}")) }?.forEach { it.deleteRecursively() }
    }

    private fun download(raw:String,file:File, budget:AtomicInteger):File? {
        val url=AnswerClip.photoUrl(raw)?:return null
        val request=Request.Builder().url(url).header("Referer","https://www.zhihu.com/")
            .header("Accept","image/webp,image/jpeg,image/png,image/*").build()
        cdn.newCall(request).execute().use { response ->
            if(!response.isSuccessful)return null
            val body=response.body?:return null
            if(body.contentLength()>MAX_IMAGE)return null
            val source=body.byteStream()
            file.outputStream().use { dest ->
                val buffer=ByteArray(16384)
                var written=0
                while(true){
                    val n=source.read(buffer)
                    if(n<0)break
                    written+=n
                    if(written>MAX_IMAGE || budget.addAndGet(-n)<0)return null
                    dest.write(buffer,0,n)
                }
            }
        }
        val meta=BitmapFactory.Options().apply{inJustDecodeBounds=true}
        BitmapFactory.decodeFile(file.path,meta)
        if(meta.outWidth<=0 || meta.outHeight<=0 || meta.outWidth.toLong()*meta.outHeight>100_000_000L)return null
        if(meta.outMimeType !in setOf("image/jpeg","image/png","image/webp","image/gif"))return null
        return file
    }

    suspend fun prepare(context:Context,clip:AnswerClip,includeImages:Boolean,progress:(String)->Unit):Ready =
        withContext(Dispatchers.IO){
            prune(context)
            val root=File(context.cacheDir,"answer-shares/"+UUID.randomUUID()).apply { check(mkdirs()) }
            val photoRoot=File(context.cacheDir,"answer-images/"+root.name).apply{check(mkdirs())}
            val images=java.util.concurrent.ConcurrentHashMap<String,File>()
            val active=currentCoroutineContext()
            try {
                if(includeImages){
                    val urls=clip.photos.map { it.url }.distinct().take(MAX_PHOTOS)
                    val waiting=Semaphore(3)
                    val completed=AtomicInteger()
                    val budget=AtomicInteger(MAX_TOTAL)
                    withTimeoutOrNull(32_000L){
                        urls.mapIndexed { index,url->async {
                            waiting.withPermit {
                                ensureActive()
                                if(budget.get()>0){
                                    val loaded=runCatching{download(url,File(photoRoot,"p$index"),budget)}.getOrNull()
                                    if(loaded!=null)images[url]=loaded
                                }
                                progress("整理配图　${completed.incrementAndGet()} / ${urls.size}")
                            }
                        }}.awaitAll()
                    }
                }
                progress("按手机屏幕宽度排版…")
                val file=File(root,clip.fileName)
                val result=file.outputStream().buffered().use { stream->
                    AnswerPdf(context).render(clip,images,stream){active.ensureActive()}
                }
                Ready(file,clip,result,images)
            } catch(t:Throwable) {
                root.deleteRecursively()
                photoRoot.deleteRecursively()
                throw t
            }
        }

    fun alternate(doc:Ready,fmt:String):File{
        require(fmt=="html"||fmt=="md")
        val file=File(doc.file.parentFile,doc.file.nameWithoutExtension+"."+fmt)
        if(file.isFile)return file
        val tmp=File(file.parentFile,".$fmt.tmp")
        tmp.outputStream().buffered().use { out->
            fun emit(text:String){out.write(text.toByteArray())}
            fun esc(text:String)=TextUtils.htmlEncode(text)
            val html=fmt=="html"
            val item=doc.clip
            if(html) emit("""<!doctype html><html lang="zh-CN"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><meta http-equiv="Content-Security-Policy" content="default-src 'none';img-src data:;style-src 'unsafe-inline'"><title>${esc(item.title)}</title><style>body{max-width:680px;margin:0 auto;padding:6vw;color:#1f2d40;font:17px/1.85 system-ui,sans-serif;overflow-wrap:anywhere}h1,h2{line-height:1.42}p,pre,blockquote{white-space:pre-wrap}blockquote,pre{margin:1em 0;padding:12px 15px;background:#eef4fa;border-left:3px solid #285a94}small{color:#315787}img{display:block;max-width:100%;margin:14px auto}</style><body><small>知乎回答 · 小茵摘录</small><h1>${esc(item.title)}</h1><b>${esc(item.author)}</b>""")
            else emit("# ${item.title}\n\n${item.author}\n\n")
            for(part in item.blocks){
                when(part){
                    is AnswerClip.Paragraph -> {
                        val tag=when(part.kind){
                            AnswerClip.Kind.HEADING->"h2"
                            AnswerClip.Kind.CODE->"pre"
                            AnswerClip.Kind.QUOTE->"blockquote"
                            else->"p"
                        }
                        val start=when(tag){"h2"->"## ";"pre"->"```\n";"blockquote"->"> ";else->""}
                        emit(if(html)"<$tag>" else start)
                        for(r in part.runs){
                            val content=esc(r.value)
                            emit(when {
                                r.bold && html->"<strong>$content</strong>"
                                r.bold->"**$content**"
                                r.math && !html->"\$"+r.value+"\$"
                                else->content
                            })
                        }
                        emit(if(html)"</$tag>" else if(tag=="pre")"\n```\n\n" else "\n\n")
                    }
                    is AnswerClip.Photo->{
                        val raw=doc.images[part.url]
                        if(html && raw!=null){
                            val options=BitmapFactory.Options().apply{inJustDecodeBounds=true}
                            BitmapFactory.decodeFile(raw.path,options)
                            emit("<img alt=\"${esc(part.caption)}\" src=\"data:${options.outMimeType};base64,")
                            Base64OutputStream(out,Base64.NO_CLOSE or Base64.NO_WRAP).use{stream->raw.inputStream().use{it.copyTo(stream)}}
                            emit("\">")
                        }else if(!html && raw!=null){
                            val data=Base64.encodeToString(raw.readBytes(),Base64.NO_WRAP)
                            val mime=BitmapFactory.Options().apply{inJustDecodeBounds=true}
                            BitmapFactory.decodeFile(raw.path,mime)
                            emit("![配图](data:${mime.outMimeType};base64,$data)\n\n")
                        }else emit("〔配图未能加载〕\n\n")
                    }
                    AnswerClip.Rule->emit(if(html)"<hr>" else "\n---\n")
                }
            }
            if(item.source.isNotBlank())emit(if(html)"<p><small>原文　${esc(item.source)}</small></p>" else "\n原文　${item.source}\n")
            if(html)emit("</body></html>")
        }
        check(tmp.renameTo(file))
        return file
    }
}
