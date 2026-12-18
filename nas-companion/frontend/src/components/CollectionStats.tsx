import React from 'react'
import {RefreshCw} from 'lucide-react'
import {lib} from '../api/library'
import {formatTime, platformDisplayName} from '../utils/format'

type Plat = {platform: string; records: number; primaryCount: number; illustrated: number}
type Hour = {hour: string; n: number}
type TopItem = {platform: string; canonical: string; latest: number; times: number; versions: number; title: string; preview: string; recordId: number | null}
type Stats = {platforms: Plat[]; hours: Hour[]; top: TopItem[]; captures: number; versions: number; links: number; changed: number}

const CSS = `
.cs-wrap{color:var(--ink-primary);font-size:13px;line-height:1.45;min-width:0}
.cs-head,.cs-actions,.cs-ops,.cs-legend{display:flex;gap:8px;align-items:center}
.cs-head{justify-content:space-between;align-items:flex-start;flex-wrap:wrap;margin-bottom:10px}
.cs-title{margin:0;font-size:16px;font-weight:600;letter-spacing:.08em}
.cs-note,.cs-meta{color:var(--ink-muted);font-size:12px}.cs-note,p.cs-meta{margin:4px 0 0}
.cs-metrics{display:grid;grid-template-columns:repeat(4,minmax(0,1fr));gap:8px;margin:10px 0}
.cs-metric,.cs-card{background:var(--bg-surface);border:1px solid var(--border-subtle)}
.cs-metric{padding:8px 10px}.cs-metric b{display:block;font-size:18px;font-variant-numeric:tabular-nums}
.cs-metric span,.cs-card h3{color:var(--ink-secondary);font-size:11px;letter-spacing:.04em}
.cs-card{padding:10px 12px;margin-bottom:10px}.cs-card h3{margin:0 0 8px;font-size:12px;font-weight:600}
.cs-legend{margin:0 0 6px;color:var(--ink-muted);font-size:12px}.cs-sw{display:inline-block;width:8px;height:8px;margin-right:4px}
.cs-pri{background:var(--accent)}.cs-rep{background:var(--gold)}
.cs-plat{display:grid;grid-template-columns:5.5em minmax(0,1fr) auto;gap:8px;align-items:center;margin:6px 0}
.cs-name,.cs-sub{overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.cs-sub{color:var(--ink-secondary);font-size:12px;margin-top:2px}
.cs-track{display:flex;height:7px;background:var(--bg-subtle)}.cs-track b{display:block;height:100%}
.cs-hours{display:flex;align-items:flex-end;gap:2px;height:68px;padding:4px 4px 0;background:var(--accent-soft)}
.cs-hours i{flex:1;min-width:0;background:var(--accent)}
.cs-axis{display:flex;gap:2px;margin-top:3px}.cs-axis em{flex:1;min-width:0;overflow:hidden;text-align:center;font:9px/1.4 inherit;color:var(--ink-muted)}
.cs-item{display:grid;grid-template-columns:minmax(0,1fr) auto;gap:8px;align-items:center;padding:8px 4px;border-top:1px solid var(--border-subtle)}
.cs-item:hover{background:var(--bg-hover)}
.cs-preview{margin:0 4px 8px;max-height:9.5em;overflow:auto;padding:8px;background:var(--bg-subtle);border-left:2px solid var(--accent);color:var(--ink-secondary);white-space:pre-wrap;word-break:break-word;font:12px/1.55 inherit}
.cs-empty,.cs-err{margin:10px 0 0;padding:14px;text-align:center;background:var(--bg-subtle);border:1px solid var(--border-subtle);color:var(--ink-secondary)}
.cs-err{color:var(--status-err);display:flex;gap:8px;justify-content:center;align-items:center;flex-wrap:wrap}
@media(max-width:640px){.cs-metrics{grid-template-columns:1fr 1fr}.cs-plat{grid-template-columns:4.2em minmax(0,1fr)}.cs-plat .cs-meta{grid-column:1/-1}.cs-item{grid-template-columns:1fr}.cs-ops{flex-wrap:wrap}.cs-axis em{font-size:0}.cs-axis em:nth-child(4n){font-size:9px}}
`

export function CollectionStats({onRecord}: {onRecord: (id: number) => void}) {
  const [data, setData] = React.useState<Stats | null>(null)
  const [err, setErr] = React.useState('')
  const [busy, setBusy] = React.useState(true)
  const [open, setOpen] = React.useState<number | null>(null)
  const [tick, setTick] = React.useState(0)
  const seq = React.useRef(0)
  React.useEffect(() => {
    const ac = new AbortController()
    const id = ++seq.current
    setBusy(true); setErr('')
    lib<Stats>('/stats?zone=480', {signal: ac.signal}).then(d => {
      if (id !== seq.current) return
      setData(d); setOpen(null)
    }).catch((e: unknown) => {
      if (id === seq.current && !ac.signal.aborted) setErr(e instanceof Error && e.message ? e.message : '收录统计加载失败')
    }).finally(() => { if (id === seq.current) setBusy(false) })
    return () => ac.abort()
  }, [tick])
  const hours = Array.from({length:24},(_,i)=>({hour:String(i).padStart(2,'0'),n:data?.hours.find(h=>Number(h.hour)===i)?.n || 0}))
  const maxH = Math.max(1, ...hours.map(h => h.n))
  const blank = !!data && !data.captures && !data.versions && !data.changed && !data.links && !data.platforms.length && !data.top.length && !hours.some(h => h.n > 0)
  const reload = () => setTick(n => n + 1)
  return (
    <section className="cs-wrap" aria-busy={busy}>
      <style>{CSS}</style>
      <header className="cs-head">
        <div>
          <h2 className="cs-title">收录统计</h2>
          <p className="cs-note">按快照统计收录频次，含批量采集的评论。</p>
        </div>
        <div className="cs-actions">

          <button type="button" className="btn" onClick={reload} disabled={busy}><RefreshCw size={14} style={{marginRight: 4, verticalAlign: '-2px'}} />{busy ? '刷新中' : '刷新'}</button>
        </div>
      </header>
      {err && <div className="cs-err" role="alert"><span>{err}</span><button type="button" className="btn btn-primary" onClick={reload} disabled={busy}>重试</button></div>}
      {!data && !err && <p className="cs-empty">正在读取收录统计…</p>}
      {data && blank && <p className="cs-empty">暂无收录数据</p>}
      {data && !blank && <>
        <div className="cs-metrics">{([[data.captures, '收录次数'], [data.versions, '文本版本'], [data.changed, '内容有变化'], [data.links, '链接']] as [number, string][]).map(([n, label]) => <div className="cs-metric" key={label}><b>{n}</b><span>{label}</span></div>)}</div>
        <section className="cs-card">
          <h3>平台对比 · 主内容与回复</h3>
          <div className="cs-legend"><span><i className="cs-sw cs-pri" />主内容</span><span><i className="cs-sw cs-rep" />回复</span></div>
          {data.platforms.length === 0 && <p className="cs-meta">暂无平台收录</p>}
          {data.platforms.map(p => {
            const reply = Math.max(0, p.records - p.primaryCount)
            const den = Math.max(p.records, 1)
            const pw = Math.min(100, p.primaryCount / den * 100)
            const rw = Math.min(100 - pw, reply / den * 100)
            return (
              <div className="cs-plat" key={p.platform}>
                <span className="cs-name" title={p.platform}>{platformDisplayName(p.platform)}</span>
                <div className="cs-track" title={`主内容 ${p.primaryCount}，回复 ${reply}，配图 ${p.illustrated}`}><b className="cs-pri" style={{width: `${pw}%`}} /><b className="cs-rep" style={{width: `${rw}%`}} /></div>
                <span className="cs-meta">{p.primaryCount} / {reply} · 配图 {p.illustrated}</span>
              </div>
            )
          })}
        </section>
        <section className="cs-card">
          <h3>24 小时收录</h3>
          <p className="cs-meta">按北京时间汇总，柱高表示收录数量。</p>
          {hours.length === 0 ? <p className="cs-meta">暂无时段收录</p> : <>
            <div className="cs-hours">{hours.map((h, i) => <i key={`${h.hour}-${i}`} title={`${h.hour} 时收录 ${h.n}`} style={{height: h.n ? `${Math.max(2, Math.round(h.n / maxH * 64))}px` : 0}} />)}</div>
            <div className="cs-axis">{hours.map((h, i) => <em key={`${h.hour}-${i}`}>{h.hour}</em>)}</div>
          </>}
        </section>
        <section className="cs-card">
          <h3>反复收录排行</h3>
          {data.top.length === 0 && <p className="cs-meta">暂无反复收录</p>}
          {data.top.map((t, i) => (
            <div key={`${t.platform}:${t.canonical}:${i}`}>
              <div className="cs-item">
                <div style={{minWidth: 0}}>
                  <div className="cs-name">{t.title || t.preview || t.canonical}</div>
                  <div className="cs-sub">{platformDisplayName(t.platform)}{t.title ? ` · ${t.canonical}` : ''} · 收录 {t.times} 次 · 版本 {t.versions} · {formatTime(t.latest)}</div>
                </div>
                <div className="cs-ops">
                  <button type="button" className="btn" onClick={() => setOpen(open === i ? null : i)}>{open === i ? '收起预览' : '预览'}</button>
                  <button type="button" className="btn btn-primary" disabled={t.recordId == null} onClick={() => { if (t.recordId != null) onRecord(t.recordId) }}>查看</button>
                </div>
              </div>
              {open === i && <pre className="cs-preview">{t.preview || '此版本无文本'}</pre>}
            </div>
          ))}
        </section>
      </>}
    </section>
  )
}
