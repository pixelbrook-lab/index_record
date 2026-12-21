package com.melonhu.indexrecord.nas

import android.graphics.BitmapFactory
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Explicit archive reads only. Never ask the NAS to fetch a URL on behalf of a share. */
internal object NasArchivedPictures {
    private val client by lazy {
        OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .connectTimeout(4,TimeUnit.SECONDS).readTimeout(8,TimeUnit.SECONDS)
            .callTimeout(12,TimeUnit.SECONDS).addNetworkInterceptor(NasTransportSecurityInterceptor).build()
    }

    fun available(): Boolean = runCatching {
        val cfg = NasSettings.current()
        cfg.isConfigured && cfg.detailFallbackEnabled && NasSearchAccess.allowed(cfg) &&
            !NasSearchAccess.header(cfg).isNullOrBlank()
    }.getOrDefault(false)

    internal fun archive(): String? = if (available()) NasSearchAccess.header(NasSettings.current()) else null

    private fun <T> request(path:String, body:JsonObject, archiveId:String, handle:(Response)->T):T {
        val cfg=NasSettings.current()
        fun verify() {
            if(!cfg.sameArchiveConfig(NasSettings.current()) || !cfg.detailFallbackEnabled ||
                archive()!=archiveId) throw IOException("资料库已切换")
        }
        verify()
        val base=NasSyncManager.apiClient.resolveBaseUrl(cfg) ?: throw IOException("暂时无法连接")
        require(NasEndpointResolver.isEndpointUrlPermitted(base))
        val req=Request.Builder().url(base.trimEnd('/')+"/api/v1/media/"+path)
            .header("Authorization","Bearer "+cfg.bearerToken)
            .header("X-Archive-Id",archiveId)
            .header("X-Archive-Min-Generation",(NasSearchAccess.minimum(cfg)?:0L).toString())
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        verify()
        return client.newCall(req).execute().use { resp->
            if(resp.code==409) NasSearchAccess.conflict(cfg)
            if(!resp.isSuccessful)throw NasHttpFailure(resp.code, "图片请求未完成 ("+resp.code+")")
            verify()
            handle(resp).also { verify() }
        }
    }

    fun states(urls:List<String>, archiveId:String): List<String> {
        if(urls.isEmpty())return emptyList()
        require(urls.size<=100)
        val payload=JsonObject().apply { add("urls",JsonArray().apply { urls.forEach{ add(it) } }) }
        return request("status",payload,archiveId) { resp->
            val obj=JsonParser.parseString(resp.body?.string().orEmpty()).asJsonObject
            require(obj.get("archiveId").asString==archiveId)
            obj.getAsJsonArray("states").map { it.asString }.also {require(it.size==urls.size)}
        }
    }

    /** File and budget are updated only after a full image passes validation. */
    fun restore(url:String, destination:File, limit:Long, budget:AtomicInteger, archiveId:String):File? {
        if(budget.get()<=0)return null
        val tmp=File(destination.parentFile,destination.name+".archive")
        try {
            request("stored",JsonObject().apply{addProperty("url",url)},archiveId){ res->
                val body=res.body?:throw IOException()
                if(body.contentLength()>limit) throw IOException()
                body.byteStream().use { input->
                    tmp.outputStream().use { out->
                        val buf=ByteArray(16384)
                        var size=0L
                        while(true) {
                            val n=input.read(buf)
                            if(n<0)break
                            size+=n
                            if(size>limit||size>budget.get())throw IOException()
                            out.write(buf,0,n)
                        }
                    }
                }
            }
            val o=BitmapFactory.Options().apply { inJustDecodeBounds=true }
            BitmapFactory.decodeFile(tmp.absolutePath,o)
            if(o.outWidth<1||o.outHeight<1||o.outWidth.toLong()*o.outHeight>100_000_000L||
                o.outMimeType !in setOf("image/jpeg","image/png","image/webp","image/gif"))return null
            val bytes=tmp.length().toInt()
            if(bytes<=0 || budget.addAndGet(-bytes)<0) {
                budget.addAndGet(bytes)
                return null
            }
            if(tmp.renameTo(destination))return destination
            budget.addAndGet(bytes)
            return null
        } catch (_:Exception) {return null} finally {tmp.delete()}
    }
}
