package com.melonhu.indexrecord.share

import android.content.Context
import android.graphics.*
import android.graphics.pdf.PdfDocument
import android.text.*
import android.text.style.ReplacementSpan
import android.text.style.StyleSpan
import io.ratex.RaTeXEngine
import io.ratex.RaTeXFontLoader
import io.ratex.RaTeXRenderer
import java.io.File
import java.io.OutputStream
import kotlin.math.ceil
import kotlin.math.min

/** Draw text as native PDF text; use a bitmap only for the actual illustration. */
internal class AnswerPdf(private val context: Context) {
    private val ink = Color.rgb(31, 45, 64)
    private val muted = Color.rgb(91, 104, 123)
    private val accent = Color.rgb(36, 83, 143)
    private val line = Color.rgb(213, 219, 228)
    private val left = 27f
    private val width = 336
    private val top = 43f
    private val bottom = 642f
    private val spacing = 10f
    private val maxHeight = bottom - top
    private lateinit var doc: PdfDocument
    private var current: PdfDocument.Page? = null
    private lateinit var canvas: Canvas
    private var y = top
    private var pages = 0
    private var missing = 0
    private var mathFallbacks = 0
    private var shortTitle = ""
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG)

    data class Result(val pages:Int,val missing:Int,val mathFallbacks:Int)

    private fun paint(size: Float, color: Int = ink, bold: Boolean = false) =
        TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            textSize = size
            this.color = color
            typeface = Typeface.create("sans-serif", if (bold) Typeface.BOLD else Typeface.NORMAL)
        }

    private fun hairline(at: Float) {
        stroke.color = line
        stroke.strokeWidth = .65f
        canvas.drawLine(left, at, left + width, at, stroke)
    }

    private fun finish() {
        val page = current ?: return
        current = null
        doc.finishPage(page)
    }

    private fun page() {
        finish()
        check(pages < 240) { "文章超过 240 页，请缩小篇幅" }
        val info = PdfDocument.PageInfo.Builder(390, 680, ++pages).create()
        current = doc.startPage(info)
        canvas = current!!.canvas
        canvas.drawColor(Color.WHITE)
        y = top
        canvas.drawText("知乎回答", left, 26f, paint(10f, accent, true))
        val head = paint(9.5f, muted)
        head.textAlign = Paint.Align.RIGHT
        canvas.drawText(if (pages==1) "小茵摘录" else shortTitle, left+width, 26f,head)
        hairline(33f)
        hairline(653f)
        canvas.drawText("小茵记录　·　离线阅读", left, 669f, paint(9f,muted))
        canvas.drawText("第 $pages 页",left+width,669f,head)
    }

    private fun room(height:Float) {
        if (y > top && y+height > bottom) page()
    }

    private fun text(
        s:CharSequence, p:TextPaint, kind:AnswerClip.Kind=AnswerClip.Kind.TEXT,
        after:Float=spacing, reserve:Int=0
    ) {
        if(s.isBlank())return
        val boxed=kind==AnswerClip.Kind.QUOTE || kind==AnswerClip.Kind.CODE
        val pad=if(boxed) 10 else 0
        val hPad=if(boxed) 7 else 0
        val layout=StaticLayout.Builder.obtain(s,0,s.length,p,width-2*pad)
            .setIncludePad(true)
            .setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
            .setLineSpacing(0f,if(kind==AnswerClip.Kind.CODE) 1.17f else 1.31f)
            .setAlignment(if(kind==AnswerClip.Kind.EQUATION) Layout.Alignment.ALIGN_CENTER else Layout.Alignment.ALIGN_NORMAL)
            .build()
        var first=0
        while(first<layout.lineCount) {
            val start=layout.getLineTop(first)
            val remaining=layout.lineCount-first
            val twoLines=layout.getLineTop(first+remaining.coerceAtMost(2))-start
            val keep=if(first==0 && reserve>0 && layout.height+reserve<=maxHeight) layout.height+reserve else twoLines
            room(keep+2f*hPad)
            var end=first
            while(end<layout.lineCount && layout.getLineTop(end+1)-start+2*hPad <= bottom-y)end++
            if(end==first) {
                if(y>top){page();continue}
                throw IllegalArgumentException("有一行内容超过页面高度，请尝试普通文字版")
            }
            // Avoid leaving a single line of a long paragraph on the next page.
            if(layout.lineCount-end==1 && end-first>=3)end--
            val height=layout.getLineTop(end)-start
            if(boxed){
                stroke.color=if(kind==AnswerClip.Kind.QUOTE) Color.rgb(239,245,252) else Color.rgb(244,245,247)
                canvas.drawRoundRect(left,y,left+width,y+height+2*hPad,5f,5f,stroke)
                if(kind==AnswerClip.Kind.QUOTE){
                    stroke.color=accent
                    canvas.drawRect(left,y+3,left+2f,y+height+2*hPad-3,stroke)
                }
            }
            canvas.save()
            try {
                canvas.translate(left+pad,y+hPad-start)
                canvas.clipRect(-2,start,width-2*pad+2,start+height)
                layout.draw(canvas)
            } finally {canvas.restore()}
            y+=height+2*hPad
            first=end
            if(first<layout.lineCount)page()
        }
        y+=after
    }

    private class Formula(private val shape:RaTeXRenderer):ReplacementSpan(){
        override fun getSize(paint:Paint,text:CharSequence?,start:Int,end:Int,fm:Paint.FontMetricsInt?):Int{
            fm?.let {
                it.ascent=minOf(it.ascent,-ceil(shape.heightPx).toInt()-2)
                it.descent=maxOf(it.descent,ceil(shape.depthPx).toInt()+2)
                it.top=minOf(it.top,it.ascent)
                it.bottom=maxOf(it.bottom,it.descent)
            }
            return ceil(shape.widthPx).toInt()+4
        }
        override fun draw(c:Canvas,text:CharSequence?,start:Int,end:Int,x:Float,top:Int,y:Int,bottom:Int,p:Paint){
            c.save()
            try {c.translate(x+2,y-shape.heightPx);shape.draw(c)} finally {c.restore()}
        }
    }

    private fun paragraph(block:AnswerClip.Paragraph){
        val k=block.kind
        val style=when(k){
            AnswerClip.Kind.HEADING->paint(19.5f,ink,true)
            AnswerClip.Kind.QUOTE->paint(15f,muted)
            AnswerClip.Kind.CODE->paint(13f,ink).also{it.typeface=Typeface.MONOSPACE}
            AnswerClip.Kind.NOTE->paint(12f,muted)
            else->paint(16.5f)
        }
        val s=SpannableStringBuilder()
        for(r in block.runs){
            val from=s.length
            if(r.value.isEmpty())continue
            if(r.math){
                val formula=runCatching {
                    require(r.value.length<=4000)
                    RaTeXFontLoader.ensureLoaded(context)
                    val parsed=RaTeXEngine.parseBlocking(r.value,k==AnswerClip.Kind.EQUATION,ink)
                    val size=min(style.textSize, (width-28)/parsed.width.toFloat().coerceAtLeast(.01f))
                    require(size>=7f)
                    val shape=RaTeXRenderer(parsed,size){name->RaTeXFontLoader.getTypeface(name)}
                    require(shape.widthPx>0 && shape.totalHeightPx in 1f..350f)
                    Formula(shape)
                }.getOrNull()
                if(formula!=null){
                    s.append('\uFFFC')
                    s.setSpan(formula,from,s.length,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }else{mathFallbacks++;s.append(r.value)}
            }else{
                s.append(r.value)
                if(r.bold)s.setSpan(StyleSpan(Typeface.BOLD),from,s.length,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        if(k==AnswerClip.Kind.HEADING && y>top)y+=4
        text(s,style,k,reserve=if(k==AnswerClip.Kind.HEADING)48 else 0)
    }

    private fun photo(image:AnswerClip.Photo,file:File?){
        val bitmap=file?.let {
            val bounds=BitmapFactory.Options().apply{inJustDecodeBounds=true}
            BitmapFactory.decodeFile(it.path,bounds)
            if(bounds.outWidth<=0||bounds.outHeight<=0)return@let null
            val opt=BitmapFactory.Options().apply {
                // BitmapFactory.Options may expose zero before the first decode.
                inSampleSize=AnswerClip.sampleSize(bounds.outWidth,bounds.outHeight)
            }
            BitmapFactory.decodeFile(it.path,opt)
        }
        if(bitmap==null){
            missing++
            text("〔配图未能加载〕",paint(13f,muted))
            return
        }
        try {
            val idealWidth = min(width.toFloat(),bitmap.width.toFloat())
            val ratio = bitmap.height.toFloat()/bitmap.width
            val fullHeight=idealWidth*ratio
            val baseScale=if(fullHeight<=maxHeight*1.22f)min(idealWidth/bitmap.width,(maxHeight-4)/bitmap.height)
                else idealWidth/bitmap.width
            val fit=(bottom-y-1)/bitmap.height
            val scale=if(fullHeight<=maxHeight*1.22f && fit>=baseScale*.76f)min(baseScale,fit) else baseScale
            val dw=bitmap.width*scale
            val dx=left+(width-dw)/2
            if(fullHeight<=maxHeight*1.22f)room(bitmap.height*scale)
            else room(160f)
            var at=0
            val filter=Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            while(at<bitmap.height){
                val available=((bottom-y)/scale).toInt()
                if(available<1){page();continue}
                val to=min(bitmap.height,at+available)
                val dh=(to-at)*scale
                canvas.drawBitmap(bitmap,Rect(0,at,bitmap.width,to),RectF(dx,y,dx+dw,y+dh),filter)
                y+=dh
                at=to
                if(at<bitmap.height)page()
            }
            y+=7
            if(image.caption.isNotBlank() && !image.caption.startsWith("http")) {
                text(image.caption,paint(12f,muted),after=5f)
            }
            y+=4
        }finally{bitmap.recycle()}
    }

    fun render(clip:AnswerClip,images:Map<String,File>,output:OutputStream,checkActive:()->Unit):Result{
        require(clip.supports("pdf"))
        doc=PdfDocument()
        shortTitle=TextUtils.ellipsize(clip.title,paint(9.5f,muted),235f,TextUtils.TruncateAt.END).toString()
        try{
            page()
            y+=7
            text(clip.title,paint(24f,ink,true),after=9f,reserve=32)
            if(clip.author.isNotBlank())text(clip.author,paint(13f,accent,true),after=14f)
            for(part in clip.blocks){
                checkActive()
                when(part){
                    is AnswerClip.Paragraph->paragraph(part)
                    is AnswerClip.Photo -> if (part.url in clip.imageUrls) photo(part,images[part.url])
                        else text(AnswerClip.PHOTO_LIMIT_NOTICE, paint(13f, muted))
                    AnswerClip.Rule->{room(18f);hairline(y+4);y+=16}
                }
            }
            if(clip.source.isNotBlank()){
                room(28f)
                text("原文　"+clip.source,paint(10f,muted),after=0f)
            }
            finish()
            doc.writeTo(output)
            return Result(pages,missing,mathFallbacks)
        }finally{finish();doc.close()}
    }
}
