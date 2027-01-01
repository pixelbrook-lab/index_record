import React, { useEffect, useState } from 'react';
import { Check, ChevronRight, FolderPlus, Pencil, Pin, PinOff, Plus, Trash2 } from 'lucide-react';
import { archiveHeaders, putActivity, type ArchiveScope } from '../api/activity';
import { lib, useRead, type Page } from '../api/library';
import { formatTime, platformDisplayName } from '../utils/format';
import { Notice, Pages } from './LibraryReader';

export type OpenRecord = (id: number) => void;
export type SourceRef = {
  id: number; platform: string; platformId: string; title: string;
  excerpt: string; author: string; captureTime: number;
};
type Topic = { id: number; name: string; keyword: string; pinned: number; mcpAllowed: boolean };
type Topics = ArchiveScope & { items: Topic[] };
type Entry = SourceRef & { pinned: boolean; matched: boolean };
type EntryList = ArchiveScope & Page<Entry> & { item: Topic };

function updatePin(id: number, ref: Pick<SourceRef, 'platform'|'platformId'>, pinned: boolean, guard: ArchiveScope) {
  return putActivity<{ item: Topic }>('/collections/' + id + '/entries',
    { platform: ref.platform, platformId: ref.platformId, pinned }, guard);
}

export function OpenSource({ item, onRecord }: { item: SourceRef; onRecord: OpenRecord }) {
  return <button type="button" className="lib-path rs-source" onClick={() => onRecord(item.id)}>
    <span className="lib-meta">{platformDisplayName(item.platform)} · {item.author ? item.author + ' · ' : ''}{formatTime(item.captureTime)}</span>
    <strong>{item.title || item.excerpt || item.platformId} <ChevronRight size={13}/></strong>
    {item.title && item.excerpt && <span className="rs-excerpt">{item.excerpt}</span>}
  </button>;
}

// No extra request to list folders on every detail view. Resolve them only after an explicit click.
export function TopicPin({ item, guard }: {
  item: Pick<SourceRef, 'platform'|'platformId'>; guard: ArchiveScope;
}) {
  const [open, setOpen] = useState(false);
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState('');
  const [error, setError] = useState('');
  const [choice, choose] = useState('');
  const [name, setName] = useState('');
  const [revision, refresh] = useState(0);
  const list = useRead<Topics>(open ? '/collections' : null, revision, guard);
  const value = choice || String(list.data?.items[0]?.id || 'new');
  async function save() {
    if (!list.data || busy || (value === 'new' && !name.trim())) return;
    setBusy(true); setError('');
    try {
      let id = Number(value);
      if (value === 'new') {
        const response = await putActivity<{item: Topic}>('/collections', {name: name.trim()}, list.data);
        id = response.item.id;
        choose(String(id)); refresh(n => n + 1);
      }
      const response = await updatePin(id, item, true, list.data);
      setMessage('已固定到「' + response.item.name + '」');
      setOpen(false);
    } catch (e) {
      setError(e instanceof Error ? e.message : '添加失败');
    } finally { setBusy(false); }
  }
  if (!open) return <button type="button" className={'pill-btn rs-action' + (message ? ' active' : '')}
    onClick={() => { setOpen(true); setError(''); choose(''); setName(''); }}>
    {message ? <Check size={14}/> : <FolderPlus size={14}/>}{message || '加入专题'}
  </button>;
  return <span className="lib-actions rs-pin">
    {list.data ? <>
      <select className="lib-input" aria-label="目标专题" value={value} disabled={busy} onChange={e => choose(e.target.value)}>
        {list.data.items.map(t => <option key={t.id} value={t.id}>{t.name}</option>)}
        <option value="new">新建专题</option>
      </select>
      {value === 'new' && <input className="lib-input" aria-label="快速新建专题" placeholder="专题名称" maxLength={48}
        value={name} onChange={e => setName(e.target.value)} disabled={busy}/>}
      <button className="btn btn-primary" type="button" onClick={save}
        disabled={busy || (value === 'new' && !name.trim())}>{busy ? '保存中…' : '固定'}</button>
    </> : !list.error && <span className="lib-meta">读取专题…</span>}
    <button className="lib-inline" type="button" onClick={() => setOpen(false)} disabled={busy}>取消</button>
    {(error || list.error) && <span role="alert" className="lib-error">{error || list.error}</span>}
  </span>;
}

function TopicForm({ current, guard, onSaved, close }: {
  current?: Topic; guard: ArchiveScope; onSaved: (id: number) => void; close: () => void;
}) {
  const [name, rename] = useState(current?.name || '');
  const [keyword, setKeyword] = useState(current?.keyword || '');
  const [allow, setAllow] = useState(!!current?.mcpAllowed);
  const [busy, wait] = useState(false);
  const [error, warn] = useState('');
  async function submit(e: React.FormEvent) {
    e.preventDefault();
    if (busy || !name.trim()) return;
    wait(true); warn('');
    try {
      const {item} = await putActivity<{item: Topic}>('/collections',
        {id: current?.id, name: name.trim(), keyword: keyword.trim(),
          mcpAllowed: current && current.mcpAllowed === allow ? undefined : allow}, guard);
      onSaved(item.id);
    } catch (e) { warn(e instanceof Error ? e.message : '保存失败'); }
    finally { wait(false); }
  }
  return <form className="lib-box rs-editor" onSubmit={submit}>
    <strong>{current ? '编辑专题' : '新建专题'}</strong>
    <label>名称<input className="lib-input" placeholder="专题名称" autoFocus required maxLength={48}
      value={name} onChange={e => rename(e.target.value)}/></label>
    <label>自动收集<input className="lib-input" placeholder="关键词，可不填" maxLength={120}
      value={keyword} onChange={e => setKeyword(e.target.value)}/></label>
    <span className="lib-meta">最多 5 个词，用逗号分隔。标题、正文或资源链接命中任一词即收录。留空时只显示手动固定的条目。</span>
    <label className="rs-permission"><input type="checkbox" checked={allow}
      onChange={e => setAllow(e.target.checked)}/>允许只读 MCP 查询这个专题</label>
    <span className="lib-meta">开启后，已获授权的智能体可按专题读取手动固定和自动收集的条目。此开关不改变普通归档搜索权限。</span>
    {error && <span role="alert" className="lib-error">{error}</span>}
    <div className="lib-actions"><button className="btn btn-primary" disabled={busy || !name.trim()}>保存专题</button>
      <button type="button" className="btn" disabled={busy} onClick={close}>取消</button></div>
  </form>;
}

function TopicContent({ topic, guard, onRecord, edit, onDelete, reload }: {
  topic: Topic; guard: ArchiveScope; onRecord: OpenRecord; edit: () => void;
  onDelete: () => void; reload: () => void;
}) {
  const [query, input] = useState('');
  const [q, search] = useState('');
  const [page, go] = useState(0);
  const [rev, refresh] = useState(0);
  const [busy, wait] = useState(false);
  const [error, warn] = useState('');
  const [confirm, remove] = useState(false);
  const path = '/collections/' + topic.id;
  const result = useRead<EntryList>(path + '?' + new URLSearchParams({page: String(page), q}), rev, guard, true);
  const {data} = result;
  useEffect(() => {
    if (data && page && !data.items.length) go(Math.max(0, Math.ceil(data.total / data.size) - 1));
  }, [data, page]);

  async function change(target?: Entry) {
    if (busy) return;
    wait(true); warn('');
    try {
      if (!target) {
        await lib(path, {method: 'DELETE', headers: archiveHeaders(guard)});
        onDelete();
      } else {
        await updatePin(topic.id, target, !target.pinned, guard);
        reload(); refresh(n => n+1);
      }
    } catch (e) { warn(e instanceof Error ? e.message : '修改失败'); }
    finally { wait(false); }
  }

  return <section className="lib-stack rs-topic">
    <div className="lib-row-head">
      <strong>{topic.name}</strong>
      <div className="lib-actions">
        <button className="lib-inline" disabled={busy} onClick={edit}><Pencil size={14}/>编辑</button>
        <button className="btn-icon" aria-label="移除专题" disabled={busy} onClick={() => remove(true)}><Trash2 size={15}/></button>
      </div>
    </div>
    {confirm && <div className="lib-confirm lib-actions">
      移除「{topic.name}」后，原记录和快照仍会保留。
      <button className="btn" disabled={busy} onClick={() => change()}>确认移除</button>
      <button className="btn" disabled={busy} onClick={() => remove(false)}>取消</button>
    </div>}
    <div className="lib-meta">已固定 {topic.pinned} 条 · {topic.keyword ? '自动收集 ' + topic.keyword : '仅手动固定'} · {topic.mcpAllowed ? '允许 MCP 查专题' : '未允许 MCP 查专题'}</div>
    <form className="lib-actions" onSubmit={e => { e.preventDefault(); go(0); search(query.trim()); }}>
      <input className="lib-input" type="search" maxLength={200} aria-label="从全库查找" placeholder="从全库查找可加入的条目"
        value={query} onChange={e => {input(e.target.value); if (!e.target.value) {go(0); search('');}}}/>
      <button className="btn" disabled={!query.trim()}>查找</button>
      {q && <button type="button" className="lib-inline" onClick={() => {go(0); input(''); search('');}}>返回专题</button>}
    </form>
    {error && <Notice error={error}/>}
    {!data && <Notice error={result.error}/>}
    {data && <>
      <strong className="lib-meta">{q ? '全库搜索 · ' + q : '专题内容'} · {data.total} 条</strong>
      {!data.items.length ? <Notice>{q ? '未找到相关记录' : '暂无条目，可以在上方从全库查找，或设置自动收集关键词。'}</Notice>
        : <div className="lib-rows">{data.items.map(row => <article key={row.id} className="lib-row">
          <OpenSource item={row} onRecord={onRecord}/>
          <div className="lib-row-head">
            <span>{row.matched ? '符合自动收集规则' : row.pinned ? '手动固定' : '尚未加入'}</span>
            <button className={'pill-btn'+(row.pinned ? ' active' : '')} disabled={busy} aria-pressed={row.pinned}
              onClick={() => change(row)}>
              {row.pinned ? <PinOff size={14}/> : <Pin size={14}/>}{row.pinned ? '取消固定' : '固定到专题'}
            </button>
          </div>
        </article>)}</div>}
      <Pages page={page} total={data.total} size={data.size} change={go}/>
    </>}
  </section>;
}

export function ResearchTopics({onRecord}: {onRecord: OpenRecord}) {
  const [revision, refresh] = useState(0);
  const [selected, pick] = useState<number>();
  const [mode, change] = useState<'new'|'edit'|'show'>('show');
  const {data, error} = useRead<Topics>('/collections', revision, undefined, true);
  const reload = () => refresh(n => n+1);
  if (!data) return <Notice error={error}/>;
  const topic = data.items.find(row => row.id === selected) || data.items[0];
  const choose = (id?:number) => { pick(id); change('show'); };
  return <section className="rs-topics">
    <aside className="lib-stack">
      <button type="button" className="btn btn-primary rs-new" onClick={() => change('new')}><Plus size={15}/>新建专题</button>
      <nav aria-label="选择专题">
        {data.items.map(t => <button key={t.id} type="button" className="rs-topic-link"
          aria-pressed={mode!=='new' && topic?.id===t.id} onClick={() => choose(t.id)}>
          <span>{t.name}</span><small>{t.pinned} 条固定</small></button>)}
      </nav>
    </aside>
    {mode!=='show' ? <TopicForm key={mode+':'+topic?.id} current={mode==='edit' ? topic : undefined} guard={data}
      onSaved={id => {choose(id);reload();}} close={() => change('show')}/> :
      topic ? <TopicContent key={data.archiveId+':'+topic.id+':'+topic.keyword} topic={topic} guard={data}
        onRecord={onRecord} edit={() => change('edit')} onDelete={() => {choose(); reload();}} reload={reload}/> :
        <Notice>新建一个专题，把不同平台的帖子、回答和评论放在一起。以后可以直接在详情里添加。</Notice>}
  </section>;
}
