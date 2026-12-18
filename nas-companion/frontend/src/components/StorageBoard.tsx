import React from 'react'
import {Database, HardDrive, RefreshCw, Unlink} from 'lucide-react'
import {lib} from '../api/library'
import {formatBytes, platformDisplayName} from '../utils/format'

type Store = {
  archived: number; uniqueFiles: number; logicalBytes: number; fileBytes: number
  unlinked: number | null; fingerprints: number
  files: {archive: number; search: number; library: number}
  platforms: {platform: string; items: number; bytes: number}[]
  largest: {recordId: number; title: string; platform: string; bytes: number; images: number}[]
  shared: {mediaId: number; sha: string; n: number; bytes: number}[]
}

const css = `
.sb{display:flex;flex-direction:column;gap:10px;min-width:0;color:var(--ink-primary)}
.sb-h{display:flex;align-items:center;gap:8px;flex-wrap:wrap}.sb-h h2{margin:0;font-family:Georgia,"Songti SC","SimSun",serif;font-size:16px;font-weight:600;letter-spacing:.08em}.sb-h .btn{margin-left:auto}
.sb-note{margin:0;padding:8px 10px;border:1px solid var(--border-subtle);border-radius:8px;background:var(--accent-soft);color:var(--ink-secondary);font-size:12px;line-height:1.55}
.sb-grid{display:grid;grid-template-columns:repeat(4,minmax(0,1fr));gap:8px}
.sb-card{min-width:0;padding:8px 10px;border:1px solid var(--border-subtle);border-radius:8px;background:var(--bg-surface)}
.sb-k{display:flex;align-items:center;gap:4px;color:var(--ink-muted);font-size:11px}.sb-v{margin-top:2px;font-size:15px;font-weight:600;font-variant-numeric:tabular-nums}.sb-s{margin-top:2px;color:var(--ink-secondary);font-size:11px}
.sb-t{display:flex;align-items:center;gap:4px;margin:0 0 6px;color:var(--ink-secondary);font-size:12px;font-weight:600}.sb-2{display:grid;grid-template-columns:minmax(0,1.05fr) minmax(0,.95fr);gap:8px}
.sb-row{display:grid;grid-template-columns:4.6em minmax(0,1fr) auto;gap:6px;align-items:center;margin:5px 0;font-size:12px}
.sb-bar{height:6px;overflow:hidden;border-radius:99px;background:var(--bg-hover)}.sb-bar i{display:block;height:100%;border-radius:99px;background:var(--accent)}.sb-gold i{background:var(--gold)}
.sb-hit,.sb-img{color:inherit;cursor:pointer;border:1px solid var(--border-subtle);border-radius:8px;background:var(--bg-surface)}
.sb-hit{display:flex;flex-wrap:wrap;width:100%;gap:4px 8px;align-items:baseline;margin:0 0 4px;padding:6px 8px;text-align:left}.sb-hit:hover,.sb-img:hover{background:var(--bg-hover)}
.sb-hit b{flex:1;min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;font-size:13px;font-weight:600}.sb-m{flex:none;margin-left:auto;color:var(--ink-muted);font-size:11px;font-variant-numeric:tabular-nums}
.sb-imgs{display:grid;grid-template-columns:repeat(auto-fill,minmax(92px,1fr));gap:8px}
.sb-img{display:flex;flex-direction:column;padding:0;overflow:hidden;text-align:left;background:var(--bg-subtle)}
.sb-img img{display:block;width:100%;aspect-ratio:1;object-fit:cover;background:var(--bg-hover)}
.sb-cap{display:flex;justify-content:space-between;gap:4px;padding:4px 6px;color:var(--ink-secondary);font-size:11px}
.sb-err{display:flex;flex-wrap:wrap;gap:8px;align-items:center;color:var(--status-err);font-size:13px}.sb-empty{padding:6px 0;color:var(--ink-muted);font-size:12px}
@media(max-width:720px){.sb-grid{grid-template-columns:repeat(2,minmax(0,1fr))}.sb-2{grid-template-columns:minmax(0,1fr)}}
`

function bar(pct: number, gold = false) {
  const w = Math.max(0, Math.min(100, pct))
  return <span className={gold ? 'sb-bar sb-gold' : 'sb-bar'}><i style={{width: w + '%'}} /></span>
}

export function StorageBoard({onRecord, onSimilar}: {onRecord: (id: number) => void; onSimilar: (id: number) => void}) {
  const [data, setData] = React.useState<Store | null>(null)
  const [err, setErr] = React.useState('')
  const [busy, setBusy] = React.useState(false)
  const ticket = React.useRef(0)
  const load = React.useCallback(() => {
    const id = ++ticket.current
    setBusy(true)
    setErr('')
    lib<Store>('/storage').then(v => {
      if (id === ticket.current) setData(v)
    }).catch((e: unknown) => {
      if (id === ticket.current) setErr(e instanceof Error ? e.message : '读取空间数据失败')
    }).finally(() => {
      if (id === ticket.current) setBusy(false)
    })
  }, [])
  React.useEffect(() => { load() }, [load])
  const parts = data ? [['归档库', data.files.archive], ['检索库', data.files.search], ['资料索引', data.files.library]] as const : []
  const partMax = Math.max(1, ...parts.map(([, n]) => n))
  const platMax = Math.max(1, ...(data?.platforms ?? []).map(p => p.bytes))
  const gap = data ? Math.abs(data.logicalBytes - data.fileBytes) : 0
  return (
    <section className="sb" aria-busy={busy}>
      <style>{css}</style>
      <header className="sb-h">
        <h2>空间分析</h2>
        <span className="pill-btn active">只读</span>
        <button type="button" className="btn" onClick={load} disabled={busy}><RefreshCw size={14} aria-hidden="true" /> {busy ? '刷新中' : '刷新'}</button>
      </header>
      <p className="sb-note">原图按文件哈希去重。跨平台引用会分别计入各平台，差额不能用于估算可清理空间。</p>
      {err ? <div className="sb-err" role="alert"><span>{err}</span><button type="button" className="btn btn-primary" onClick={load} disabled={busy}>重试</button></div> : null}
      {!data && !err ? <div className="sb-empty">{busy ? '正在读取空间数据…' : '尚无数据'}</div> : null}
      {data ? <>
        <div className="sb-grid">
          <article className="sb-card"><div className="sb-k"><HardDrive size={12} aria-hidden="true" />去重后原图</div><div className="sb-v">{formatBytes(data.fileBytes)}</div><div className="sb-s">按内容哈希去重后的用量</div></article>
          <article className="sb-card"><div className="sb-k">引用总量</div><div className="sb-v">{formatBytes(data.logicalBytes)}</div><div className="sb-s">记账差额 {formatBytes(gap)}，不是可清理量</div></article>
          <article className="sb-card"><div className="sb-k">归档与指纹</div><div className="sb-v">{data.archived}</div><div className="sb-s">唯一文件 {data.uniqueFiles} · 指纹 {data.fingerprints}</div></article>
          <article className="sb-card"><div className="sb-k"><Unlink size={12} aria-hidden="true" />未关联</div><div className="sb-v">{data.unlinked === null ? '未统计' : data.unlinked}</div><div className="sb-s">没有条目引用的原图</div></article>
        </div>
        <div className="sb-2">
          <section className="sb-card">
            <h3 className="sb-t"><Database size={12} aria-hidden="true" />数据库分拆</h3>
            {parts.map(([name, n]) => <div className="sb-row" key={name}><span>{name}</span>{bar(n / partMax * 100, true)}<span>{formatBytes(n)}</span></div>)}
          </section>
          <section className="sb-card">
            <h3 className="sb-t">分平台</h3>
            {data.platforms.length === 0 ? <div className="sb-empty">暂无平台数据</div> : data.platforms.map((p, i) => <div className="sb-row" key={i + ':' + p.platform}><span title={p.platform}>{platformDisplayName(p.platform)}</span>{bar(p.bytes / platMax * 100)}<span>{p.items} 条 · {formatBytes(p.bytes)}</span></div>)}
          </section>
        </div>
        <section>
          <h3 className="sb-t">配图占用最多的内容</h3>
          {data.largest.length === 0 ? <div className="sb-empty">暂无</div> : data.largest.map(r => <button type="button" key={r.recordId} className="sb-hit" onClick={() => onRecord(r.recordId)}><b>{r.title || '无标题'}</b><span className="sb-m">{platformDisplayName(r.platform)} · {r.images} 图 · {formatBytes(r.bytes)}</span></button>)}
        </section>
        <section>
          <h3 className="sb-t">引用量 · 同图多处</h3>
          {data.shared.length === 0 ? <div className="sb-empty">没有被多处引用的原图</div> : <div className="sb-imgs">{data.shared.map(m => <button type="button" key={m.mediaId} className="sb-img" onClick={() => onSimilar(m.mediaId)}><img src={'/api/v1/media/' + encodeURIComponent(m.sha) + '?thumb=1'} alt={m.n + ' 处引用'} /><span className="sb-cap"><span>{m.n} 处</span><span>{formatBytes(m.bytes)}</span></span></button>)}</div>}
        </section>
      </> : null}
    </section>
  )
}
