import {ReadingShelf} from './ReadingTools';
import type {OpenDiscussion} from '../api/discussion';
import React,{useEffect,useRef,useState} from 'react';
import {Archive,BookMarked,CalendarDays,ChartColumn,ChevronRight,FolderPlus,History,Images,Link2,Menu,ScanSearch,ShieldCheck,Trash2,UploadCloud} from 'lucide-react';
import type {ActiveSearchQuery} from './CommandSearchModal';
import {type Page,type Tab,type Reader,type Source,type Picture,lib,useRead,send} from '../api/library';
import {formatTime,platformDisplayName,safeExternalHref} from '../utils/format';
import {Notice,Pages,VersionList} from './LibraryReader';
import {MaintenanceBoard,MediaRepair} from './Preservation';
import {StorageBoard} from './StorageBoard';
import {CollectionStats} from './CollectionStats';
import {CaptureCalendar} from './CaptureCalendar';

type Folder={id:number;name:string;filters:ActiveSearchQuery};
type Link=Source & {url:string;host:string;category:string;preview:string};
const groups:[Tab,string,typeof Menu][][]=[
  [['calendar','收录日历',CalendarDays],['versions','历史版本',History],['pictures','以图搜图',Images],['stats','收录统计',ChartColumn]],
  [['reading','阅读与收藏',History],['folders','智能文件夹',BookMarked],['links','资源链接',Link2]],
  [['storage','空间分析',ChartColumn],['media','缺图修复',ScanSearch],['backup','备份与校验',ShieldCheck]]
];
const titles=['时光机','资料库','数据管理'];
const tip:Record<Tab,string>={
  calendar:'按日期回到当时的收录现场',versions:'找回后来被改写的段落',pictures:'从已有图片或本地文件追溯出处',
  reading:'接着上次打开的回答或楼层阅读，整理手机和网页的收藏',folders:'保存检索条件，打开时自动纳入新内容',links:'从正文和回复中提取的外部链接',stats:'按平台和时段观察收录情况',
  media:'按来源查看下载异常，选择重试或手动补图',storage:'查看原图和索引占用，不会删除文件',backup:'独立备份、恢复演练与文件校验'
};

export function SaveFolder({search}:{search:ActiveSearchQuery}){
  const [open,toggle]=useState(false);
  const [value,set]=useState(''),[msg,note]=useState('');
  const [busy,wait]=useState(false);
  async function save(e:React.FormEvent){
    e.preventDefault();
    if(!value.trim()||busy)return;
    wait(true);note('');
    try{
      await send('/folders',{...search,name:value.trim(),startDate:search.startDate||null,endDate:search.endDate||null});
      note('已保存至资料库');toggle(false);set('');
    }catch(e){note(e instanceof Error?e.message:'请重试')}finally{wait(false)}
  }
  return <>
    <button className="pill-btn" onClick={()=>{toggle(!open);note('')}}><FolderPlus size={13}/>保存检索</button>
    {open&&<form className="lib-actions lib-fill" onSubmit={save}>
      <input className="lib-input" placeholder="智能文件夹名称" aria-label="智能文件夹名称" required maxLength={48} value={value} onChange={e=>set(e.target.value)}/>
      <button className="btn btn-primary" disabled={busy}>保存</button>
    </form>}{msg&&<span role="status" className="lib-meta">{msg}</span>}
  </>
}

function Folders({search}:{search:(q:ActiveSearchQuery)=>void}){
  const [rev,update]=useState(0),[remove,select]=useState(0),[msg,note]=useState('');
  const {data,error}=useRead<{items:Folder[]}>('/folders',rev);
  async function discard(id:number){
    try{await lib('/folders/'+id,{method:'DELETE'});update(x=>x+1);select(0)}
    catch(e){note(e instanceof Error?e.message:'移除失败')}
  }
  if(!data)return <Notice error={error}/>;
  return <div className="lib-stack">
    <p className="lib-meta">在时间流搜索后点「保存检索」。文件夹只保留条件，不会复制记录。移除文件夹也不会删除内容。</p>
    {!data.items.length&&<Notice>还没有智能文件夹</Notice>}
    {msg&&<Notice error={msg}/>}
    <div className="lib-grid">{data.items.map(x=><div className="lib-box" key={x.id}>
      <div className="lib-row-head"><strong>{x.name}</strong><button className="btn-icon" aria-label={'移除'+x.name} onClick={()=>select(x.id)}><Trash2 size={15}/></button></div>
      <p>{x.filters.query}</p>
      <div className="lib-meta">{x.filters.platforms.map(platformDisplayName).join('、')||'全部平台'} · {x.filters.onlyPrimary?'仅主内容':'含评论'}{x.filters.onlyWithImages?' · 有图':''}{x.filters.onlyStarred?' · 星标':''}{x.filters.author?' · '+x.filters.author:''}</div>
      <div className="lib-actions">{remove===x.id?<><button className="btn" onClick={()=>discard(x.id)}>确认移除文件夹</button><button className="btn" onClick={()=>select(0)}>取消</button></>:
        <button className="lib-inline" onClick={()=>search(x.filters)}>查看最新结果 <ChevronRight size={14}/></button>}</div>
    </div>)}</div>
  </div>
}

function ResourceLinks({q,platform,onRecord}:{q:string;platform:string;onRecord:(id:number)=>void}){
  const [page,set]=useState(0),[cat,filter]=useState('');
  const {data,error}=useRead<Page<Link>>('/resources?'+new URLSearchParams({q,platform,category:cat,page:String(page)}));
  return <div className="lib-stack">
    <div className="lib-actions">{[['','全部'],['code','代码仓库'],['file','文件'],['web','其他网页']].map(([id,name])=>
      <button key={id} className={'pill-btn '+(id===cat?'active':'')} onClick={()=>{set(0);filter(id)}}>{name}</button>)}
      <small className="lib-meta">{data?.total??'…'} 处引用 · 未自动访问外部网站</small></div>
    {(!data||!data.items.length)&&<Notice empty={!!data} error={error}/>}
    <div className="lib-rows">{data?.items.map(r=><div key={r.recordId+r.url} className="lib-row">
      <div className="lib-row-head"><b>{r.host}</b><span>{platformDisplayName(r.platform)} · {formatTime(r.time)}</span></div>
      <a className="lib-link" href={safeExternalHref(r.url)||undefined} target="_blank" rel="noreferrer noopener">{r.url}</a>
      <button className="lib-path" onClick={()=>onRecord(r.recordId)}>出处 · {r.title||r.preview||r.author||'查看讨论'} <ChevronRight size={13}/></button>
    </div>)}</div>
    {data&&<Pages page={page} total={data.total} size={data.size} change={set}/>}
  </div>
}

function Pictures({id,onRecord,onSimilar}:{id?:number;onRecord:(id:number)=>void;onSimilar:(id:number)=>void}){
  const [items,set]=useState<Picture[]>([]),[busy,wait]=useState(false);
  const [error,warn]=useState(''),[msg,note]=useState(''),[preview,show]=useState('');
  const [remote,allow]=useState(false),[selected,pick]=useState<File|number|undefined>(id);
  const [drag,highlight]=useState(false);
  const {data}=useRead<{visionProvider:string;fingerprints:number}>('/storage');
  const controller=useRef<AbortController | null>(null);
  const external=!!data&&!['local_onnx','disabled'].includes(data.visionProvider);
  const url=useRef('');
  async function find(src:File|number){
    controller.current?.abort();
    const ctrl=new AbortController();controller.current=ctrl;
    const file=typeof src==='number'?undefined:src;
    if(file&&file.size>50*1024*1024){warn('请使用小于 50 MiB 的图片');wait(false);return}
    if(url.current)URL.revokeObjectURL(url.current);
    url.current=file?URL.createObjectURL(file):'';
    show(url.current);pick(src);wait(true);warn('');note('');set([]);
    try{
      const a=await lib<{items:Picture[];notice:string}>('/pictures?'+new URLSearchParams({...(typeof src==='number'?{media:String(src)}:{}),external:String(remote&&external)}),
        {method:'POST',body:file,signal:ctrl.signal});
      if(!ctrl.signal.aborted){set(a.items);note(a.notice)}
    }catch(e){if(!ctrl.signal.aborted)warn(e instanceof Error?e.message:'搜图失败')}
    finally{if(!ctrl.signal.aborted)wait(false)}
  }
  useEffect(()=>{
    if(id)find(id);
    return ()=>{controller.current?.abort();if(url.current)URL.revokeObjectURL(url.current)};
  },[id]);
  const kinds={exact:'文件一致',near:'指纹近似',visual:'画面相似'};
  return <div className="lib-stack">
    <label className={'lib-drop'+(drag?' drag':'')} onDragOver={e=>{e.preventDefault();highlight(true)}} onDragLeave={()=>highlight(false)}
       onDrop={e=>{e.preventDefault();highlight(false);if(e.dataTransfer.files[0])find(e.dataTransfer.files[0])}}>
      {preview?<img src={preview} alt="查询图片"/>:<UploadCloud size={26}/>}
      <span><b>{busy?'正在检索…':'选择或拖入图片'}</b><small>查询图片不写入归档 · 也可以从图库灯箱发起</small></span>
      <input type="file" aria-label="选择查询图片" className="visually-hidden" accept="image/*" onChange={e=>{if(e.target.files?.[0])find(e.target.files[0]);e.target.value=''}}/>
    </label>
    <div className="lib-meta">已建立 {data?.fingerprints??'…'} 个近似指纹，可在「数据管理 → 备份与校验」增量建立。画面相似度仅用于排序。</div>
    {external&&<label><input type="checkbox" checked={remote} onChange={e=>allow(e.target.checked)}/> 允许本次将查询缩略图发送给配置的外部视觉服务</label>}
    {selected&&<div className="lib-actions"><button disabled={busy} className="btn" onClick={()=>find(selected)}>重新检索</button><span>{items.length} 组结果</span></div>}
    {msg&&<Notice>{msg}</Notice>}{error&&<Notice error={error}/>}
    {selected&&!busy&&!error&&!items.length&&<Notice empty/>}
    <div className="lib-grid">{items.map(pic=><article key={pic.sha} className="lib-box lib-picture">
      <a href={'/api/v1/media/'+pic.sha} rel="noreferrer" target="_blank">
        <img loading="lazy" src={'/api/v1/media/'+pic.sha+'?thumb=1'} alt="已收录配图"/>
      </a>
      <div className="lib-row-head"><strong>{kinds[pic.kind]}{pic.kind!=='exact'?' · '+(100*pic.score).toFixed(1)+'%':''}</strong><span>{pic.width} × {pic.height}</span></div>
      <div className="lib-actions"><span className="lib-meta">{pic.sources.length} 处引用 · 最早收录 {formatTime(pic.sources[0].time)}</span>
      <button className="lib-inline" onClick={()=>onSimilar(pic.mediaId)}>用这张搜</button></div>
      <details open={pic.sources.length<4}><summary>查看出处</summary>
       {pic.sources.map(s=><button key={s.recordId} className="lib-path" onClick={()=>onRecord(s.recordId)}>
        {platformDisplayName(s.platform)} · {s.author} · {s.title||formatTime(s.time)}</button>)}</details>
    </article>)}</div>
  </div>
}

interface Props{
  open:OpenDiscussion;
  jump:(id:number)=>void;
  tab:Tab;change:(t:Tab)=>void;platforms:string[];similar? :number;
  onSimilar:(id:number)=>void;read:(r:Reader)=>void;search:(q:ActiveSearchQuery)=>void;menu:()=>void;
}
export function LibraryDesk({open,jump,tab,change,platforms,similar,onSimilar,read,search,menu}:Props){
  const section=groups.findIndex(g=>g.some(([k])=>k===tab));
  const [query,input]=useState(''),[q,commit]=useState(''),[platform,filter]=useState(''),[changed,select]=useState(false);
  const [pulse,refresh]=useState(0);
  const state=useRead<{ready:boolean;error:boolean;progress:{phase:string;done:number;total:number}}>('/status',pulse);
  useEffect(()=>{
    if(!state.data||state.data.ready||state.error)return;
    const timer=setTimeout(()=>refresh(x=>x+1),2200);
    return ()=>clearTimeout(timer)
  },[state.data,state.error]);
  const record=(id:number)=>read({type:'thread',id});
  const group=groups[section];
  const showForm=tab==='links'||tab==='versions';
  const needIndex=['calendar','versions','links','stats'].includes(tab);
  return <section className="lib-desk">
    <header className="lib-top">
      <div className="lib-actions"><button className="btn-icon mobile-only" onClick={menu} aria-label="打开菜单"><Menu size={19}/></button>
        <h1>{titles[section]}</h1></div>
      <nav>{group.map(([k,name,Icon])=><button className={'lib-tab '+(tab===k?'is-on':'')} key={k} onClick={()=>change(k)}>
        <Icon size={15}/>{name}</button>)}</nav>
    </header>
    <div className="lib-scroll" key={tab}><div className="lib-wrap">
      <div className="lib-intro"><span>{tip[tab]}</span><span className="lib-edition">小茵阅览室</span></div>
      {showForm&&<form className="lib-actions lib-controls" onSubmit={e=>{e.preventDefault();commit(query.trim())}}>
        <input type="search" className="lib-input" placeholder={tab==='links'?'搜索链接、站点或标题':'搜索以往版本里出现过的文字'} maxLength={200}
          value={query} onChange={e=>{input(e.target.value);if(!e.target.value)commit('')}}/>
        <select className="lib-input" aria-label="选择平台" value={platform} onChange={e=>filter(e.target.value)}>
          <option value="">全部平台</option>{platforms.map(p=><option key={p} value={p}>{platformDisplayName(p)}</option>)}
        </select>
        {tab==='versions'&&<label><input type="checkbox" checked={changed} onChange={()=>select(!changed)}/> 仅内容变过</label>}
        <button className="btn btn-primary">查找</button>
      </form>}
      {needIndex&&!state.data?.ready?<Notice error={state.error|| (state.data?.error?'资料索引未就绪，正在后台重试':'')}>
        正在整理索引　{state.data?.progress.phase} {state.data?.progress.done} / {state.data?.progress.total}</Notice>:<>
        {tab==='calendar'&&<CaptureCalendar onRecord={record} onVersion={id=>read({type:'article',id})}/>}
        {tab==='versions'&&<VersionList key={q+platform+changed} q={q} changed={changed} platform={platform} onOpen={read}/>}
        {tab==='stats'&&<CollectionStats onRecord={record}/>}
        {tab==='pictures'&&<Pictures id={similar} onSimilar={onSimilar} onRecord={record}/>}
        {tab==='reading'&&<ReadingShelf open={open} onRecord={record} jump={jump}/>}
        {tab==='folders'&&<Folders search={search}/>}
        {tab==='links'&&<ResourceLinks key={q+platform} q={q} platform={platform} onRecord={record}/>}
        {tab==='storage'&&<StorageBoard onSimilar={onSimilar} onRecord={record}/>}
        {tab==='media'&&<MediaRepair platforms={platforms} onRecord={record}/>}
        {tab==='backup'&&<MaintenanceBoard/>}
      </>}
    </div></div>
  </section>
}
