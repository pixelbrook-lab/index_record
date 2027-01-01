import React, {useEffect, useState} from 'react';
import {Bookmark, History, RefreshCw} from 'lucide-react';
import {lib, useRead} from '../api/library';
import type {DiscussionNode, OpenDiscussion} from '../api/discussion';
import type {RecordItem} from '../api/client';
import {formatTime, platformDisplayName} from '../utils/format';
import {Notice, Pages} from './LibraryReader';
import {FocusShelf} from './ActivityTools';
import {TopicPin} from './ResearchTopics';
import {PassageShelf, type JumpToPassage} from './PassageTools';

type Guard = {archiveId: string; archiveGeneration: number};
type Position = {
  platform: string; topicId: string; platformId: string; floor: number | null;
  openedAt: number; seenThrough: number; title?: string; stored?: boolean;
};
type Saved = Pick<RecordItem, 'platform' | 'platformId' | 'id' | 'title' | 'captureTime'> & {
  later: boolean; starred: boolean; tags: string[]; excerpt: string; author: string;
};

function put<T>(path:string, body: unknown, guard: Guard) {
  return lib<T>(path, {
    method:'PUT',
    headers:{'Content-Type':'application/json', 'X-Archive-Id':guard.archiveId,
      'X-Archive-Min-Generation':String(guard.archiveGeneration)},
    body:JSON.stringify(body),
  });
}

export function AnswerStatus({record}: {record:RecordItem}) {
  if(record.platform!=='zhihu' || record.recordType!=='answer')return null;
  let mark='';
  try {mark=JSON.parse(record.extraMetadata||'{}').zhihu_body} catch { /* older capture */ }
  const label=mark==='excerpt'?'仅有摘要':mark==='partial'?'正文未展开':mark==='body'?'已获取正文':'完整性未知';
  return <span className="lib-meta">{label}</span>;
}

export function LaterToggle({record}: {record: RecordItem}) {
  const {platform,platformId} = record;
  const [rev, reload] = useState(0);
  const {data} = useRead<Guard & {item:Saved | null}>('/collection?' + new URLSearchParams({platform,platformId}),rev);
  const [busy,wait]=useState(false);
  const [failed,fail]=useState(false);
  const item=data?.item;
  if(!data || !item)return null;
  return <><button type="button" className={'pill-btn'+(item.later?' active':'')} disabled={busy} aria-pressed={item.later}
    title={failed?'保存失败，点击重试':item.later?'移出稍后读':'加入稍后读'}
    onClick={async()=>{
      wait(true);fail(false);
      try{
        await put('/collection',{platform,platformId,later:!item.later,changedAt:Date.now()},data);
        reload(n=>n+1);
      } catch {fail(true)} finally {wait(false)}
    }}>
    <Bookmark size={13} fill={item.later?'currentColor':'none'}/>{failed?'重试':item.later?'已存稍后读':'稍后读'}
  </button><TopicPin key={platform+':'+platformId} item={record} guard={data}/></>
}

/** The incoming position is a bookmark for this visit. Don't move it while the user is browsing the directory. */
export function PositionTools({platform, topicId, target, reading, since, jump, filter}: {
  platform:string; topicId:string; target:DiscussionNode | null | undefined;
  reading:boolean; since?:number; jump:(id:string)=>void; filter:(at?:number)=>void;
}) {
  const [rev,check] = useState(0);
  const {data,error} = useRead<Guard & {progress:Position|null}>('/progress?'+new URLSearchParams({platform,topicId}),rev);
  const [failed,fail] = useState(false);
  const [saved,setSaved] = useState<Position|null>(null);
  const [intent,commit] = useState(0);
  const key=target?.platformId;
  const stored=target?.state==='stored';
  const floor=target?.floor;
  const captured=target?.captureTime;
  const previous=data?.progress;
  useEffect(()=>{
    if(!data || !stored || !key || !reading || key===topicId)return;
    let stale=false;
    const timer=window.setTimeout(()=>{
      if(document.visibilityState==='hidden')return;
      const mark:Position={platform,topicId,platformId:key,openedAt:Date.now(),floor:floor??null,seenThrough:captured||0};
      put<{progress:Position}>('/progress',mark,data).then(r=>{
        window.dispatchEvent(new Event('reading-updated'));
        if(!stale){setSaved(r.progress);fail(false)}
      }).catch(()=>{if(!stale)fail(true)});
    },650);
    return ()=>{stale=true; window.clearTimeout(timer)};
  },[data,stored,key,reading,topicId,platform,floor,captured,intent]);

  if(error)return <button className="lib-inline" onClick={()=>check(n=>n+1)}>重新读取进度</button>;
  const anchor = previous ?? saved;
  return <div className="lib-actions reading-position" aria-label="讨论阅读进度">
    {anchor && (anchor.platformId!==key || !reading) &&
      <button className="lib-inline" onClick={()=>jump(anchor.platformId)}>
        <History size={14}/> 继续阅读{anchor.floor!=null?' · #'+anchor.floor:''}
      </button>}
    {!!anchor?.seenThrough && <button className={'pill-btn'+(since?' active':'')} aria-pressed={!!since}
      title="仅按上次位置的收录时间筛选，包括之前读过又重新收录的内容"
      onClick={()=>filter(since?undefined:anchor.seenThrough)}>{since?'显示全部':'只看新增收录'}</button>}
    {failed?<button className="lib-inline" onClick={()=>commit(n=>n+1)}>进度未保存，重试</button>:
      reading && saved?.platformId===key && <span className="lib-meta" role="status">阅读位置已保存</span>}
  </div>
}

export function ReadingShelf({open,onRecord,jump}: {open:OpenDiscussion;onRecord:(id:number)=>void;jump:JumpToPassage}) {
  const [scope,select]=useState('recent');
  const [rev,reload]=useState(0);
  const [page,pageTo]=useState(0);
  const recent=scope==='recent';
  const passages=scope==='passages';
  const focus=scope==='followed' || scope==='repeated';
  const history=useRead<{items:Position[]}>(recent?'/progress/recent?limit=60':null,rev);
  const saved=useRead<{items:Saved[];size:number;total:number}>(!recent&&!focus&&!passages?'/collection/list?scope='+scope+'&page='+page:null,rev);
  useEffect(()=>{
    function update(){reload(n=>n+1)}
    window.addEventListener('focus',update);
    window.addEventListener('reading-updated',update);
    return ()=>{window.removeEventListener('focus',update); window.removeEventListener('reading-updated',update)};
  },[]);
  const result=recent?history:saved;
  return <section className="lib-stack">
    <div className="lib-actions">
      {[['recent','继续阅读'],['followed','特别关注'],['repeated','反复看过'],['later','稍后读'],['starred','星标'],['tagged','有标签'],['passages','摘录']].map(([k,name])=>
        <button key={k} className={'pill-btn'+(scope===k?' active':'')} aria-pressed={scope===k}
          onClick={()=>{select(k);pageTo(0)}}>{name}</button>)}
      <button className="btn-icon" aria-label="刷新阅读记录" onClick={()=>focus
        ? window.dispatchEvent(new Event('reading-activity-updated')) : reload(n=>n+1)}><RefreshCw size={15}/></button>
    </div>
    {passages && <PassageShelf jump={jump} rev={rev}/>}
    {focus && <FocusShelf key={scope} view={scope} open={item =>
      ['stage1st','nga','zhihu','bilibili','twitter','tieba'].includes(item.platform)
        ? open({platform:item.platform,platformId:item.platformId,article:true})
        : jump(item.id)}/>}
    {!focus && !passages && !result.data && <Notice error={result.error}/>}
    {result.data?.items.length===0 && <Notice empty>{recent?'打开一条讨论中的回答或楼层后，可在这里接着读。':'这里暂时没有内容。'}</Notice>}
    {!focus && !passages && <div className="lib-rows">
      {recent && history.data?.items.map(p=>
       <button className="lib-row" key={p.platform+':'+p.topicId} style={{textAlign:'left'}} disabled={!p.stored}
         onClick={()=>open({platform:p.platform,platformId:p.platformId,article:true})}>
        <div className="lib-meta">{platformDisplayName(p.platform)} · {formatTime(p.openedAt)}{p.floor!=null?' · #'+p.floor:''}</div>
        <strong>{p.title||'未命名讨论'}</strong>{!p.stored&&<span> · 等待正文同步</span>}
       </button>)}
      {!recent && saved.data?.items.map(item=>
       <button key={item.id} className="lib-row" style={{textAlign:'left'}} onClick={()=>onRecord(item.id)}>
        <div className="lib-meta">{platformDisplayName(item.platform)} · {item.author||'匿名'} · {formatTime(item.captureTime)}</div>
        <strong>{item.title||item.excerpt||'无标题内容'}</strong>
        {!!item.tags.length && <div className="lib-meta">{item.tags.join(' · ')}</div>}
       </button>)}
    </div>}
    {!recent && saved.data && <Pages page={page} size={saved.data.size} total={saved.data.total} change={pageTo}/>}
  </section>
}
