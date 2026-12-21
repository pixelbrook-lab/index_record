package com.melonhu.indexrecord.share

import android.content.Context
import com.melonhu.indexrecord.nas.NasArchivedPictures
import com.melonhu.indexrecord.search.ImageSearchProcessor
import coil.imageLoader
import android.graphics.BitmapFactory
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import io.ratex.RaTeXEngine
import io.ratex.RaTeXFontLoader
import io.ratex.RaTeXRenderer
import java.io.ByteArrayOutputStream
import kotlin.math.ceil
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

    data class Ready(val file:File, val clip:AnswerClip, val counts:AnswerWeb.Counts, val images:Map<String,File>)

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
        return verified(file)
    }

    private fun verified(file:File):File? {
        if (!file.isFile || file.length() !in 1L..MAX_IMAGE.toLong()) return null
        val meta=BitmapFactory.Options().apply{inJustDecodeBounds=true}
        BitmapFactory.decodeFile(file.path,meta)
        if(meta.outWidth<=0 || meta.outHeight<=0 || meta.outWidth.toLong()*meta.outHeight>100_000_000L)return null
        if(meta.outMimeType !in setOf("image/jpeg","image/png","image/webp","image/gif"))return null
        return file
    }

    private fun copyFrom(source: File?, dest: File, budget: AtomicInteger): File? {
        if (source==null || verified(source)==null) return null
        val n=source.length().toInt()
        if (budget.addAndGet(-n)<0) { budget.addAndGet(n);return null }
        return try {
            source.copyTo(dest,overwrite=true)
            verified(dest)
        } catch (_: java.io.IOException) {
            budget.addAndGet(n)
            null
        }
    }

    @OptIn(coil.annotation.ExperimentalCoilApi::class)
    suspend fun prepare(
        context:Context, clip:AnswerClip, includeImages:Boolean,
        previous:Ready? = null, useNas:Boolean = false, progress:(String)->Unit
    ):Ready =
        withContext(Dispatchers.IO){
            prune(context)
            val root=File(context.cacheDir,"answer-shares/"+UUID.randomUUID()).apply { check(mkdirs()) }
            val photoRoot=File(context.cacheDir,"answer-images/"+root.name).apply{check(mkdirs())}
            val images=java.util.concurrent.ConcurrentHashMap<String,File>()
            val active=currentCoroutineContext()
            try {
                if(includeImages){
                    val urls=clip.photos.map { it.url }.distinct().take(MAX_PHOTOS)
                    val archive=if(useNas)NasArchivedPictures.archive() else null
                    val cache=ImageSearchProcessor(context)
                    val waiting=Semaphore(3)
                    val completed=AtomicInteger()
                    val budget=AtomicInteger(MAX_TOTAL)
                    withTimeoutOrNull(32_000L){
                        urls.mapIndexed { index,url->async {
                            waiting.withPermit {
                                ensureActive()
                                if(budget.get()>0){
                                    val dest=File(photoRoot, "p$index")
                                    val loaded=runCatching {
                                        val safe=AnswerClip.photoUrl(url) ?: return@runCatching null
                                        copyFrom(previous?.images?.get(url),dest,budget)
                                            ?: copyFrom(cache.cachedFileFor(safe), dest,budget)
                                            ?: context.imageLoader.diskCache?.openSnapshot(safe)?.use {
                                                copyFrom(it.data.toFile(), dest,budget)
                                            }
                                            ?: if (useNas) archive?.let {
                                                NasArchivedPictures.restore(safe,dest,MAX_IMAGE.toLong(),budget,it)
                                            } else download(safe,dest,budget)
                                    }.getOrNull()
                                    if(loaded!=null)images[url]=loaded
                                }
                                progress("整理配图　${completed.incrementAndGet()} / ${urls.size}")
                            }
                        }}.awaitAll()
                    }
                }
                progress("生成连续网页…")
                val file=File(root,clip.fileName.removeSuffix(".pdf")+".html")
                val counts=file.outputStream().buffered().use { stream ->
                    AnswerWeb.write(clip,images,stream,::mime,{ formula,block->equation(context,formula,block) }){
                        active.ensureActive()
                    }
                }
                Ready(file,clip,counts,images)
            } catch(t:Throwable) {
                root.deleteRecursively()
                photoRoot.deleteRecursively()
                throw t
            }
        }

    private fun mime(file:File):String? {
        val meta=BitmapFactory.Options().apply{inJustDecodeBounds=true}
        BitmapFactory.decodeFile(file.path,meta)
        return meta.outMimeType
    }

    private fun equation(context:Context,formula:String,block:Boolean):AnswerWeb.FormulaImage? = runCatching {
        require(formula.length in 1..4000)
        RaTeXFontLoader.ensureLoaded(context)
        val parsed=RaTeXEngine.parseBlocking(formula,block,Color.rgb(30,40,52))
        val renderer=RaTeXRenderer(parsed,if(block)56f else 48f){name->RaTeXFontLoader.getTypeface(name)}
        val width=ceil(renderer.widthPx).toInt()+10
        val height=ceil(renderer.totalHeightPx).toInt()+8
        require(width in 11..3500 && height in 9..1300 && width*height<2_500_000)
        val bitmap=Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888)
        try{
            val canvas=Canvas(bitmap)
            canvas.drawColor(Color.WHITE)
            canvas.translate(5f,4f)
            renderer.draw(canvas)
            val bytes=ByteArrayOutputStream()
            check(bitmap.compress(Bitmap.CompressFormat.PNG,100,bytes))
            AnswerWeb.FormulaImage(bytes.toByteArray(),(width/3).coerceAtLeast(2))
        }finally{bitmap.recycle()}
    }.getOrNull()

    suspend fun alternate(context:Context,doc:Ready,fmt:String):File=withContext(Dispatchers.IO){
        require(fmt=="pdf"||fmt=="md")
        val file=File(doc.file.parentFile,doc.file.nameWithoutExtension+"."+fmt)
        if(file.isFile)return@withContext file
        val tmp=File(file.parentFile,".$fmt.tmp")
        val active=currentCoroutineContext()
        tmp.outputStream().buffered().use { out->
            if(fmt=="pdf"){
                AnswerPdf(context).render(doc.clip,doc.images,out){active.ensureActive()}
            }else{
                fun emit(text:String){out.write(text.toByteArray())}
                val item=doc.clip
                emit("# "+TextUtils.htmlEncode(item.title)+"\n\n"+TextUtils.htmlEncode(item.author)+"\n\n")
                for(part in item.blocks){
                    active.ensureActive()
                    when(part){
                        is AnswerClip.Paragraph->{
                            val code=part.kind==AnswerClip.Kind.CODE
                            emit(when(part.kind){
                                AnswerClip.Kind.HEADING->"## "
                                AnswerClip.Kind.CODE->"```\n"
                                AnswerClip.Kind.QUOTE->"> "
                                else->""
                            })
                            for(r in part.runs){
                                val text=if(code)r.value else TextUtils.htmlEncode(r.value)
                                emit(when{r.math->"\$"+r.value+"\$";r.bold->"**$text**";else->text})
                            }
                            if(code)emit("\n```")
                            emit("\n\n")
                        }
                        is AnswerClip.Photo->{
                            val raw=doc.images[part.url]
                            if(raw!=null){
                                emit("![配图](data:"+mime(raw)+";base64,")
                                Base64OutputStream(out,Base64.NO_CLOSE or Base64.NO_WRAP).use{enc->raw.inputStream().use{it.copyTo(enc)}}
                                emit(")\n\n")
                            }else emit("〔配图未能加载〕\n\n")
                        }
                        AnswerClip.Rule->emit("\n---\n")
                    }
                }
                if(item.source.isNotBlank())emit("原文　"+item.source+"\n")
            }
        }
        check(tmp.renameTo(file))
        file
    }
}
