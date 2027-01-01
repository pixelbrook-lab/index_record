import { useState } from 'react';
import { ChevronLeft, ChevronRight, RefreshCw } from 'lucide-react';
import { useRead } from '../api/library';
import { platformDisplayName } from '../utils/format';
import { Notice } from './LibraryReader';
import { OpenSource, type SourceRef, type OpenRecord } from './ResearchTopics';

type Metrics = { captures: number; records: number; activeOpens: number; activeDays: number; topics: number };
type Highlight = SourceRef & { days: number; opens: number; topicId: string };
type Review = {
  year: number;
  totals: Metrics;
  platforms: {platform: string; captures: number; records: number; activeOpens: number}[];
  months: (Metrics & {month: number; highlights: Highlight[]})[];
  revisited: Highlight[];
};
const metrics = [
  ['activeDays', '活跃天数'], ['topics', '主动打开的主题'], ['activeOpens', '主动打开次数'],
  ['captures', '收录次数'], ['records', '去重条目'],
] as const;
const chartMetrics = {activeOpens:'主动打开', captures:'收录次数', records:'去重条目'};

function Highlights({items, onRecord}: {items: Highlight[]; onRecord: OpenRecord}) {
  return <div className="rs-highlights">{items.map(row => <div key={row.platform + ':' + row.topicId}>
    <strong>{row.days} 天 · {row.opens} 次</strong>
    <OpenSource item={row} onRecord={onRecord}/>
  </div>)}</div>;
}

function YearData({stats, onRecord}: {stats: Review; onRecord: OpenRecord}) {
  const [metric, setMetric] = useState<keyof typeof chartMetrics>(stats.totals.activeOpens ? 'activeOpens' : 'captures');
  const [pick, select] = useState<number>();
  const best = stats.months.reduce((a,b) => b[metric] > a[metric] ? b : a);
  const max = Math.max(best[metric],1);
  const current = stats.months[(pick ?? best.month)-1];
  if (!stats.totals.captures && !stats.totals.activeOpens) {
    return <Notice>{stats.year} 年没有可统计的快照或主动打开事件。可切换年份查看此前的记录。</Notice>;
  }
  return <>
    <div className="rs-metrics">{metrics.map(([key,label]) =>
      <div className="lib-box" key={key}><b>{stats.totals[key].toLocaleString()}</b><span>{label}</span></div>)}</div>
    <section className="lib-box rs-trends">
      <div className="lib-row-head"><h3>每月变化</h3>
        <div className="lib-actions" role="group" aria-label="统计项目">
          {Object.entries(chartMetrics).map(([id,label]) => <button key={id}
            className={'pill-btn' + (metric===id ? ' active':'')} aria-pressed={metric===id}
            onClick={() => { setMetric(id as keyof typeof chartMetrics); select(undefined); }}>
            {label}
          </button>)}
        </div>
      </div>
      <div className="rs-bars" role="group" aria-label="选择月份">
        {stats.months.map(m => {
          const label = m.month + ' 月 · ' + chartMetrics[metric] + ' ' + m[metric].toLocaleString();
          return <button key={m.month} type="button" aria-pressed={current.month===m.month}
            aria-label={label} title={label} onClick={() => select(m.month)}>
            <span style={{height: (m[metric] ? Math.max(m[metric]/max*94, 4) : 0) + '%'}}/>
            <b>{m.month}月</b>
          </button>;
        })}
      </div>
      <div aria-live="polite" className="rs-month">
        <strong>{current.month} 月</strong>
        <span>活跃 {current.activeDays} 天 · 主动打开 {current.topics} 个主题，共 {current.activeOpens.toLocaleString()} 次</span>
        <span>收录 {current.captures.toLocaleString()} 次 · {current.records.toLocaleString()} 条去重内容</span>
      </div>
      <h4>当月常看的讨论</h4>
      {current.highlights.length ? <Highlights items={current.highlights} onRecord={onRecord}/> :
        <p className="lib-meta">当月还没有可定位到原帖的主动打开记录。</p>}
    </section>
    <section className="lib-box">
      <h3>跨天复访</h3>
      <p className="lib-meta">至少在两个日期主动打开的讨论。按复访天数、打开次数排序，最多显示 12 个。</p>
      {stats.revisited.length ? <Highlights items={stats.revisited} onRecord={onRecord}/> :
        <p className="lib-meta">这一年还没有符合条件的记录。</p>}
    </section>
    <section className="lib-box">
      <h3>平台分布</h3>
      <div className="rs-table"><table>
        <thead><tr><th>平台</th><th>主动打开</th><th>收录次数</th><th>去重条目</th></tr></thead>
        <tbody>{stats.platforms.map(p => <tr key={p.platform}>
          <th scope="row">{platformDisplayName(p.platform)}</th>
          <td>{p.activeOpens.toLocaleString()}</td><td>{p.captures.toLocaleString()}</td><td>{p.records.toLocaleString()}</td>
        </tr>)}</tbody>
      </table></div>
    </section>
  </>;
}

export function AnnualReview({onRecord}: {onRecord: OpenRecord}) {
  const today = new Date(Date.now()+8*60*60*1000);
  const latest = today.getUTCFullYear();
  const [year, choose] = useState(latest - Number(today.getUTCMonth()===0));
  const [rev, refresh] = useState(0);
  const {data, error} = useRead<Review>('/annual?year=' + year, rev);
  return <section className="lib-stack rs-review">
    <header className="lib-row-head">
      <div className="lib-actions">
        <button type="button" className="btn-icon" aria-label="上一年" onClick={() => choose(year-1)} disabled={year<=1970}><ChevronLeft size={17}/></button>
        <select aria-label="选择回顾年份" className="lib-input" value={year} onChange={e => choose(Number(e.target.value))}>
          {Array.from({length: latest-1969}, (_,i) => <option key={i} value={latest-i}>{latest-i} 年</option>)}
        </select>
        <button type="button" className="btn-icon" aria-label="下一年" onClick={() => choose(year+1)} disabled={year>=latest}><ChevronRight size={17}/></button>
      </div>
      <button className="lib-inline" onClick={() => refresh(n => n+1)} disabled={!data && !error}><RefreshCw size={14}/>刷新</button>
    </header>
    <p className="lib-meta">主动打开只统计设备上报的访问事件。收录按快照计算，含自动加载的评论。每月与全年分别去重，跨月复访的同一内容在全年只算一条。</p>
    {data ? <YearData key={data.year} stats={data} onRecord={onRecord}/> : <Notice error={error}>正在整理年度记录…</Notice>}
  </section>;
}
