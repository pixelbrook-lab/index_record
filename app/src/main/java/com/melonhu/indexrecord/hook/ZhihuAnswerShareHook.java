package com.melonhu.indexrecord.hook;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.webkit.WebView;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPOutputStream;

/** Only the native "分享回答" sheet. Nothing is read before the user's explicit tap. */
public final class ZhihuAnswerShareHook {
    private static final String TAG="IRAnswerShare";
    private static final String MARK="ir.share.answer.pdf";
    private static final String APP="com.melonhu.indexrecord";

    public static void install(HookContext context) {
        try {
            context.getXposed().hook(Dialog.class.getDeclaredMethod("show")).intercept(chain -> {
                Object result=chain.proceed();
                try {
                    Dialog dialog=(Dialog)chain.getThisObject();
                    if (dialog != null && dialog.getWindow()!=null) {
                        View root=dialog.getWindow().getDecorView();
                        root.post(() -> attach(dialog, 0));
                    }
                } catch(Throwable ignored) { }
                return result;
            });
            Log.i(TAG,"Answer export registered");
        } catch(Throwable e) {
            Log.w(TAG,"Share sheet unavailable: "+e.getClass().getSimpleName());
        }
    }

    private static Activity activity(Dialog dialog) {
        Activity a=dialog.getOwnerActivity();
        if (a!=null) return a;
        Context ctx=dialog.getContext();
        for (int i=0;i<16 && ctx instanceof ContextWrapper;i++) {
            if(ctx instanceof Activity)return (Activity)ctx;
            Context next=((ContextWrapper)ctx).getBaseContext();
            if(ctx==next)break;
            ctx=next;
        }
        return null;
    }

    private static void attach(Dialog dialog,int attempt) {
        try {
            if(!dialog.isShowing())return;
            Window window=dialog.getWindow();
            Activity a=activity(dialog);
            if (window==null || a==null || a.isFinishing() || a.isDestroyed())return;
            View root=window.getDecorView();
            if(!(root instanceof FrameLayout) || root.findViewWithTag(MARK)!=null)return;
            int id=a.getResources().getIdentifier("shareTitle","id","com.zhihu.android");
            TextView title=id!=0 && root.findViewById(id) instanceof TextView ? root.findViewById(id) : null;
            if(title==null || title.getHeight()==0 || title.getText().length()==0) {
                if(attempt<3)root.postDelayed(()->attach(dialog,attempt+1),140L);
                return;
            }
            if(!"分享回答".equals(title.getText().toString().trim()))return;
            FrameLayout frame=(FrameLayout)root;
            float d=a.getResources().getDisplayMetrics().density;
            TextView chip=new TextView(dialog.getContext());
            chip.setText("分享全文 PDF");
            chip.setTag(MARK);
            chip.setContentDescription("小茵 · 分享全文 PDF");
            chip.setGravity(Gravity.CENTER);
            chip.setTextSize(13);
            chip.setTypeface(Typeface.DEFAULT_BOLD);
            chip.setSingleLine(true);
            chip.setTextColor(Color.rgb(255,255,255));
            GradientDrawable shape=new GradientDrawable();
            shape.setColor(Color.rgb(41,91,164));shape.setCornerRadius(18*d);
            chip.setBackground(shape);
            chip.setElevation(2*d);
            int width=(int)(112*d),height=(int)(34*d);
            chip.setAutoSizeTextTypeUniformWithConfiguration(10,13,1,android.util.TypedValue.COMPLEX_UNIT_SP);
            chip.setPadding((int)(5*d),0,(int)(5*d),0);
            FrameLayout.LayoutParams params=new FrameLayout.LayoutParams(width,height,Gravity.LEFT|Gravity.TOP);
            frame.addView(chip,params);
            int[] pos=new int[2];
            int[] origin=new int[2];
            ViewTreeObserver.OnPreDrawListener align=()->{
                if(!title.isShown() || !"分享回答".contentEquals(title.getText())) {
                    chip.setVisibility(View.INVISIBLE);return true;
                }
                title.getLocationInWindow(pos);
                frame.getLocationInWindow(origin);
                chip.setX(Math.max(2*d,pos[0]-origin[0]-width-12*d));
                chip.setY(pos[1]-origin[1]+(title.getHeight()-height)/2f);
                chip.setVisibility(View.VISIBLE);
                return true;
            };
            align.onPreDraw();
            frame.getViewTreeObserver().addOnPreDrawListener(align);
            chip.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener(){
                public void onViewAttachedToWindow(View v){}
                public void onViewDetachedFromWindow(View v){
                    if(frame.getViewTreeObserver().isAlive())frame.getViewTreeObserver().removeOnPreDrawListener(align);
                }
            });
            chip.setOnClickListener(v->{
                try { capture(a,dialog,chip); }
                catch(Throwable t){fail(chip,"未能读取当前回答，请展开全文后重试");}
            });
            Log.i(TAG,"Share sheet ready");
        }catch(Throwable e){Log.w(TAG,"Button unavailable: "+e.getClass().getSimpleName());}
    }

    private static WebView currentView(View root) {
        if(!root.isShown() || root.getAlpha()<.1f)return null;
        if(root instanceof WebView)return (WebView)root;
        if(!(root instanceof ViewGroup))return null;
        ViewGroup group=(ViewGroup)root;
        WebView chosen=null;long area=0;
        Rect rect=new Rect();
        for(int i=0;i<group.getChildCount();i++) {
            WebView candidate=currentView(group.getChildAt(i));
            if(candidate!=null && candidate.getGlobalVisibleRect(rect)){
                long size=(long)rect.width()*rect.height();
                if(size>area){chosen=candidate;area=size;}
            }
        }
        return chosen;
    }

    private static void fail(TextView button,String msg) {
        button.setEnabled(true);button.setText("分享全文 PDF");
        Toast.makeText(button.getContext(),msg,Toast.LENGTH_LONG).show();
    }

    private static void capture(Activity a,Dialog dialog,TextView chip) {
        WebView web=currentView(a.getWindow().getDecorView());
        if(web==null){fail(chip,"当前回答还未加载，请稍后再试");Log.i(TAG,"No visible answer WebView");return;}
        chip.setEnabled(false);
        chip.setText("提取中…");
        Runnable timeout=()->fail(chip,"读取超时，请打开回答正文后再试");
        chip.postDelayed(timeout,6000);
        web.evaluateJavascript(EXTRACT,raw->{
            chip.removeCallbacks(timeout);
            if(a.isDestroyed() || !dialog.isShowing() || chip.isEnabled())return;
            try{
                Object value=new JSONTokener(raw).nextValue();
                if(!(value instanceof String)){fail(chip,"当前页面无法提取回答");return;}
                JSONObject payload=new JSONObject((String)value);
                final int length=payload.optString("body").length();
                Log.i(TAG,"Extract body="+length+" img="+payload.optInt("images")+" method="+payload.optInt("method")+
                    " title="+payload.optString("title").length()+" author="+payload.optString("author").length());
                if(payload.optBoolean("expand")){
                    fail(chip,"请先在知乎展开这篇回答的完整正文");return;
                }
                if(length==0 || currentView(a.getWindow().getDecorView())!=web) {
                    fail(chip,"当前回答没有完整加载，请返回回答页后重试");return;
                }
                byte[] data=payload.toString().getBytes(StandardCharsets.UTF_8);
                if(data.length>3*1024*1024){fail(chip,"回答篇幅过长，请从小茵详情页导出");return;}
                ByteArrayOutputStream buf=new ByteArrayOutputStream();
                try(GZIPOutputStream zip=new GZIPOutputStream(buf)){zip.write(data);}
                if(buf.size()>350000){fail(chip,"回答体积过大，请从小茵详情页导出");return;}
                Intent i=new Intent().setClassName(APP,APP+".share.AnswerShareActivity");
                i.putExtra("answer_clip",buf.toByteArray());
                a.startActivityForResult(i,0x45A3);
                dialog.dismiss();
            }catch(Throwable e){
                Log.w(TAG,"Cannot start share: "+e.getClass().getSimpleName());
                fail(chip,"无法打开小茵，请检查系统关联启动权限");
            }
        });
    }

    // Reconstruct only the visible answer body. No DOM mutation, tokens, cookies or page scripts.
    static final String EXTRACT="""
        (function(){
          try{
            const doc=document, all=(sel,n=doc)=>Array.from(n.querySelectorAll(sel));
            const visible=e=>{const r=e.getBoundingClientRect();const s=getComputedStyle(e);
              return r.width>0&&r.height>0&&r.left<innerWidth&&r.right>0&&s.visibility!=='hidden'&&s.display!=='none'};
            const main=e=>!e.closest('[class*=Comment],[class*=comment],[class*=Recommend],[class*=recommend],footer,nav,aside,header,[aria-hidden=true]');
            const score=e=>{let b=e.getBoundingClientRect();return Math.max(0,Math.min(b.bottom,innerHeight)-Math.max(0,b.top))*Math.min(b.width,innerWidth)};
            let el,method=0;
            for(const selector of ['.RichContent-inner .RichText,.AnswerItem .RichText,.RichText.ztext','.RichContent-inner,.RichText,.ztext,.Post-RichText,.answer-content,.RichTextContainer','article,.content-inner,.Answer-content']){
              method++;
              const candidates=all(selector).filter(e=>main(e)&&visible(e));
              candidates.sort((a,b)=>score(b)-score(a));
              if(candidates.length){el=candidates[0];break}
            }
            if(!el){
              const freq=new Map();
              all('p,figure,blockquote').filter(e=>main(e)&&visible(e)).forEach(e=>{
                let p=e.parentElement;if(p&&p!==doc.body&&p.id!=='root')freq.set(p,(freq.get(p)||0)+1)});
              el=[...freq].sort((a,b)=>b[1]-a[1])[0]?.[0];method=4
            }
            if(!el)return JSON.stringify({method:0});
            const outer=el.closest('.AnswerItem,article,.ContentItem')||doc;
            const pick=(selectors)=>{for(const s of selectors){
              let x=all(s,outer).find(visible)||all(s).find(visible);
              if(x&&x.innerText&&x.innerText.length<250)return x.innerText.trim()
            }return ''};
            let title=pick(['.QuestionHeader-title','.Question-title','h1','.ContentItem-title','.QuestionTitle','[class*=QuestionTitle]','[class*=questionTitle]'])||doc.title||'';
            let author=pick(['.AuthorInfo-name','.UserLink-link','.UserName','[class*=authorName i]','[class*=userName i]','[class*=author-name i]','[class*=user-name i]','a[href*="/people/"]']);
            if(!author || author.length>45 || author.includes('\\n')){
              const bodyTop=el.getBoundingClientRect().top;
              const until=Array.from(doc.querySelectorAll('button,[role=button],a')).filter(b=>{
                if(!visible(b)||b.getBoundingClientRect().top>bodyTop+8)return false;
                const str=(b.getAttribute('aria-label')||b.innerText||'').trim();
                return /^(分享|关注|已关注|互相关注|[+＋] ?关注|关注作者)$/.test(str);
              }).sort((a,b)=>b.getBoundingClientRect().top-a.getBoundingClientRect().top)[0];
              const near=until?.getBoundingClientRect();
              let choices=[];
              const walk=doc.createTreeWalker(doc.body,NodeFilter.SHOW_TEXT);
              let text;
              while((text=walk.nextNode())){
                const t=(text.nodeValue||'').trim(),p=text.parentElement;
                if(!p||!t||t.length>36||el.contains(p)||!visible(p)||p.closest('button,nav,footer,[role=button]'))continue;
                const rect=p.getBoundingClientRect();
                if(rect.bottom>bodyTop+5||bodyTop-rect.top>200||rect.left<innerWidth*.075||rect.left>innerWidth*.58)continue;
                if(/赞同|评论|关注|关注者|回答|邀请|浏览|创作|编辑|发布|更新|收藏|分享|作者主页/.test(t))continue;
                const mid=rect.top+rect.height/2;
                const score=near?Math.abs(mid-near.top-near.height*.35):Math.abs(bodyTop-mid-68);
                if(score<27)choices.push({score,t});
              }
              choices.sort((a,b)=>a.score-b.score);
              author=choices[0]?.t||'';
            }
            const expand=all('button,[role=button],a',outer).some(e=>visible(e)&&/^(展开阅读全文|阅读全文|展开全部|展开剩余全文|购买后继续阅读)$/.test((e.innerText||'').trim()));
            const copy=el.cloneNode(true);
            all('script,style,noscript,iframe,button,footer,header,nav,aside,form,svg,video,audio,canvas,input,select,[hidden],[aria-hidden=true],[class*=Comment],[class*=comment],[class*=Recommend],[class*=recommend],[class*=Advert],[class*=Actions],[class*=Reward],[class*=Toolbar],[class*=Share],[class*=VideoCard],[class*=AuthorInfo]',copy).forEach(x=>x.remove());
            const allowed=new Set('SPAN DIV P FIGURE FIGCAPTION BLOCKQUOTE PRE CODE STRONG B EM I S U A IMG BR HR UL OL LI H1 H2 H3 H4 H5 H6 TABLE TBODY THEAD TR TD TH SUP SUB SECTION ARTICLE'.split(' '));
            all('*',copy).reverse().forEach(x=>{
              if(!allowed.has(x.tagName)){x.replaceWith(...x.childNodes);return}
              const src=x.getAttribute('data-original')||x.getAttribute('data-actualsrc')||x.getAttribute('data-default-watermark-src')||x.getAttribute('data-src')||x.getAttribute('src')||'';
              const tex=x.getAttribute('data-tex')||x.getAttribute('data-formula')||'';
              const alt=(x.getAttribute('alt')||'').slice(0,180);
              for(const a of Array.from(x.attributes))x.removeAttribute(a.name);
              if(x.tagName==='IMG'){
                if(tex&&tex.length<5000)x.src='https://www.zhihu.com/equation?tex='+encodeURIComponent(tex);
                else if(/^(?:https?:)?\\/\\//i.test(src))x.setAttribute('src',src.startsWith('//')?'https:'+src:src);
                else{x.replaceWith(doc.createTextNode(alt||'[图片尚未加载]'));return}
                if(alt)x.alt=alt;
              }
            });
            const source=(doc.querySelector('link[rel=canonical]')?.href||location.href).split(/[?#]/)[0];
            return JSON.stringify({body:copy.innerHTML,images:all('img',copy).length,title,author,source,expand,method});
          }catch(e){return JSON.stringify({method:-1})}
        })()
        """;
}
