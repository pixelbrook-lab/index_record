package com.melonhu.indexrecord.share

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.melonhu.indexrecord.data.model.RecordContent
import kotlinx.coroutines.*

class AnswerShareActivity:ComponentActivity(){
    private var result by mutableStateOf<AnswerFiles.Ready?>(null)
    private var status by mutableStateOf("正在整理当前回答…")
    private var failure by mutableStateOf(false)
    private var busy by mutableStateOf(false)
    private var generation:Job?=null
    private val saveFile = registerForActivityResult(ActivityResultContracts.CreateDocument("text/html")) { uri ->
        val source = result?.file
        if (source == null || uri == null) {
            busy = false
        } else lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    checkNotNull(contentResolver.openOutputStream(uri)).use { dest ->
                        source.inputStream().use { check(it.copyTo(dest) == source.length()) }
                    }
                }
                tip("网页已保存")
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                tip("保存失败，请换一个目录重试")
            } finally {
                busy = false
            }
        }
    }

    private fun save() {
        val file = result?.file ?: return
        busy = true
        try {
            saveFile.launch(file.name)
        } catch (_: Exception) {
            busy = false
            tip("无法打开文件选择器")
        }
    }

    override fun onCreate(savedInstanceState:Bundle?){
        super.onCreate(savedInstanceState)
        val caller=callingPackage
        if(caller!="com.zhihu.android" && caller!=packageName){
            finish()
            return
        }
        enableEdgeToEdge()
        setContent { Preview() }
        generate(true)
    }

    private fun generate(pictures:Boolean){
        generation?.cancel()
        failure=false
        result=null
        status="正在提取正文…"
        val fromPage=callingPackage=="com.zhihu.android"
        generation=lifecycleScope.launch {
            try{
                val bytes=intent.getByteArrayExtra("answer_clip")?:error("没有收到回答内容")
                val article=withContext(Dispatchers.Default){AnswerClip.parse(bytes,fromPage)}
                val owner=currentCoroutineContext()[Job]
                result=AnswerFiles.prepare(applicationContext,article,pictures){msg->
                    runOnUiThread { if(owner?.isActive==true)status=msg }
                }
            }catch(cancel:CancellationException){throw cancel}
            catch(ex:Exception){
                failure=true
                status=if(ex is IllegalArgumentException && ex.message?.startsWith("回答")==true)ex.message!!
                    else "未能生成文件，请先展开当前回答或稍后重试"
                android.util.Log.w("IRAnswerShare","Preview failed: "+ex.javaClass.simpleName+" at "+
                    ex.stackTrace.firstOrNull()?.let { it.fileName+":"+it.lineNumber })
            }
        }
    }

    private fun tip(message:String){Toast.makeText(this,message,Toast.LENGTH_SHORT).show()}

    private fun share(fmt:String, asFile:Boolean=true){
        val ready=result?:return
        if(busy)return
        busy=true
        lifecycleScope.launch{
            try{
                val file=if(fmt=="html")ready.file else AnswerFiles.alternate(applicationContext,ready,fmt)
                SharedDocument.send(this@AnswerShareActivity, file, fmt, asFile, "分享全文")
            }catch(cancel:CancellationException){throw cancel}
            catch(e:Exception){
                android.util.Log.w("IRAnswerShare","Share failed: "+e.javaClass.simpleName)
                tip(if(asFile)"文件共享失败，请检查下载目录或选择临时分享" else "未能临时分享，请保存后重试")
            }
            finally{busy=false}
        }
    }

    @Composable
    private fun Preview() {
        val data = result
        SharePreview {
            PreviewHeader(
                title = "小茵 · 网页预览", source = "知乎", size = data?.file?.length(),
                enabled = data != null && !busy, onBack = ::finish,
                onSave = ::save, onTemporary = { share("html", false) }
            ) { dismiss ->
                DropdownMenuItem(text = { Text("分享 PDF 文件") }, onClick = { dismiss(); share("pdf") })
                DropdownMenuItem(text = { Text("分享 Markdown 文件") }, onClick = { dismiss(); share("md") })
                if (data?.clip?.photos?.isNotEmpty() == true) {
                    DropdownMenuItem(text = { Text("重新加载配图") }, onClick = { dismiss(); generate(true) })
                }
            }
            if (data == null) {
                Column(
                    Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(26.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    if (!failure) CircularProgressIndicator()
                    Text(status)
                    if (failure) TextButton(onClick = { generate(true) }) { Text("重试") }
                    if (!failure && status.startsWith("整理配图")) {
                        TextButton(onClick = { generate(false) }) { Text("仅排正文") }
                    }
                }
            } else {
                val warnings = listOfNotNull(
                    if (data.counts.missing > 0) "${data.counts.missing} 张配图未加载" else null,
                    if (data.counts.mathFallbacks > 0) "${data.counts.mathFallbacks} 处公式保留原文" else null
                )
                if (warnings.isNotEmpty()) PreviewNotice(
                    warnings.joinToString(" · "), enabled = !busy,
                    onRetry = if (data.counts.missing > 0) ({ generate(true) }) else null
                )
                key(data.file.path) {
                    OfflineArticle(data.file, Modifier.weight(1f).fillMaxWidth(), OfflineSource.ZHIHU)
                }
                PreviewActions(
                    summary = "${data.clip.characters} 字 · ${data.clip.photos.size - data.counts.missing} 张图 · 不含评论",
                    busy = busy, title = data.clip.title, onShare = { share("html") }
                )
            }
        }
    }

    companion object {
        fun launch(host:Activity,record:RecordContent){
            if(record.platform!="zhihu"||record.recordType!="answer")return
            (host as? androidx.lifecycle.LifecycleOwner)?.lifecycleScope?.launch {
                try{
                    val payload=withContext(Dispatchers.Default){AnswerClip.compress(AnswerClip.bodyFromRecord(record))}
                    host.startActivityForResult(Intent(host,AnswerShareActivity::class.java).putExtra("answer_clip",payload),0x45A3)
                }catch(_:Exception){Toast.makeText(host,"回答体积过大，未能排版",Toast.LENGTH_LONG).show()}
            }
        }
    }
}
