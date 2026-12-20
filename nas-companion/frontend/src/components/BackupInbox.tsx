import { useCallback, useEffect, useState } from 'react';
import { request } from '../api/client';
import { copyTextToClipboard, formatBytes, formatTime } from '../utils/format';

const path = '/api/v1/admin/drops';
const states = {queued:'已接收', processing:'导入中', imported:'已导入', waiting:'待补前序包', failed:'导入失败'};
type Sender = {id:number; name:string; revoked:number|null};
type Receipt = {id:number; name:string; created:number; sha:string; size:number; mode:string; state:keyof typeof states; detail:string};
type InboxData = {senders:Sender[]; receipts:Receipt[]; totalBytes:number};

export function BackupInbox() {
  const [data,setData] = useState<InboxData>();
  const [name,setName] = useState('');
  const [issued,setIssued] = useState<{id:number;token:string}>();
  const [busy,setBusy] = useState(false);
  const [notice,setNotice] = useState('');
  const refresh = useCallback(async () => {
    try { setData(await request<InboxData>(path)); }
    catch { setNotice('无法读取备份收件箱，请确认已登录管理员账号。'); }
  },[]);
  useEffect(()=>{void refresh();},[refresh]);
  useEffect(()=>{
    if (!data?.receipts.some(r=>r.state==='queued'||r.state==='processing')) return;
    const timer = setTimeout(refresh,3500);
    return ()=>clearTimeout(timer);
  },[data,refresh]);

  async function act(endpoint:string, method:string, label?:string) {
    if (busy) return;
    setBusy(true);
    setNotice('');
    try {
      const result = await request<{id:number;token?:string}>(path+endpoint,{
        method,body:label ? JSON.stringify({name:label}) : undefined
      });
      if (result.token) {
        setIssued({id:result.id,token:result.token});
        setName('');
      } else if (method==='DELETE') setIssued(undefined);
      await refresh();
    } catch (e) {setNotice(e instanceof Error ? e.message : '操作失败');}
    finally {setBusy(false);}
  }

  return <div className="card-panel" style={{overflowWrap:'anywhere'}}>
    <div style={{display:'flex',gap:8,alignItems:'center',justifyContent:'space-between',flexWrap:'wrap'}}>
      <h3>备份收件箱</h3>
      <button className="btn" type="button" onClick={()=>void refresh()}>刷新回执</button>
    </div>
    <p style={{fontSize:13, color:'var(--ink-secondary)',lineHeight:1.7}}>
      供独立的「小茵归档助手」使用。投递凭据只允许提交备份和查询本设备的回执。
      每包最多 512 MiB，原始 ZIP 保存在 /data/backup-inbox，需另行备份。记录和快照会自动导入。
    </p>
    <form onSubmit={e=>{e.preventDefault();if(name.trim())void act('/tokens','POST',name.trim());}}
      style={{display:'flex',flexWrap:'wrap',gap:8,margin:'12px 0'}}>
      <input className="input" style={{maxWidth:270}} value={name} required maxLength={64}
        aria-label="投递设备名称" placeholder="投递设备名称" onChange={e=>setName(e.target.value)}/>
      <button className="btn btn-primary" disabled={busy||!name.trim()||!!issued}>签发投递凭据</button>
    </form>
    {issued && <div style={{background:'var(--bg-canvas)',padding:12,borderRadius:12}}>
      <div>把配对信息粘贴到归档助手。关闭后不再显示凭据，请勿转发。</div>
      <code style={{display:'block',margin:'10px 0',userSelect:'all'}}>{JSON.stringify({url:location.origin,token:issued.token})}</code>
      <button className="btn" type="button" onClick={async()=>{
        const ok=await copyTextToClipboard(JSON.stringify({url:location.origin,token:issued.token})).catch(()=>false);
        setNotice(ok?'已复制，请在归档助手中粘贴':'请手动复制上面的配对信息');
      }}>复制配对信息</button>{' '}
      <button className="btn" type="button" onClick={()=>{setIssued(undefined);setNotice('');}}>关闭</button>
    </div>}
    {notice && <p role="status">{notice}</p>}
    {data?.senders.filter(s=>!s.revoked).map(s=><div key={s.id} style={{display:'flex',alignItems:'center',gap:10,margin:'8px 0'}}>
      <span style={{flex:1}}>{s.name} · #{s.id}</span>
      <button className="btn btn-danger" type="button" disabled={busy} onClick={()=>{
        if(window.confirm('吊销此设备的投递凭据？已接收的文件会保留。'))void act('/tokens/'+s.id,'DELETE');
      }}>吊销</button>
    </div>)}
    {data && <details style={{marginTop:12}}>
      <summary>原包共 {formatBytes(data.totalBytes)} · 最近 {data.receipts.length} 份回执</summary>
      {data.receipts.map(r=><div key={r.id} style={{borderTop:'1px solid var(--border-subtle)',padding:'12px 0',fontSize:13}}>
        <strong>{r.name} · {r.mode==='incremental'?'增量':'全量'} · {states[r.state]}</strong>
        <p>{formatTime(r.created)} · {formatBytes(r.size)} · {r.sha.slice(0,12)}　{r.detail}</p>
        <a className="btn" href={path+'/'+r.id+'/file'} download>下载原包</a>{' '}
        {(r.state==='failed'||r.state==='waiting')&&<button className="btn" disabled={busy} onClick={()=>void act('/'+r.id+'/retry','POST')}>重新检查</button>}
      </div>)}
    </details>}
  </div>;
}
