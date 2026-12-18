package com.melonhu.indexrecord.share

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.melonhu.indexrecord.data.model.RecordContent
import kotlinx.coroutines.*
import java.io.File

class AnswerShareActivity:ComponentActivity(){
    private var result by mutableStateOf<AnswerFiles.Ready?>(null)
    private var status by mutableStateOf("正在整理当前回答…")
    private var failure by mutableStateOf(false)
    private var busy by mutableStateOf(false)
    private var generation:Job?=null
    private val saveFile=registerForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")){uri->
        val source=result?.file
        if(source!=null && uri!=null)lifecycleScope.launch {
            val ok=withContext(Dispatchers.IO){runCatching{
                checkNotNull(contentResolver.openOutputStream(uri)).use{dest->source.inputStream().use{it.copyTo(dest)}}
            }.isSuccess}
            tip(if(ok)"PDF 已保存" else "保存失败，请换一个目录")
        }
    }

    override fun onCreate(savedInstanceState:Bundle?){
        super.onCreate(savedInstanceState)
        val caller=callingPackage
        if(caller!="com.zhihu.android" && caller!=packageName){
            finish()
            return
        }
        setContent{MaterialTheme {Preview()}}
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

    private fun share(fmt:String){
        val ready=result?:return
        if(busy)return
        busy=true
        lifecycleScope.launch{
            try{
                val file=if(fmt=="pdf")ready.file else withContext(Dispatchers.IO){AnswerFiles.alternate(ready,fmt)}
                val uri=FileProvider.getUriForFile(this@AnswerShareActivity,"$packageName.fileprovider",file)
                val type=when(fmt){"pdf"->"application/pdf";"html"->"text/html";else->"text/markdown"}
                val send=Intent(Intent.ACTION_SEND).apply{
                    this.type=type
                    putExtra(Intent.EXTRA_STREAM,uri)
                    putExtra(Intent.EXTRA_TITLE,file.name)
                    clipData=ClipData.newUri(contentResolver,file.name,uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(send,"分享全文"))
            }catch(cancel:CancellationException){throw cancel}
            catch(_:Exception){tip("未找到可分享这个文件的应用")}
            finally{busy=false}
        }
    }

    @Composable private fun Preview(){
        val data=result
        var more by remember { mutableStateOf(false) }
        val blue=Color(0xff245b9e)
        val ink=Color(0xff192b42)
        Column(Modifier.fillMaxSize().background(Color(0xffeef1f6)).systemBarsPadding()){
            Row(Modifier.fillMaxWidth().background(Color.White).height(59.dp).padding(horizontal=6.dp),
                verticalAlignment=Alignment.CenterVertically){
                IconButton(onClick=::finish){Icon(Icons.AutoMirrored.Filled.ArrowBack,"返回知乎",tint=ink)}
                Column(Modifier.weight(1f)){
                    Text("小茵 · 全文预览",fontSize=17.sp,color=ink,fontWeight=FontWeight.SemiBold)
                    Text(if(data==null)"仅在手机上排版" else "PDF  ·  ${data.pdf.pages} 页  ·  ${Formatter.formatShortFileSize(this@AnswerShareActivity,data.file.length())}",
                        fontSize=12.sp,color=Color(0xff586980))
                }
                Box{
                    IconButton(enabled=data!=null&&!busy,onClick={more=true}){Icon(Icons.Default.MoreVert,"更多格式",tint=ink)}
                    DropdownMenu(expanded=more,onDismissRequest={more=false}){
                        DropdownMenuItem(text={Text("保存 PDF 到手机")},onClick={more=false;data?.let{saveFile.launch(it.file.name)}})
                        DropdownMenuItem(text={Text("分享单文件 HTML")},onClick={more=false;share("html")})
                        DropdownMenuItem(text={Text("分享 Markdown 文件")},onClick={more=false;share("md")})
                        if(data?.clip?.photos?.isNotEmpty()==true)
                            DropdownMenuItem(text={Text("重新加载配图")},onClick={more=false;generate(true)})
                    }
                }
            }
            if(data==null){
                Column(Modifier.fillMaxWidth().weight(1f).padding(32.dp),verticalArrangement=Arrangement.Center,
                    horizontalAlignment=Alignment.CenterHorizontally){
                    if(!failure)CircularProgressIndicator(color=blue)
                    Spacer(Modifier.height(14.dp))
                    Text(status,color=ink)
                    if(failure)TextButton(onClick={generate(true)}){Text("重试")}
                    if(!failure && status.startsWith("整理配图"))
                        TextButton(onClick={generate(false)}){Text("仅排正文")}
                }
            }else{
                if(data.pdf.missing>0 || data.pdf.mathFallbacks>0){
                    val warnings=listOfNotNull(
                        if(data.pdf.missing>0)"${data.pdf.missing} 张配图未加载" else null,
                        if(data.pdf.mathFallbacks>0)"${data.pdf.mathFallbacks} 处公式保留原文" else null
                    )
                    Text(warnings.joinToString(" · "),Modifier.fillMaxWidth().background(Color(0xfffff3d7)).padding(12.dp,7.dp),
                        fontSize=13.sp,color=Color(0xff805400))
                }
                val scroll=rememberLazyListState()
                LazyColumn(modifier=Modifier.weight(1f).fillMaxWidth(),state=scroll,
                    contentPadding=PaddingValues(12.dp),verticalArrangement=Arrangement.spacedBy(12.dp)){
                    items(data.pdf.pages,key={it}){i->PdfPage(data.file,i)}
                }
                Column(Modifier.background(Color.White).fillMaxWidth().padding(16.dp,10.dp)){
                    Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)){
                        Column(Modifier.weight(1f)){
                            Text(data.clip.title, maxLines=1,overflow=TextOverflow.Ellipsis,fontSize=14.sp,fontWeight=FontWeight.Medium,color=ink)
                            Text("${data.clip.characters} 字 · ${data.clip.photos.size-data.pdf.missing} 张图 · 不含评论",
                                fontSize=12.sp,color=Color(0xff586980))
                        }
                        Button(onClick={share("pdf")},enabled=!busy,colors=ButtonDefaults.buttonColors(containerColor=blue)){
                            Icon(Icons.Default.Share,null,Modifier.size(16.dp))
                            Spacer(Modifier.width(5.dp))
                            Text(if(busy)"准备中…" else "分享 PDF")
                        }
                    }
                }
            }
        }
    }

    @Composable private fun PdfPage(file:File,page:Int){
        val bitmap by produceState<Bitmap?>(null,file,page){
            value=withContext(Dispatchers.IO){
                runCatching {
                    PdfRenderer(ParcelFileDescriptor.open(file,ParcelFileDescriptor.MODE_READ_ONLY)).use{renderer->
                        renderer.openPage(page).use { sheet->
                            val bmp=Bitmap.createBitmap(858,1496,Bitmap.Config.ARGB_8888)
                            bmp.eraseColor(android.graphics.Color.WHITE)
                            sheet.render(bmp,null,null,PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            bmp
                        }
                    }
                }.getOrNull()
            }
        }
        Box(Modifier.fillMaxWidth().aspectRatio(390f/680f).background(Color.White),contentAlignment=Alignment.Center){
            val image=bitmap
            if(image!=null)Image(image.asImageBitmap(),"第 ${page+1} 页",Modifier.fillMaxSize(),contentScale=ContentScale.FillWidth)
            else Text("第 ${page+1} 页",color=Color.Gray)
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
