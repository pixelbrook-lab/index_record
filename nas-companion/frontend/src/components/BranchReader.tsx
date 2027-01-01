import React, { useEffect, useRef, useState } from 'react';
import { Bell, BellRing, ChevronLeft, GitFork, RefreshCw, X } from 'lucide-react';
import { type ArchiveScope, type TopicChange, putActivity, stateText } from '../api/activity';
import { type Page, useRead } from '../api/library';
import { formatTime, platformDisplayName } from '../utils/format';
import { Notice, Pages } from './LibraryReader';
import '../styles/branch-reader.css';

type Target = Pick<TopicChange, 'platform' | 'platformId'>;
type Jump = Target & { id: number };
type Open = (entry: Jump) => void;
type Preview = Pick<TopicChange, 'author' | 'title' | 'excerpt' | 'visibility' | 'floor'>;
interface Followed extends Target, Partial<Preview> {
  stored: boolean;
  id?: number;
  followedAt: number;
  newCount?: number;
  lateCount?: number;
}
interface Entry extends Preview, Jump {
  captureTime: number;
  relation: 'member' | 'quote' | 'reply';
  kind: 'stored' | 'new' | 'late';
  images: boolean;
  links: boolean;
  owner: boolean;
  versions: boolean;
}
interface View extends Page<Entry>, ArchiveScope, Target {
  followed: boolean;
  followedAt: number;
  ownerKnown: boolean;
  anchor: Preview & { id: number };
  summary: {
    count: number; new: number; late: number; images: number; links: number;
    author: number; long: number; versions: number; anchorVersions: boolean;
  };
}
type Seed = { target: Target; topic: boolean; updates?: boolean };
const day = 86_400_000;
const platforms = new Set(['stage1st', 'nga', 'tieba', 'zhihu', 'twitter', 'bilibili']);

export function BranchButton({ record, topicId, guard, open }: {
  record?: Target; topicId?: string; guard: ArchiveScope; open: Open;
}) {
  const [active, show] = useState(false);
  if (record && !platforms.has(record.platform)) return null;
  const label = record ? '分支与精简阅读' : '关注的分支';
  return <>
    <button type="button" className="pill-btn" onClick={() => show(true)} aria-haspopup="dialog">
      <GitFork size={14}/>{label}
    </button>
    {active && <BranchDialog key={guard.archiveId + ':' + record?.platformId} guard={guard}
      initial={record && {target: record, topic: topicId === record.platformId}}
      close={() => show(false)} open={open}/>}
  </>;
}

function BranchDialog({ initial, guard, open, close }: {
  initial?: Seed; guard: ArchiveScope; open: Open; close: () => void;
}) {
  const modal = useRef<HTMLDialogElement>(null);
  const [seed, select] = useState(initial);
  const [shelfPage, setShelfPage] = useState(0);
  const [revision, refresh] = useState(0);
  const [pending, setPending] = useState(false);
  const [warning, warn] = useState('');
  const back = seed && !initial ? () => { select(undefined); warn(''); } : undefined;
  const body = useRef<HTMLDivElement>(null);
  const shelf = useRead<ArchiveScope & Page<Followed>>(
    seed ? null : '/branches?page=' + shelfPage + '&size=24', revision, guard);
  useEffect(() => {
    const node = modal.current!;
    node.showModal();
    return () => node.close();
  }, []);
  useEffect(() => {
    if (body.current) body.current.scrollTop = 0;
  }, [seed, shelfPage]);
  useEffect(() => {
    if (shelfPage && shelf.data && !shelf.data.items.length) {
      setShelfPage(Math.max(0, Math.ceil(shelf.data.total / shelf.data.size) - 1));
    }
  }, [shelfPage, shelf.data]);

  function jump(row: Jump) {
    close();
    open({ id: row.id, platform: row.platform, platformId: row.platformId });
  }
  async function toggle(target: Target, at: number) {
    if (pending) return;
    setPending(true);
    warn('');
    try {
      const result = await putActivity<ArchiveScope & {followed: boolean}>('/branches', {
        platform: target.platform, platformId: target.platformId, expectedFollowedAt: at, followed: !at,
      }, guard);
      if (result.archiveId !== guard.archiveId || result.followed !== !at) throw new Error('关注状态未核实，请刷新');
      refresh(v => v + 1);
      return true;
    } catch (e) {
      warn(e instanceof Error ? e.message : '保存失败，请刷新后重试');
      return false;
    } finally {
      setPending(false);
    }
  }
  const title = seed ? '分支与精简阅读' : '关注的分支';
  return <dialog ref={modal} className="lib-dialog activity-dialog branch-dialog" aria-label={title}
    onCancel={e => { e.preventDefault(); (back || close)(); }}>
    <div className="lib-dialog-top">
      {back && <button type="button" className="btn-icon" onClick={back} aria-label="返回关注的分支"><ChevronLeft size={18}/></button>}
      <strong>{title}</strong>
      <button type="button" className="btn-icon" onClick={() => { warn(''); refresh(n => n + 1); }}
        disabled={pending} aria-label="刷新分支"><RefreshCw size={16}/></button>
      <button type="button" className="btn-icon" onClick={close} aria-label="关闭分支"><X size={19}/></button>
    </div>
    <div className="lib-dialog-body" ref={body}>
      {warning && <Notice error={warning}/>}
      {seed ? <BranchPage guard={guard} seed={seed} open={jump} toggle={toggle} pending={pending}
        revision={revision} showAnchor={!initial}/>
        : !shelf.data ? <Notice error={shelf.error}/>
        : <><p className="lib-meta">只追踪起始楼层或评论的后续引用和回复。打开某一条不会把相邻楼层标成已读。</p>
          {!shelf.data.items.length && <Notice>在一条记录的「分支与精简阅读」里点「关注这条分支」即可加入。</Notice>}
          <div className="lib-rows">{shelf.data.items.map(item => (
            <article className="lib-row" key={item.platform + ':' + item.platformId}>
              <div className="lib-row-head">
                <b>{platformDisplayName(item.platform)} · {item.floor ? '#' + item.floor + ' · ' : ''}{item.author || '匿名'}</b>
                <span className="lib-meta">{formatTime(item.followedAt)} 关注</span>
              </div>
              <button type="button" className="activity-title" disabled={!item.stored || pending} onClick={() => {
                warn('');
                select({target:item, topic:false, updates: !!(item.newCount || item.lateCount)});
              }}>{item.excerpt || item.title || (item.stored ? item.platformId : '起始内容暂时不可用')}</button>
              <div className="lib-actions">
                {!!item.newCount && <span className="lib-tag">{item.newCount} 条新增</span>}
                {!!item.lateCount && <span className="lib-tag">{item.lateCount} 条补录</span>}
                <button type="button" className="lib-inline" disabled={pending}
                  onClick={() => toggle(item, item.followedAt)}>取消分支关注</button>
              </div>
            </article>
          ))}</div>
          <Pages page={shelfPage} size={shelf.data.size} total={shelf.data.total} change={setShelfPage}/>
        </>}
    </div>
  </dialog>;
}

function BranchPage({ seed, guard, pending, toggle, open, revision, showAnchor }: {
  seed: Seed; guard: ArchiveScope; pending: boolean; revision: number; showAnchor: boolean;
  open: Open; toggle: (key: Target, at: number) => Promise<boolean | undefined>;
}) {
  const {platform, platformId} = seed.target;
  const [scope, setScope] = useState(seed.topic ? 'topic' : 'branch');
  const [mode, setMode] = useState(seed.updates ? 'updates' : 'all');
  const [filter, setFilter] = useState('all');
  const [start, setStart] = useState(() => Date.now());
  const [days, setDays] = useState(0);
  const [page, setPage] = useState(0);
  const query = new URLSearchParams({
    platform, platformId, scope, mode, filterBy: filter, page: String(page), size: '24',
    since: days ? String(start - day * days) : '0',
  });
  const {data, error} = useRead<View>('/branches/view?' + query, revision, guard);
  const head = useRef<HTMLDivElement>(null);
  useEffect(() => {
    if (page && data && !data.items.length) setPage(Math.max(0, Math.ceil(data.total / data.size) - 1));
  }, [page, data]);
  function reset() { setMode('all'); setFilter('all'); setDays(0); setPage(0); }
  const stats = data?.summary;
  return <>
    <div className="lib-actions branch-options" ref={head}>
      {[['branch','本条分支'], ['topic','整个主题']].map(([key,label]) =>
        <button type="button" key={key} className={'pill-btn' + (scope === key ? ' active' : '')}
          aria-pressed={scope === key} disabled={pending} onClick={() => {
            setScope(key); setMode('all'); setPage(0);
          }}>{label}</button>)}
      <select aria-label="收录时间" disabled={pending} value={days} onChange={e => {
        setStart(Date.now()); setDays(Number(e.target.value)); setPage(0);
      }}>
        <option value="0">全部时间</option><option value="1">24 小时</option>
        <option value="7">近 7 天</option><option value="30">近 30 天</option>
      </select>
      <select aria-label="内容筛选" value={filter} disabled={pending}
        onChange={e => { setFilter(e.target.value); setPage(0); }}>
        <option value="all">全部内容</option><option value="substantial">精简阅读</option>
        <option value="author">只看原作者</option><option value="images">带图</option>
        <option value="links">含链接</option><option value="long">80 字以上</option><option value="versions">多版本</option>
      </select>
      {(data?.followed || mode !== 'all') && <select aria-label="关注进度" disabled={pending} value={mode}
        onChange={e => { setMode(e.target.value); setPage(0); }}>
        <option value="all">全部进度</option><option value="updates">新增和补录</option>
        <option value="new">只看新增</option><option value="late">只看补录</option>
      </select>}
      {(days > 0 || mode !== 'all' || filter !== 'all') &&
        <button type="button" className="lib-inline" onClick={reset}>重置</button>}
    </div>
    {!data && <Notice error={error}/>}
    {data && stats && <>
      <section className="branch-summary">
        <div className="lib-row-head">
          <div className="lib-meta">{platformDisplayName(platform)} · {data.anchor.author || '匿名'}
            {data.anchor.floor != null ? ' · #' + data.anchor.floor : ''}</div>
          <div className="lib-actions">
            {showAnchor && <button type="button" className="lib-inline" onClick={() => open({platform,platformId,id:data.anchor.id})}>
              打开起始内容</button>}
            {scope === 'branch' && <button type="button" className={'pill-btn' + (data.followed ? ' active' : '')}
              aria-pressed={data.followed} disabled={pending} onClick={async () => {
                if (await toggle(data, data.followedAt)) { setMode('all'); setPage(0); }
              }}>
              {data.followed ? <BellRing size={15}/> : <Bell size={15}/>}
              {data.followed ? '取消分支关注' : '关注这条分支'}</button>}
          </div>
        </div>
        <p className="branch-anchor">{data.anchor.excerpt || data.anchor.title || platformId}</p>
        {data.followed && <p className="branch-unread">关注后未读 · {stats.new} 条新增 · {stats.late} 条补录</p>}
        <div className="lib-actions" aria-label="时段内的内容统计">
          <span>时段内 {stats.count} 条</span>
          {data.ownerKnown && <span>原作者 {stats.author}</span>}
          <span>带图 {stats.images}</span><span>含链接 {stats.links}</span>
          <span>80 字以上 {stats.long}</span>
          {!!stats.versions && <span>多版本 {stats.versions}</span>}
        </div>
        {scope === 'branch' && stats.anchorVersions && <p className="lib-meta">起始内容出现过不同的文字版本，可到详情页比较。</p>}
        <details className="lib-meta"><summary>统计说明</summary>
          分支仅包含能沿已收录的回复或引用关系回溯的内容。时间按收录时间计算。关注后首次入库且未主动打开的条目计为新增或补录。多版本也可能来自摘要补全。
          精简阅读保留原作者发言、带图、含链接或不少于 80 字的内容。点「全部内容」即可显示其余条目。
        </details>
      </section>
      {!data.items.length && <Notice>{!data.ownerKnown && filter === 'author' ? '未收录可核实的原作者编号。'
        : '当前条件下没有内容，试试放宽筛选或稍后刷新。'}</Notice>}
      <div className="lib-rows">{data.items.map(item =>
        <button type="button" key={item.id} className="lib-row activity-item" onClick={() => open(item)}>
          <span className="lib-row-head">
            <b>{item.floor != null && '#' + item.floor + ' · '}{item.author || '匿名'}</b>
            <span className="lib-meta">{formatTime(item.captureTime)} 收录</span>
          </span>
          <span className="activity-preview">{item.excerpt || item.title || '图片或附件'}</span>
          <span className="lib-actions">
            {item.kind !== 'stored' && <span className="lib-tag">{item.kind === 'new' ? '新增' : '补录'}</span>}
            {item.relation !== 'member' && <span>{item.relation === 'quote' ? '引用' : '回复'}</span>}
            {item.owner && <span>原作者</span>}{item.images && <span>带图</span>}
            {item.links && <span>含链接</span>}{item.versions && <span>多版本</span>}
            {stateText(item.visibility) && <span className="archive-state">{stateText(item.visibility)}</span>}
          </span>
        </button>)}</div>
      <Pages page={page} total={data.total} size={data.size} change={n => {
        setPage(n); head.current?.scrollIntoView({block:'start'});
      }}/>
    </>}
  </>;
}
