package com.pixelbrook.indexrecord.drop

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.widget.*
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors

class DropActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var list: LinearLayout
    private lateinit var edits: EditText
    private lateinit var pairButton: Button
    private lateinit var status: TextView
    private lateinit var history: TextView
    private lateinit var destination: TextView
    private fun dp(n:Int) = (n * resources.displayMetrics.density).toInt()
    private val ink = Color.rgb(27,48,67)
    private val blue = Color.rgb(32,94,144)
    private fun row(view: View, top: Int = 10) {
        list.addView(view, LinearLayout.LayoutParams(-1,-2).apply { topMargin=dp(top) })
    }
    private fun text(label: String, size: Int = 15, bold: Boolean = false): TextView = TextView(this).apply {
        text = label
        textSize = size.toFloat()
        setLineSpacing(dp(3).toFloat(),1f)
        setTextColor(ink)
        if (bold) setTypeface(typeface,Typeface.BOLD)
        row(this)
    }
    private fun button(label: String, action:()->Unit): Button = Button(this).apply {
        text = label
        setTextColor(Color.WHITE)
        background=GradientDrawable().also { it.cornerRadius=dp(12).toFloat(); it.setColor(blue) }
        minHeight=dp(48)
        setOnClickListener { action() }
        row(this)
    }

    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        list=LinearLayout(this).apply {
            orientation=LinearLayout.VERTICAL
            setPadding(dp(22),dp(24),dp(22),dp(50))
        }
        setContentView(ScrollView(this).apply {
            setBackgroundColor(Color.rgb(246,249,252))
            addView(list)
        })
        text("小茵归档助手",24,true)
        destination=text("",16,true)
        text("在阅览室的「控制中心 → 同步配对与安全 → 备份收件箱」签发投递凭据，复制配对信息。请核对接收地址。")
        edits=EditText(this).apply {
            hint="粘贴备份收件箱的配对信息"
            isSaveEnabled=false
            inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            importantForAutofill=View.IMPORTANT_FOR_AUTOFILL_NO
            setSingleLine(true)
            textSize=15f
        }
        row(edits)
        pairButton=button("核对地址并配对") { connect() }
        status=text("",14).apply { setTextColor(blue) }
        row(CheckBox(this).apply {
            text="仅在非计费网络下自动投递"
            isChecked=prefs().getBoolean("unmetered",true)
            setOnCheckedChangeListener { _, value ->
                prefs().edit().putBoolean("unmetered",value).apply()
                if (pairing()!=null) TransferService.schedule(this@DropActivity)
            }
        })
        text("从小茵投递",18,true)
        text("打开小茵的数据管理，导出数据库或增量备份。在系统文件选择器中选「小茵阅览室」并保存。首次建议导出全量，之后保持同一个投递目标。")
        text("每包最多 512 MiB。手机暂存成功后才排队上传，NAS 确认已导入后清理暂存文件。原始 ZIP 由 NAS 保留，包含的原始采集队列不会导入。",14)
        text("本设备投递记录",18,true)
        button("刷新并重试待传文件") { retry() }
        history=text("",14)
        button("解除本机配对") {
            if (pairing()==null) return@button
            AlertDialog.Builder(this).setMessage("移除本机凭据并停止后续投递？未发送的文件留在本机，配对原凭据才会继续。已在传输的文件可能完成。")
                .setPositiveButton("解除"){_,_->save(null)}
                .setNegativeButton("取消",null).show()
        }
        refresh()
    }

    private fun connect() {
        val input=edits.text.toString().trim()
        val pair=runCatching { Pairing.parse(input) }.getOrNull()
        if (pair==null) {
            status.text="请粘贴完整的投递配对信息，外网地址必须使用 HTTPS。"
            return
        }
        val warning=if (pair.origin.startsWith("http:")) "局域网 HTTP 不加密，仅限可信网络。\n" else ""
        val changed=pairing()?.let { it.scope!=pair.scope }==true
        AlertDialog.Builder(this).setTitle("确认接收地址")
            .setMessage(warning+pair.origin+if(changed) "\n原设备的待传文件不会转交新地址或新凭据。" else "")
            .setPositiveButton("连接"){_,_->
                pairButton.isEnabled=false
                status.text="正在验证投递权限…"
                worker.execute {
                    val result=runCatching { DropClient(pair).verify() }
                    main.post {
                        if (isDestroyed) return@post
                        pairButton.isEnabled=true
                        if (result.isSuccess) save(input)
                        else status.text="连接失败，请核对地址、证书和投递凭据。"
                    }
                }
            }.setNegativeButton("取消",null).show()
    }

    private fun save(input:String?) {
        prefs().edit().putString("pair",input).apply()
        edits.text.clear()
        contentResolver.notifyChange(DocumentsContract.buildRootsUri(AUTHORITY),null)
        status.text=if(input==null)"已解除本机配对" else "配对成功，可在系统保存位置选择小茵阅览室。"
        if(input!=null) TransferService.schedule(this)
        refresh()
    }

    private fun retry() {
        val pair=pairing() ?: return
        worker.execute {
            val queue=queue(pair)
            for (item in queue.items().filter { it.partial.exists() && it.partial.lastModified()<System.currentTimeMillis()-60000 }) {
                runCatching { item.recover() }.onFailure { item.status("文件不完整，请重新导出") }
            }
            TransferService.schedule(this)
            main.post { if(!isDestroyed) {status.text="已安排检查和重试";refresh()} }
        }
    }

    private fun refresh() {
        val pair=pairing()
        destination.text=pair?.origin ?: "尚未配对"
        if (pair==null) {history.text="配对后显示本机回执";return}
        worker.execute {
            val items=queue(pair).items()
            val formatted=items.takeLast(30).asReversed().joinToString("\n\n"){
                DateFormat.getDateTimeInstance(DateFormat.SHORT,DateFormat.SHORT).format(Date(it.created))+
                    "  "+it.name+"\n"+it.description
            }
            main.post {
                if (!isDestroyed && pairing()?.scope==pair.scope) history.text=formatted.ifEmpty { "暂无投递记录" }
            }
        }
    }
    private val update=object:Runnable {
        override fun run(){refresh();main.postDelayed(this,5000)}
    }
    override fun onResume(){super.onResume();main.postDelayed(update,500)}
    override fun onPause(){main.removeCallbacks(update);super.onPause()}
    override fun onDestroy(){worker.shutdown();main.removeCallbacksAndMessages(null);super.onDestroy()}
}
