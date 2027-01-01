import React, { useEffect, useRef, useState } from 'react';
import { ArrowRight, Bell, BellRing, EyeOff, RefreshCw, X } from 'lucide-react';
import { useRead, type Page } from '../api/library';
import {
  putActivity, stateText, type ArchiveScope, type FocusResponse, type FocusScope,
  type FocusState, type OpenIntent, type TopicChange, type TopicItem,
} from '../api/activity';
import type { RecordItem } from '../api/client';
import { formatTime, platformDisplayName } from '../utils/format';
import { Notice, Pages } from './LibraryReader';
import { BranchButton } from './BranchReader';
import '../styles/reading-activity.css';

type OpenItem = (entry: Pick<TopicChange, 'id' | 'platform' | 'platformId'>) => void;
const activityUpdated = 'reading-activity-updated';
const usedIntents = new WeakSet<OpenIntent>();

/** Mounting a preview or returning to a parent must not consume an unread item. */
function useVisit(intent: OpenIntent | undefined, target: string, data: FocusResponse | undefined) {
  const anchor = useRef<HTMLSpanElement>(null);
  const [failure, failed] = useState<OpenIntent>();
  const [attempt, retry] = useState(0);
  useEffect(() => {
    if (!data || !intent || usedIntents.has(intent)) return;
    const node = anchor.current;
    const { platform, topicId } = data.item;
    const timer = window.setTimeout(async () => {
      if (document.visibilityState !== 'visible' || !node?.getClientRects().length) return;
      // A dialog can cover a detail that was opened a fraction of a second ago.
      if (document.querySelector('dialog[open]') && !node.closest('dialog[open]')) return;
      if (node.closest('dialog')?.querySelector('dialog[open]')) return;
      usedIntents.add(intent);
      try {
        const visit = { ...intent, platform, platformId: target, topicId, source: 'web' };
        const result = await putActivity<{ accepted: string[] }>('/visits', { visits: [visit] }, data);
        if (!result.accepted.includes(intent.eventId)) throw new Error('尚未确认访问');
        failed(undefined);
        window.dispatchEvent(new Event(activityUpdated));
      } catch {
        usedIntents.delete(intent);
        failed(intent);
      }
    }, 650);
    return () => window.clearTimeout(timer);
  }, [data, target, intent, attempt]);
  return {
    anchor,
    error: !!intent && failure === intent,
    retry() {
      failed(undefined);
      retry((value) => value + 1);
    },
  };
}

function ChangesDialog({ topic, guard, open, close }: {
  topic: TopicItem; guard: ArchiveScope; open: OpenItem; close: () => void;
}) {
  const modal = useRef<HTMLDialogElement>(null);
  const [page, pageTo] = useState(0);
  const [revision, check] = useState(0);
  const query = new URLSearchParams({ platform: topic.platform, topicId: topic.topicId, page: String(page), size: '24' });
  const { data, error } = useRead<Page<TopicChange>>('/changes?' + query, revision, guard);
  const body = useRef<HTMLDivElement>(null);
  useEffect(() => {
    const d = modal.current!;
    d.showModal();
    return () => d.close();
  }, []);
  useEffect(() => {
    if (body.current) body.current.scrollTop = 0;
  }, [page]);
  return <dialog className="lib-dialog activity-dialog" ref={modal} onCancel={close} aria-label="关注后新增">
    <div className="lib-dialog-top">
      <strong>只看新增{data ? ' · ' + data.total : ''}</strong>
      <button className="btn-icon" aria-label="刷新新增内容" onClick={() => { pageTo(0); check(n => n + 1); }}>
        <RefreshCw size={16}/>
      </button>
      <button className="btn-icon" aria-label="关闭新增内容" onClick={close}><X size={19}/></button>
    </div>
    <div className="lib-dialog-body" ref={body}>
      <h2 className="lib-heading">{topic.title || '关注的讨论'}</h2>
      <p className="lib-meta">关注后首次入库、还没单独打开过的内容。较早发布的旧楼标为补录，仅刷新或修改原文不会重复出现。</p>
      {!data && <Notice error={error}/>}
      {data && <>{data.items.length === 0
        ? <Notice>{page ? '本页内容已打开。' : '这里已经看完了。收到新的回复后会在此显示。'}</Notice>
        : <div className="lib-rows">{data.items.map((item) =>
          <button key={item.id} className="lib-row activity-item" onClick={() => { close(); open(item); }}>
            <span className="lib-row-head"><b>{item.floor != null ? '#' + item.floor + ' · ' : ''}{item.author || '匿名用户'}</b>
              <span className="lib-tag">{item.kind === 'late' ? '补录' : '新增'}</span>
            </span>
            <span className="activity-preview">{item.excerpt || item.title || '图片或附件'}</span>
            <span className="lib-meta">{stateText(item.visibility) && stateText(item.visibility) + ' · '}
              {item.publishTime ? formatTime(item.publishTime) + ' 发布 · ' : ''}{formatTime(item.captureTime)} 收录</span>
          </button>)}
        </div>}
        <Pages page={page} total={data.total} size={data.size} change={pageTo}/>
      </>}
    </div>
  </dialog>;
}

function TopicButtons({ item, guard, open, shelf = false }: {
  item: TopicItem; guard: ArchiveScope; open: OpenItem; shelf?: boolean;
}) {
  const [pending, setPending] = useState(false);
  const [error, warn] = useState('');
  const [changes, showChanges] = useState(false);
  const following = item.state === 'followed';
  const muted = item.state === 'muted';
  const unread = item.newCount + item.lateCount;
  async function choose(state: FocusState) {
    if (pending) return;
    setPending(true);
    warn('');
    const { platform, topicId, platformId } = item;
    try {
      const updated = await putActivity<FocusResponse>('/focus', {
        platform, topicId, platformId, state, changedAt: Math.max(item.changedAt + 1, Date.now()),
      }, guard);
      if (updated.item.state !== state) warn('已保留另一台设备上的较新选择');
      window.dispatchEvent(new Event(activityUpdated));
    } catch (e) {
      warn(e instanceof Error ? e.message : '关注状态未保存，请重试');
    } finally {
      setPending(false);
    }
  }
  return <>
    <button type="button" className={'pill-btn' + (following ? ' active' : '')}
      disabled={pending} aria-pressed={following}
      onClick={() => choose(following ? 'default' : 'followed')}
      title={following ? '取消特别关注，保留原文与历史版本' : '特别关注整个主题，后续新收录的回复可单独查看'}>
      {following ? <BellRing size={14}/> : <Bell size={14}/>}{following ? (shelf ? '取消关注' : '已关注') : '特别关注'}
    </button>
    {following && <button type="button" className="lib-inline" onClick={() => showChanges(true)}
      title="只看关注后首次入库、尚未单独打开的回复和补录">
      {shelf ? '只看新增' : '关注后新增'}{unread > 0 ? ' · ' + unread : ''}<ArrowRight size={13}/>
    </button>}
    {shelf && !following && <button className="lib-inline" disabled={pending} onClick={() => choose(muted ? 'default' : 'muted')}>
      <EyeOff size={14}/>{muted ? '恢复推荐' : '不再推荐'}
    </button>}
    {error && <span className="lib-error lib-meta" role="alert">{error}</span>}
    {changes && <ChangesDialog topic={item} guard={guard} close={() => showChanges(false)} open={open}/>}
  </>;
}

function useActivityRefresh() {
  const [revision, setRevision] = useState(0);
  function refresh() { setRevision((n) => n + 1); }
  useEffect(() => {
    window.addEventListener(activityUpdated, refresh);
    return () => window.removeEventListener(activityUpdated, refresh);
  }, []);
  return { revision, refresh };
}

export function ActivityTools({ record, intent, open, topicId }: {
  record: Pick<RecordItem, 'platform' | 'platformId'>; intent?: OpenIntent; open: OpenItem; topicId?: string;
}) {
  const { revision, refresh } = useActivityRefresh();
  const { platform, platformId } = record;
  const params = new URLSearchParams({ platform, platformId });
  if (topicId) params.set('topicId', topicId);
  const { data, error } = useRead<FocusResponse>('/focus?' + params, revision, undefined, true);
  const visit = useVisit(intent, platformId, data);
  return <span ref={visit.anchor} className="activity-actions">
    {data && <TopicButtons item={data.item} guard={data} open={open}/>}
    {data && <BranchButton record={record} topicId={topicId || data.item.topicId} guard={data} open={open}/>}
    {error && <button className="lib-inline" onClick={refresh} title={error}>重试关注状态</button>}
    {visit.error && <button className="lib-inline" onClick={visit.retry}>访问未保存，重试</button>}
  </span>;
}

export function FocusShelf({ view, open }: { view:'followed' | 'repeated'; open: OpenItem }) {
  const [hidden, toggle] = useState(false);
  const [page, pageTo] = useState(0);
  const { revision, refresh } = useActivityRefresh();
  const scope: FocusScope = hidden ? 'muted' : view;
  const { data, error } = useRead<Page<TopicItem> & ArchiveScope>(
    '/focus/list?' + new URLSearchParams({ scope, page: String(page), size: '30' }), revision, undefined, true);
  useEffect(() => {
    if (page > 0 && data && !data.items.length) pageTo(Math.max(0, Math.ceil(data.total / data.size) - 1));
  }, [data, page]);
  useEffect(() => {
    window.addEventListener('focus', refresh);
    return () => window.removeEventListener('focus', refresh);
  }, []);
  const empty = hidden ? '没有忽略的主题。' : view === 'followed'
    ? '在正文或讨论目录点「特别关注」，就能在这里检查后续收录。'
    : '近 30 天还没有达到条件的主题。自动收录和预加载不会计入。';
  return <div className="lib-stack activity-shelf">
    <div className="lib-row-head">
      <span>{hidden ? '已忽略的主题不会自动推荐。' : view === 'followed'
        ? '只看关注后入库且未单独打开的内容。原帖重新收录不会顶上来。'
        : '近 30 天主动打开至少 3 次，分布在至少 2 天。连续访问相隔不足 30 分钟合并，按北京时间统计。'}</span>
      {view === 'followed' && data && <BranchButton guard={data} open={open}/>}
      {view === 'repeated' && <button className="lib-inline" aria-pressed={hidden}
        onClick={() => {toggle(!hidden); pageTo(0);}}>{hidden ? '返回反复看过' : '已忽略'}</button>}
    </div>
    {!data && <Notice error={error}/>}
    {data && (data.items.length ? <div className="lib-rows">{data.items.map(item =>
      <article className="lib-row" key={item.platform + ':' + item.topicId}>
        <div className="lib-row-head">
          <div className="lib-actions"><b>{platformDisplayName(item.platform)}</b>
            {item.sessions > 0 && <span>近 30 天打开 {item.sessions} 次 · {item.days} 天</span>}
            {item.lastOpenedAt > 0 && <span>上次 {formatTime(item.lastOpenedAt)}</span>}
          </div>
          <div className="lib-actions">
            {item.newCount > 0 && <span className="lib-tag">{item.newCount} 条新增</span>}
            {item.lateCount > 0 && <span className="lib-tag">{item.lateCount} 条补录</span>}
          </div>
        </div>
        <button type="button" className="activity-title" disabled={!item.stored || !item.id}
          onClick={() => item.id && open({id:item.id, platform:item.platform, platformId:item.platformId})}>
          {item.title || (item.stored ? '未命名主题' : '等待正文同步')}
          {item.stored && <ArrowRight size={15}/>}
        </button>
        <div className="lib-actions"><TopicButtons item={item} guard={data} open={open} shelf/>
          {stateText(item.visibility) && <span className="lib-meta">{stateText(item.visibility)} · 归档保留</span>}
        </div>
      </article>)}</div> : <Notice>{empty}</Notice>)}
    {data && <Pages page={page} total={data.total} size={data.size} change={pageTo}/>}
    {error && <button className="lib-inline" onClick={refresh}><RefreshCw size={14}/>重试</button>}
  </div>;
}
