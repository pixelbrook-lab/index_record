import React,{useEffect,useState} from 'react';
import {ChevronLeft,ChevronRight,Clock3} from 'lucide-react';
import {type Page,type Version,useRead} from '../api/library';
import {platformDisplayName} from '../utils/format';
import {Notice,Pages} from './LibraryReader';

type Month={days:{day:number;captures:number;records:number}[];first:number|null;last:number|null};
type Moment=Version & {snapshot:number;time:number};
const dayAt=(t:number)=>new Date(t+28800000).toISOString().slice(0,10);
const two=(n:number)=>String(n).padStart(2,'0');
function startOfMonth(m:string,diff=0){
 const [y,mm]=m.split('-').map(Number);
 return new Date(Date.UTC(y,mm-1+diff,1));
}
export function CaptureCalendar({onRecord,onVersion}:{onRecord:(id:number)=>void;onVersion:(id:number)=>void}){
 const [month,setMonth]=useState(dayAt(Date.now()).slice(0,7));
 const [day,select]=useState('');
 const [page,paginate]=useState(0);
 const [primary,setPrimary]=useState(false);
 const [initial,init]=useState(true);
 const {data,error}=useRead<Month>('/calendar?zone=480&month='+month);
 const timeline=useRead<Page<Moment>>(day?`/timeline?zone=480&day=${day}&primary=${primary}&page=${page}`:null);
 useEffect(()=>{
   if(!data)return;
   if(initial&&data.last){const last=dayAt(data.last);setMonth(last.slice(0,7));select(last);init(false)}
   else if(!day&&data.days.length)select(month+'-'+two(data.days[data.days.length-1].day));
 },[data,initial,day,month]);
 function move(next:string){if(!/^\d{4}-\d\d$/.test(next))return;init(false);setMonth(next);paginate(0);select('')}
 const nDays=new Date(+startOfMonth(month,1)-86400000).getUTCDate();
 const offset=(startOfMonth(month).getUTCDay()+6)%7;
 const peak=Math.max(1,...(data?.days.map(d=>d.captures)||[]));
 return <div className="lib-calendar">
   <section className="lib-box lib-month">
    <div className="lib-row-head"><button className="btn-icon" aria-label="上个月" onClick={()=>move(startOfMonth(month,-1).toISOString().slice(0,7))}><ChevronLeft size={17}/></button>
     <input className="lib-input" type="month" aria-label="选择月份" value={month} onChange={e=>move(e.target.value)}/>
     <button className="btn-icon" aria-label="下个月" onClick={()=>move(startOfMonth(month,1).toISOString().slice(0,7))}><ChevronRight size={17}/></button>
    </div>
    {error?<Notice error={error}/>:<div className="cal-days">
     {'一二三四五六日'.split('').map(x=><span key={x}>{x}</span>)}
     {Array.from({length:offset},(_,i)=><span key={'pad'+i}/>)}
     {Array.from({length:nDays},(_,i)=>{
       const date=month+'-'+two(i+1), d=data?.days.find(k=>k.day===i+1);
       const label=d?`${date}，收录 ${d.captures} 次，涉及 ${d.records} 条内容`:date+' 无收录';
       return <button type="button" key={date} disabled={!d} title={label} aria-label={label} aria-pressed={day===date}
         onClick={()=>{select(date);paginate(0)}} style={d&&day!==date?{background:`color-mix(in srgb,var(--accent) ${Math.round(8+25*Math.sqrt(d.captures/peak))}%,var(--bg-surface))`}:undefined}>{i+1}</button>
     })}
    </div>}
    <div className="lib-meta">北京时间 · 本月 {data?.days.length??0} 天有收录，颜色越深次数越多。包含批量采集的评论。</div>
    <button className="lib-inline" disabled={!data?.last} onClick={()=>{if(data?.last){const d=dayAt(data.last);move(d.slice(0,7));select(d)}}}>回到最近收录日</button>
   </section>
   <section className="lib-stack">
    <div className="lib-row-head"><strong>{day||month}{day&&timeline.data?'　'+timeline.data.total.toLocaleString()+' 次收录':''}</strong>
     <label><input type="checkbox" checked={primary} onChange={()=>{setPrimary(!primary);paginate(0)}}/> 只看主内容</label></div>
    {!day?<Notice>{data?'该月暂无收录':'正在读取日历…'}</Notice>:!timeline.data||!timeline.data.items.length?<Notice empty={!!timeline.data} error={timeline.error}/>:<>
      <Pages page={page} size={timeline.data.size} total={timeline.data.total} change={paginate}/>
      <div className="lib-rows">{timeline.data.items.map(s=><div className="lib-row" key={s.snapshot}>
        <div className="lib-row-head"><span className="lib-actions"><Clock3 size={14}/>{new Date(s.time+28800000).toISOString().slice(11,19)} · {platformDisplayName(s.platform)}</span>
          <button className="lib-inline" onClick={()=>onVersion(s.id)}>看当时的正文</button></div>
        <button className="lib-inline" onClick={()=>s.recordId?onRecord(s.recordId):onVersion(s.id)}><strong>{s.title||s.preview||'查看归档'}</strong></button>
        {s.title&&s.preview&&<p>{s.preview}</p>}
      </div>)}</div>
      <Pages page={page} size={timeline.data.size} total={timeline.data.total} change={paginate}/>
    </>}
   </section>
 </div>
}
