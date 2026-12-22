import React,{useEffect,useRef,useState} from 'react';
import { supportsDirectory, type OpenDiscussion } from '../api/discussion';
import { ArrowLeft, ArrowRight, BookOpen, Download, X } from 'lucide-react';
import {type Reader,type Version,type Article,type Page,type Thread,type ThreadRow,useRead} from '../api/library';
import {formatTime,platformDisplayName} from '../utils/format';
import {ActivityTools} from './ActivityTools';
import {ArchiveHistory,ArchiveStatus} from './ArchiveHistory';
import {newOpening} from '../api/activity';

export function Pages({page,total,size,change}:{page:number;total:number;size:number;change:(p:number)=>void}){
  if(total<=size)return null;
  const max=Math.ceil(total/size);
  return <nav className="lib-pages" aria-label="分页">
    <button className="btn" disabled={page<=0} onClick={()=>change(page-1)}><ArrowLeft size={14}/>上一页</button>
    <span>{page+1} / {max} 页 · {total.toLocaleString()} 条</span>
    <button className="btn" disabled={page>=max-1} onClick={()=>change(page+1)}>下一页<ArrowRight size={14}/></button>
  </nav>
}

function Mark({text,terms}:{text:string;terms?:string[]}){
  const words=terms?.map(x=>x.trim()).filter(Boolean).slice(0,20).sort((a,b)=>b.length-a.length);
  if(!words?.length)return <>{text}</>;
  const re=new RegExp('('+words.map(x=>x.replace(/[.*+?^${}()|[\]\\]/g,'\\$&')).join('|')+')','gi');
  return <>{text.split(re).map((s,i)=>i%2?<mark key={i}>{s}</mark>:s)}</>
}

export function Notice({error,empty,children}:{error?:string;empty?:boolean;children?:React.ReactNode}){
  return <p className={'lib-notice'+(error?' lib-error':'')} role={error?'alert':'status'}>{error||children||(empty?'没有符合条件的内容':'正在读取…')}</p>
}

export function VersionList({record,q='',platform='',changed=false,onOpen}:{record?:number;q?:string;platform?:string;changed?:boolean;onOpen:(r:Reader)=>void}){
  const [page,set]=useState(0);
  const {data,error}=useRead<Page<Version>>(`/versions?q=${encodeURIComponent(q)}&platform=${encodeURIComponent(platform)}&changed=${changed}&page=${page}${record?'&record='+record:''}`);
  if(!data||!data.items.length)return <Notice error={error} empty={!!data}/>;
  return <><div className="lib-meta">{data.total} 个文本版本 · 标题和正文相同的快照折叠展示</div>
   <div className="lib-rows">{data.items.map(v=><button className="lib-row" key={v.id} onClick={()=>onOpen({type:'article',id:v.id,terms:q?[q]:[]})}>
      <div className="lib-row-head"><span>{platformDisplayName(v.platform)} · {formatTime(v.lastTime)}</span><span className="lib-tag">{v.count} 次收录</span></div>
      {v.title&&<strong><Mark text={v.title} terms={[q]}/></strong>}
      <p><Mark text={v.preview} terms={[q]}/></p>
    </button>)}</div><Pages page={page} total={data.total} size={data.size} change={set}/></>
}

function Historical({r,open}:{r:Reader;open:(id:number)=>void}){
  const [page,set]=useState(0);
  const {data,error}=useRead<Article>(`/versions/${r.id}?page=${page}`);
  if(!data)return <Notice error={error}/>;
  return <><div className="lib-actions"><span className="lib-tag">{platformDisplayName(data.platform)}</span>
    {data.recordId&&<button className="btn" onClick={()=>open(data.recordId!)}>查看当前归档</button>}</div>
    <h2>{data.title||'历史正文'}</h2><p className="lib-meta">首次收录 {formatTime(data.firstTime)} · 末次 {formatTime(data.lastTime)}</p>
    <details><summary>这版的全部收录时间（{data.count}）</summary>
      {data.captures.map(s=><p key={s.id} className="lib-meta">{new Date(s.ts).toLocaleString()} · 快照 {s.id}</p>)}
      <Pages page={page} size={data.size} total={data.count} change={set}/></details>
    <article className="lib-text"><Mark text={data.text||'此版本没有可提取的正文文字'} terms={r.terms}/></article></>
}

function ThreadView({r,open,go,onDiscussion}:{onDiscussion:OpenDiscussion;r:Reader;open:(id:number)=>void;go:(r:Reader)=>void}){
  const [page,set]=useState<number|null>(null);
  const [target,setTarget]=useState(r.id);
  const [intent,setIntent]=useState(r.intent);
  const focus=useRef<HTMLDivElement>(null);
  const [jump,setJump]=useState('');
  const {data,error}=useRead<Thread>(`/thread/${target}${page===null?'':'?page='+page}`);
  useEffect(()=>{
    if(data)focus.current?.scrollIntoView({block:'center'});
  },[data]);
  if(!data)return <Notice error={error}/>;
  const resolvedTarget = data.target;
  const selected = data.root.id===resolvedTarget ? data.root : data.items.find(i=>i.id===resolvedTarget);
  function locate(id:number){setIntent(newOpening());setTarget(id);set(null)}
  function row(item:ThreadRow,index:number){
    return <div className={'lib-comment'+(item.id===resolvedTarget?' hit':'')} ref={item.id===resolvedTarget?focus:undefined} key={item.id} data-record={item.id}>
      <div className="lib-row-head">
       <span><b>#{index+1}</b>　{item.authorName||'匿名'} · {formatTime(item.publishTime||item.captureTime)}</span>
       {item.id===resolvedTarget&&<span className="lib-tag">当前定位</span>}
      </div>
      {item.parentRecordId&&item.parentRecordId!==data!.root.id&&<button className="lib-inline" onClick={()=>locate(item.parentRecordId!)}>↖ 查看所回复的内容</button>}
      <p className="lib-text"><Mark text={item.plainText||item.title||'（图片或附件）'} terms={r.terms}/></p>
      <div className="lib-actions">{item.media?.filter(m=>m.status==='DONE').map(img=>
        <a key={img.media_id} href={img.orig_url} target="_blank" rel="noreferrer"><img className="lib-mini" loading="lazy" src={img.thumb_url} alt="已归档配图"/></a>)}
        <button className="lib-inline" onClick={()=>supportsDirectory(item)
          ? onDiscussion({platform:item.platform,platformId:item.platformId,article:true,terms:r.terms})
          : open(item.id)}>打开详情</button>
        <button className="lib-inline" onClick={()=>go({type:'versions',id:item.id})}>文本版本</button>
      </div>
    </div>
  }
  return <>
    <div className="lib-row-head"><span>{platformDisplayName(data.root.platform)} · {data.total} 条关联回复</span>
      {supportsDirectory(data.root)&&<button className="btn" onClick={()=>onDiscussion({platform:data.root.platform,platformId:data.root.platformId,terms:r.terms})}>讨论目录</button>}
      <button className="btn" onClick={()=>supportsDirectory(data.root)
          ? onDiscussion({platform:data.root.platform,platformId:data.root.platformId,article:true,terms:r.terms})
          : open(data.root.id)}><BookOpen size={14}/>打开{data.partial?'上级':'主帖'}</button></div>
    <h2 className="lib-heading">{data.root.title||data.root.plainSnippet||data.root.authorName||'归档讨论'}</h2>
    {selected && <div className="lib-actions lib-detail-actions" key={selected.id}>
      <ActivityTools record={selected} intent={intent} open={item=>supportsDirectory(selected)
        ? onDiscussion({platform:item.platform,platformId:item.platformId,article:true}) : open(item.id)}/>
      <ArchiveHistory record={selected} selectRef={platformId=>onDiscussion({platform:selected.platform,platformId,article:true})}/>
      <ArchiveStatus record={selected}/>
    </div>}
    {data.partial&&<Notice>主帖未完整收录，下面展示可追溯的讨论分支。</Notice>}
    {data.root.plainText&&<details><summary>展开起始正文</summary><p className="lib-text">{data.root.plainText}</p></details>}
    {data.ancestors.length>0&&<details open className="lib-ancestors"><summary>回复路径 · {data.ancestors.length} 级</summary>
      {data.ancestors.map(it=><button key={it.id} className="lib-path" onClick={()=>locate(it.id)}>{it.authorName||'匿名'} · {(it.plainText||it.title).slice(0,100)}</button>)}</details>}
    <div className="lib-thread-nav">
     <div className="lib-actions"><span className="lib-meta">按归档顺序编号，非原站楼层</span>
      {target!==r.id&&<button className="lib-inline" onClick={()=>locate(r.id)}>返回命中</button>}
      {data.targetIndex>=0&&<button className="lib-inline" onClick={()=>{set(Math.floor(data.targetIndex/data.size));focus.current?.scrollIntoView({block:'center'})}}>定位 #{data.targetIndex+1}</button>}
      {data.total>data.size&&<form onSubmit={e=>{e.preventDefault();const n=Number(jump);if(n>=1&&n<=Math.ceil(data.total/data.size))set(n-1)}}>
        <input aria-label="跳转页码" className="lib-input" type="number" min="1" max={Math.ceil(data.total/data.size)} value={jump} onChange={e=>setJump(e.target.value)} placeholder="页码" style={{maxWidth:80}}/>
        <button className="btn">跳转</button></form>}
     </div>
     <Pages page={data.page} total={data.total} size={data.size} change={set}/>
    </div>
    {data.items.map((it,i)=>row(it,data.page*data.size+i))}
    {!data.items.length&&<Notice>暂无其他关联回复</Notice>}
    <Pages page={data.page} total={data.total} size={data.size} change={set}/>
  </>
}

function ExportView({id}:{id:number}){
  const [images,setImages]=useState(true);
  const [discussion,setDiscussion]=useState(false);
  const [error,setError]=useState('');
  const [busy,setBusy]=useState(false);
  async function download(fmt:'html'|'md'){
    setBusy(true);setError('');
    try{
      const resp=await fetch(`/api/v1/library/export/${id}?fmt=${fmt}&images=${images}&discussion=${discussion}`);
      if(!resp.ok)throw new Error((await resp.json()).detail||'无法导出');
      const url=URL.createObjectURL(await resp.blob());
      const name=resp.headers.get('content-disposition')?.match(/filename\*=utf-8''([^;]+)/i)?.[1];
      const a=document.createElement('a');a.href=url;a.download=name?decodeURIComponent(name):'小茵摘录-'+id+'.'+fmt;
      a.click();window.setTimeout(()=>URL.revokeObjectURL(url),30000);
    }catch(e){setError(e instanceof Error?e.message:'下载失败')}finally{setBusy(false)}
  }
  return <div className="lib-stack">
    <p>默认只导出当前一篇，保留标题、作者、来源和正文。单文件 HTML 最高 96 MiB。</p>
    <label><input type="checkbox" checked={images} onChange={()=>setImages(!images)}/> 将已归档配图嵌入 HTML，离线也能看</label>
    <label><input type="checkbox" checked={discussion} onChange={()=>setDiscussion(!discussion)}/> 改为导出整串讨论，包含主帖及关联回复</label>
    <div className="lib-actions"><button className="btn btn-primary" onClick={()=>download('html')} disabled={busy}><Download size={15}/>单文件 HTML</button>
      <button className="btn" onClick={()=>download('md')} disabled={busy}>Markdown</button></div>
    <div className="lib-meta">Markdown 适合编辑，不打包图片。请先检查内容和链接再对外分享。</div>
    {busy&&<Notice>正在生成文件…</Notice>}{error&&<Notice error={error}/>}
  </div>
}

export function LibraryReader({r,close,open,onDiscussion}:{onDiscussion:OpenDiscussion;r:Reader;close:()=>void;open:(id:number)=>void}){
  const [stack,setStack]=useState<Reader[]>([r]);
  const current=stack[stack.length-1];
  const dialog=useRef<HTMLDialogElement>(null);
  useEffect(()=>{const d=dialog.current!;d.showModal();return ()=>d.close()},[]);
  const go=(next:Reader)=>setStack(old=>old.concat(next));
  const jump=(id:number)=>{close();open(id)};
  return <dialog ref={dialog} className="lib-dialog" onCancel={e=>{e.preventDefault();close()}} aria-label="资料阅读">
    <div className="lib-dialog-top">
      {stack.length>1&&<button className="btn-icon" aria-label="返回" onClick={()=>setStack(s=>s.slice(0,-1))}><ArrowLeft size={18}/></button>}
      <strong>{{thread:'完整讨论',article:'历史正文',versions:'全部文本版本',export:'离线摘录'}[current.type]}</strong>
      <button className="btn-icon" aria-label="关闭阅读" onClick={close}><X size={19}/></button>
    </div>
    <div className="lib-dialog-body" key={current.type+current.id}>
      {current.type==='thread'&&<ThreadView r={current} go={go} open={jump} onDiscussion={onDiscussion}/>}
      {current.type==='versions'&&<VersionList record={current.id} onOpen={go}/>}
      {current.type==='article'&&<Historical r={current} open={jump}/>}
      {current.type==='export'&&<ExportView id={current.id}/>}
    </div>
  </dialog>
}
