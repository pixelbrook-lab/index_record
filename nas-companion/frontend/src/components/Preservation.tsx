import React,{useEffect,useState} from 'react';
import {Archive,CheckCircle2,ChevronRight,FileCheck2,RefreshCw,RotateCcw,ShieldCheck,UploadCloud,X} from 'lucide-react';
import {lib,send,useRead,type Maintenance,type Action,type Job,type Page,type Source} from '../api/library';
import {formatBytes,formatTime,platformDisplayName} from '../utils/format';
import {Notice,Pages} from './LibraryReader';

const actionTitle:Record<Action,string>={backup:'创建完整备份',inspect:'运行一致性检查',verify:'校验备份',recover:'恢复到新目录',fingerprints:'建立图片指纹'};
const issueNames:Record<string,string>={missing:'原图缺失',corrupt:'哈希异常',thumbnailMissing:'缩略图缺失'};
const toText=(e:unknown)=>e instanceof Error?e.message:'操作失败';
type Fault={
  id:number;host:string;last_error:string;status:string;retry_count:number;updated_at:number;next_retry_at:number;
  reason:'denied'|'temporary'|'gone'|'pending';sources:(Source & {floor:number|null})[];sourceCount:number;
};
type FaultGroup={
  platform:string;topicId:string;recordId:number|null;floor:number|null;title:string;author:string;
  recordCount:number;floorCount:number;imageCount:number;deniedCount:number;
  temporaryCount:number;goneCount:number;pendingCount:number;
};
type RepairView={
  group:'media'|'topic'|'record';page:number;topic?:FaultGroup;record?:FaultGroup;mediaId?:number;
};
const statusChoices=[['FAILED','失败'],['PENDING','等待重试'],['GONE','已失效'],['ALL','全部未完成']];
const reasonChoices=[['all','全部缺图'],['denied','源站拒绝'],['temporary','暂时失败'],['gone','已失效'],['pending','待下载']];

function groupLabel(group:FaultGroup){
  return [
    group.deniedCount && `源站拒绝 ${group.deniedCount}`,
    group.temporaryCount && `暂时失败 ${group.temporaryCount}`,
    group.goneCount && `已失效 ${group.goneCount}`,
    group.pendingCount && `待下载 ${group.pendingCount}`,
  ].filter(Boolean).join(' · ');
}

function sourceLabel(source:{floor:number|null;title:string;author:string}){
  return [source.floor!=null && source.floor+' 楼',source.author,source.title].filter(Boolean).join(' · ')||'打开关联记录';
}

function FileRepair({id,done,proof=false}:{id:number;done:()=>void;proof?:boolean}){
  const [file,set]=useState<File|null>(null);
  const [busy,lock]=useState(false);
  const [message,notice]=useState('');
  async function upload(){
    if(!file)return;
    lock(true);
    try{
      await lib('/repair/'+id+'?confirm=true',{method:'POST',body:file});
      notice('已补入图片，请重新核验');set(null);done();
    }catch(err){notice(toText(err))}finally{lock(false)}
  }
  return <div className="lib-stack mini">
    <div className="lib-actions">
    <label className="btn"><UploadCloud size={14}/>手动补图<input type="file" className="visually-hidden" accept="image/*" disabled={busy} onChange={e=>{set(e.target.files?.[0]||null);e.target.value='';notice('')}}/></label>
    {file&&<><span className="lib-meta">{file.name} · {formatBytes(file.size)}</span>
      <button className="btn btn-primary" onClick={upload} disabled={busy}>{busy?'上传中…':'确认补入 #'+id}</button>
      <button className="btn-icon" onClick={()=>set(null)} disabled={busy} aria-label="取消补图"><X size={15}/></button></>}
    </div>
    {file&&<span className="lib-meta">{proof?'已归档项仅接受哈希一致的原件。':'这张图将关联到上方来源，请确认内容对应。'}</span>}
    {message&&<small role="status">{message}</small>}
  </div>
}

export function MediaRepair({platforms,onRecord}:{platforms:string[];onRecord:(id:number)=>void}){
  const [state,choose]=useState('FAILED'),[reason,setReason]=useState('all');
  const [draft,setDraft]=useState(''),[host,setHost]=useState(''),[platform,setPlatform]=useState('');
  const [view,setView]=useState<RepairView>({group:'media',page:0});
  const [history,setHistory]=useState<RepairView[]>([]);
  const [tick,refresh]=useState(0),[error,warn]=useState(''),[msg,note]=useState('');
  const [waiting,wait]=useState(false);
  const [selected,select]=useState<number[]>([]);
  const {page,group,topic,record,mediaId}=view;
  const grouped=group==='topic'||!!topic;
  const params=new URLSearchParams({
    state:grouped?'ALL':state,reason:grouped?reason:'all',host,platform:topic?.platform||platform,group,page:String(page),
  });
  if(topic)params.set('topicId',topic.topicId);
  if(record?.recordId)params.set('recordId',String(record.recordId));
  if(mediaId)params.set('mediaId',String(mediaId));
  const path='/failures?'+params;
  const result=useRead<Page<Fault|FaultGroup>>(path,tick);
  const data=result.data;
  const files=group==='media'?data?.items as Fault[]|undefined:undefined;
  const groups=group!=='media'?data?.items as FaultGroup[]|undefined:undefined;
  const eligible=files?.filter(x=>x.reason!=='denied').map(x=>x.id)||[];
  const reload=()=>refresh(x=>x+1);
  const setPage=(n:number)=>setView(old=>({...old,page:n}));
  const resetPage=()=>{setPage(0);note('');warn('')};
  function mode(next:'topic'|'media'){
    setHistory([]);setView({group:next,page:0});setReason('all');note('');warn('');
  }
  function drill(next:Omit<RepairView,'page'>){
    setHistory([...history,view]);setView({...next,page:0});note('');warn('');
  }
  function back(){
    const prev=history[history.length-1];
    if(prev){setHistory(history.slice(0,-1));setView(prev);note('');warn('')}
  }
  useEffect(()=>{
    const timer=setTimeout(()=>{if(host!==draft.trim()){setHost(draft.trim());setPage(0)}},180);
    return ()=>clearTimeout(timer);
  },[draft,host]);
  useEffect(()=>{select([])},[path,tick]);
  useEffect(()=>{
    if(data&&page>0&&!data.items.length)setPage(Math.max(0,Math.ceil(data.total/data.size)-1));
  },[data,page]);
  async function retry(ids:number[],bulk=false){
    wait(true);note('');warn('');
    try{
      const d=await send<{queued:number;skippedDenied:number}>('/failures/retry',{ids,bulk});
      note(`已重新排队 ${d.queued} 张`+(d.skippedDenied?`，跳过 ${d.skippedDenied} 张源站拒绝的图片`:''));
      reload();
    }catch(e){warn(toText(e))}finally{wait(false)}
  }
  return <section className="lib-stack">
    <div className="lib-actions">
      <button className={'lib-tab'+(!grouped?' is-on':'')} aria-pressed={!grouped} onClick={()=>mode('media')}>按图片</button>
      <button className={'lib-tab'+(grouped?' is-on':'')} aria-pressed={grouped} onClick={()=>mode('topic')}>按主题</button>
      {!topic&&<select className="lib-input" value={platform} aria-label="来源平台" onChange={e=>{setPlatform(e.target.value);resetPage()}}>
        <option value="">所有平台</option>{platforms.map(p=><option key={p} value={p}>{platformDisplayName(p)}</option>)}
      </select>}
      <input className="lib-input" type="search" value={draft} aria-label="过滤缺图地址" placeholder="按域名或地址片段过滤" onChange={e=>setDraft(e.target.value)}/>
      <button className="btn-icon" onClick={reload} aria-label="刷新缺图"><RefreshCw size={16}/></button>
    </div>
    {topic&&<div className="lib-actions">
      <button className="btn" onClick={back}>返回上一级</button>
      <span className="lib-tag">{platformDisplayName(topic.platform)}</span>
      <b style={{overflowWrap:'anywhere'}}>{topic.title||topic.topicId}</b>
      {record&&<span>{record.floor!=null?record.floor+' 楼':record.author||'当前记录'}</span>}
      {mediaId&&<span>图片 #{mediaId}</span>}
      {topic.recordId&&<button className="lib-inline" onClick={()=>onRecord(topic.recordId!)}>打开主题</button>}
    </div>}
    <div className="lib-actions">
      {(grouped?reasonChoices:statusChoices).map(([s,t])=>
        <button key={s} className={'pill-btn '+((grouped?reason:state)===s?'active':'')}
          aria-pressed={(grouped?reason:state)===s} onClick={()=>{if(grouped)setReason(s);else choose(s);resetPage()}}>{t}</button>)}
    </div>
    <div className="lib-row-head">
      <span>共 {data?.total??'…'} {group==='topic'?'个主题':group==='record'?'条来源记录':'张待补图片'}</span>
      {group==='media'&&<div className="lib-actions">
        <button className="btn" disabled={!eligible.length||waiting} onClick={()=>select(selected.length?[]:eligible)}>
          {selected.length?'清空选择':'全选本页可重试项'}
        </button>
        <button className="btn btn-primary" disabled={!selected.length||waiting} onClick={()=>retry(selected,true)}>重试所选 {selected.length}</button>
      </div>}
    </div>
    {group==='topic'&&<p className="lib-meta">同一主题内的图片按地址去重。没有关联记录的图片可切换到「按图片」查看。</p>}
    {files?.some(x=>x.reason==='denied')&&<p className="lib-meta">源站拒绝的图片会跳过批量重试。可直接补入原图，或在来源恢复后单张重试。</p>}
    {msg&&<div className="lib-success" role="status">{msg}</div>}
    {(error||result.error)&&<Notice error={error||result.error}/>}
    {!data&&!result.error&&<Notice/>}
    {data&&!data.items.length&&<Notice>当前筛选下没有待修复图片。</Notice>}
    {!!groups?.length&&<div className="lib-rows">{groups.map(x=><article className="lib-row" key={x.platform+':'+x.topicId+':'+x.recordId}>
      <div className="lib-row-head">
        <div className="lib-actions">
          {group==='topic'&&<span className="lib-tag">{platformDisplayName(x.platform)}</span>}
          <b>{group==='topic'?x.title||x.topicId:sourceLabel(x)}</b>
          {group==='topic'&&!x.recordId&&<span>未收录主题原页</span>}
        </div>
        <span>{x.imageCount} 张待补</span>
      </div>
      <p>{groupLabel(x)}</p>
      <div className="lib-actions">
        <button className="btn" onClick={()=>drill({group:'media',topic:topic||x,record:topic?x:undefined})}>查看缺图</button>
        {group==='topic'&&<button className="btn" onClick={()=>drill({group:'record',topic:x})}>
          {x.floorCount?`涉及 ${x.floorCount} 层 · `:''}{x.recordCount} 条来源记录
        </button>}
        {x.recordId&&<button className="lib-inline" onClick={()=>onRecord(x.recordId!)}>{topic?'打开记录':'打开主题'}<ChevronRight size={13}/></button>}
      </div>
    </article>)}</div>}
    {!!files?.length&&<div className="lib-rows">{files.map(x=><div className="lib-row" key={x.id}>
      <div className="lib-row-head">
        <label><input type="checkbox" disabled={x.reason==='denied'||waiting} checked={selected.includes(x.id)}
          onChange={()=>select(prev=>prev.includes(x.id)?prev.filter(id=>id!==x.id):prev.concat(x.id))}/> <b>{x.host}</b> · #{x.id}
          {x.reason==='denied'&&' · 源站拒绝'}</label>
        <button className="btn" disabled={waiting} onClick={()=>retry([x.id])}><RotateCcw size={13}/>单张重试</button>
      </div>
      <div className="lib-warning">{x.last_error||'等待归档'}</div>
      <p>最近更新 {formatTime(x.updated_at)} · 已重试 {x.retry_count} 次{x.status==='PENDING'&&x.next_retry_at>0?' · 计划重试 '+formatTime(x.next_retry_at):''}</p>
      {x.sources.map(s=><button key={s.recordId} className="lib-path" onClick={()=>onRecord(s.recordId)}>{platformDisplayName(s.platform)} · {sourceLabel(s)} <ChevronRight size={13}/></button>)}
      {topic&&x.sourceCount>x.sources.length&&<button className="lib-inline" onClick={()=>drill({group:'record',topic,mediaId:x.id})}>查看全部 {x.sourceCount} 条来源记录</button>}
      <FileRepair id={x.id} done={reload}/>
    </div>)}</div>}
    {data&&<Pages page={page} total={data.total} size={data.size} change={setPage}/>}
  </section>
}

export function MaintenanceBoard(){
  const [data,set]=useState<Maintenance>();
  const [err,warn]=useState('');
  const [nonce,refresh]=useState(0);
  const [submitting,lock]=useState(false);
  const [confirm,setConfirm]=useState('');
  const job=data?.job;
  const running=job?.state==='running';
  const busy=submitting||running;
  const reload=()=>refresh(v=>v+1);
  useEffect(()=>{
    const ctrl=new AbortController();
    let timer:number|undefined;
    lib<Maintenance>('/maintenance',{signal:ctrl.signal}).then(d=>{
      if(ctrl.signal.aborted)return;
      set(d);warn('');
      if(d.job?.state==='running')timer=window.setTimeout(reload,1500);
    }).catch(e=>{if(!ctrl.signal.aborted)warn(toText(e))});
    return ()=>{clearTimeout(timer);ctrl.abort()};
  },[nonce]);
  async function run(action:Action,name?:string){
    lock(true);warn('');
    try{
      const next=await send<Job>('/jobs',{action,name,confirm:action==='recover'&&confirm===name});
      set(prev=>prev?{...prev,job:next}:prev);
      setConfirm('');reload();
    }catch(e){warn(toText(e))}finally{lock(false)}
  }
  return <div className="lib-stack">
    <div className="lib-actions">
      <button className="btn btn-primary" disabled={busy||!data} onClick={()=>run('backup')}><Archive size={15}/>创建完整备份</button>
      <button className="btn" disabled={busy||!data} onClick={()=>run('inspect')}><ShieldCheck size={15}/>一致性检查</button>
      <button className="btn" disabled={busy||!data} onClick={()=>run('fingerprints')}>建立图片指纹</button>
      <button className="btn-icon" onClick={reload} title="刷新任务"><RefreshCw size={15}/></button>
    </div>
    <p className="lib-meta">备份包含主库、快照、收藏、标签、智能文件夹、配置及已归档图片。相同图片跨备份复用。配置含私密凭据，请限制备份目录访问。索引可重新生成。</p>
    {err&&<Notice error={err}/>}
    {data&&<div className="lib-path-text">备份目录　{data.directory}</div>}
    {job&&<div className={'lib-box '+(job.state==='failed'?'lib-error':'')} role="status">
      <div className="lib-row-head"><strong>{actionTitle[job.action]}</strong><span>{job.phase}</span></div>
      {running&&<>
        <progress style={{width:'100%'}} max={job.total||1} value={job.total?job.done:undefined}/>
        <div className="lib-row-head"><span>{job.total?job.done+' / '+job.total:'处理中…'}</span>
        <button className="btn" onClick={()=>send('/jobs/cancel',{}).then(reload).catch(e=>warn(toText(e)))}>取消任务</button></div>
      </>}
      {job.result?.directory&&<p>已在新目录恢复，现用数据库未变更。恢复目录　{job.result.directory}</p>}
      {job.result?.checked!==undefined&&<p>主库和配置通过校验，核实 {job.result.checked} 份图片。</p>}
      {job.result?.indexed!==undefined&&<p>新增 {job.result.indexed} 个图片指纹，跳过 {job.result.skipped} 个。</p>}
    </div>}
    {data?.scan&&<section className="lib-box">
      <div className="lib-row-head"><strong>最近一致性检查</strong>{formatTime(data.scan.time)}</div>
      <p>主库 {data.scan.archiveOK?'正常':'异常'} · 搜索库 {data.scan.searchOK?'正常':'异常'} · 索引差异 {data.scan.indexMismatch+data.scan.extraIndex} 条</p>
      <p>原图缺失 {data.scan.missing} 张 · 哈希异常 {data.scan.corrupt} 张 · 缩略图缺失 {data.scan.thumbnailMissing} 张</p>
      {data.scan.examples.map(x=><details key={x.id}><summary>#{x.id}　{issueNames[x.reason]} · 补入原件</summary><FileRepair id={x.id} proof done={reload}/></details>)}
    </section>}
    <h3>完整备份 · {data?.sets.length??'…'}</h3>
    {data&&!data.sets.length&&<Notice>尚未创建完整备份。控制中心的定时数据库热备仍独立保留。</Notice>}
    {data?.sets.map(b=>b.error?<Notice key={b.id} error={'无法读取清单 '+b.id}/>:<div key={b.id} className="lib-box">
      <div className="lib-row-head"><strong>{formatTime(b.time)}</strong><span>总量 {formatBytes(b.bytes)} · 新写入 {formatBytes(b.written)}</span></div>
      <p>{b.records.toLocaleString()} 条记录 · {b.snapshots.toLocaleString()} 份快照 · {b.images.toLocaleString()} 个原图文件 · {b.smart_folders} 个智能文件夹</p>
      <div className="lib-actions"><button className="btn" disabled={busy} onClick={()=>run('verify',b.id)}><FileCheck2 size={14}/>校验备份</button>
        <button className="btn" disabled={busy} onClick={()=>setConfirm(confirm===b.id?'':b.id)}>恢复预览</button></div>
      {confirm===b.id&&<div className="lib-confirm">
        <p>将把 {b.id} 复制到独立 restored 目录，核验原件并重建全文索引。需要至少 {formatBytes(b.bytes)} 和额外索引空间。现用数据保持不变，切换步骤见部署说明。</p>
        <button className="btn btn-primary" disabled={busy} onClick={()=>run('recover',b.id)}>确认恢复到新目录</button>
      </div>}
    </div>)}
    {!!data?.restored.length&&<details><summary>已恢复的独立目录（{data.restored.length}）</summary>
      {data.restored.map(id=><p className="lib-path-text" key={id}>{data.directory}/restored/{id}</p>)}</details>}
  </div>
}
