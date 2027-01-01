import {useEffect, useLayoutEffect, useRef, useState, type RefObject} from 'react';
import {createPortal} from 'react-dom';
import {BookmarkPlus, BookOpen, Pencil} from 'lucide-react';
import {archiveHeaders, newOpening, type ArchiveScope} from '../api/activity';
import {lib, useRead, type Page} from '../api/library';
import type {RecordItem} from '../api/client';
import {formatTime, platformDisplayName} from '../utils/format';
import {Notice, Pages} from './LibraryReader';
import {fromSelection, locatePassage, visibleAnchor, type Anchor} from './passageAnchor';
import '../styles/passages.css';

type Passage = Anchor & Pick<RecordItem, 'platform'|'platformId'|'title'|'captureTime'> & {
  slot: string; changedAt: number; note: string; removed: boolean; recordId?: number|null;
};
type List = Page<Passage> & ArchiveScope;
export type PassageTarget = ArchiveScope & {slot:string};
export type JumpToPassage = (id:number, passage?:PassageTarget)=>void;

async function save(guard: ArchiveScope, value: Passage) {
  const {recordId: _id, ...body} = value;
  const {item} = await lib<{item:Passage}>('/passages', {
    method:'PUT', headers:{...archiveHeaders(guard),'Content-Type':'application/json'},
    keepalive: body.slot === 'position', body:JSON.stringify(body),
  });
  if (item.slot !== body.slot || item.removed !== body.removed ||
      (!item.removed && (item.quote !== body.quote || item.note !== body.note))) {
    throw new Error('其他设备已更新这条摘录，请刷新后再试。');
  }
  return item;
}

function Editor({draft, guard, done, close}: {
  draft:Passage; guard:ArchiveScope; done:()=>void; close:()=>void;
}) {
  const dialog = useRef<HTMLDialogElement>(null);
  // A focus refresh can replace the list while the dialog is open. Keep the guard at edit time.
  const [original] = useState(guard);
  const [note, write] = useState(draft.note);
  const [busy, wait] = useState(false);
  const [error, fail] = useState('');
  useEffect(() => { const el = dialog.current!; el.showModal(); return () => el.close(); }, []);
  async function commit(removed = false) {
    if (busy || (removed && !confirm('删除这条摘录和批注？'))) return;
    wait(true); fail('');
    try {
      await save(original, {...draft, note:note.trim(), removed, changedAt:Math.max(Date.now(),draft.changedAt+1)});
      window.dispatchEvent(new Event('reading-updated'));
      done();
    } catch (e) { fail(e instanceof Error ? e.message : '保存失败'); }
    finally { wait(false); }
  }
  return createPortal(<dialog ref={dialog} className="passage-editor" aria-label="编辑摘录"
    onCancel={e=>{e.preventDefault(); if(!busy)close();}}>
    <form className="lib-stack" onSubmit={e=>{e.preventDefault();void commit()}}>
      <strong>{draft.changedAt ? '编辑摘录' : '收藏摘录'}</strong>
      <blockquote>{draft.quote}</blockquote>
      <textarea autoFocus aria-label="批注" className="lib-input" placeholder="写一点批注（可选）"
        rows={4} maxLength={512} value={note} onChange={e=>write(e.target.value)}/>
      {error && <div role="alert">{error}</div>}
      <div className="lib-actions">
        {!!draft.changedAt && <button type="button" className="pill-btn" disabled={busy} onClick={()=>commit(true)}>删除摘录</button>}
        <button type="button" className="pill-btn" disabled={busy} onClick={close}>取消</button>
        <button className="btn btn-primary" disabled={busy}>{busy?'保存中…':'保存摘录'}</button>
      </div>
    </form>
  </dialog>,document.body);
}

function Rows({items, open, edit, shelf=false}: {
  items: Passage[]; open:(item:Passage)=>void; edit:(item:Passage)=>void; shelf?:boolean;
}) {
  return <div className="lib-rows">{items.map(p=>
    <div className="lib-row passage-row" key={p.platform+':'+p.platformId+':'+p.slot}>
      <button className="passage-link" onClick={()=>open(p)} disabled={shelf && !p.recordId}>
        <span className="lib-meta">{platformDisplayName(p.platform)} · {formatTime(p.captureTime)}
          {shelf && !p.recordId && ' · 原文暂未同步'}</span>
        {shelf && <strong>{p.title||'未命名内容'}</strong>}
        <span className="passage-quote">{p.quote}</span>
        {p.note && <span className="passage-note">{p.note}</span>}
      </button>
      <button className="btn-icon" title="编辑摘录" aria-label="编辑摘录" onClick={()=>edit(p)}><Pencil size={15}/></button>
    </div>)}</div>;
}

export function PassageShelf({jump, rev}:{jump:JumpToPassage;rev:number}) {
  const [page, pageTo] = useState(0);
  const [draft, edit] = useState<Passage>();
  const {data,error} = useRead<List>('/passages?page='+page,rev,undefined,true);
  useEffect(()=>{ if (data && page > 0 && data.total <= page * data.size) pageTo(page-1); },[data,page]);
  if (!data) return <Notice error={error}/>;
  return <>
    {!data.total ? <Notice empty>在记录正文中选中文字，点「收藏摘录」，就能在这里回看。</Notice> :
      <Rows shelf items={data.items} edit={edit} open={p=>p.recordId && jump(p.recordId, {
        archiveId:data.archiveId, archiveGeneration:data.archiveGeneration, slot:p.slot,
      })}/>}
    <Pages page={page} size={data.size} total={data.total} change={pageTo}/>
    {draft && <Editor draft={draft} guard={data} done={()=>edit(undefined)} close={()=>edit(undefined)}/>}
  </>;
}

type RootRef = RefObject<HTMLDivElement|null>;
type Props = {record:RecordItem; body:RootRef; scroll:RootRef; ready:boolean; target?:PassageTarget};

export function PassageTools({record, body, scroll, ready, target}:Props) {
  const [revision,reload] = useState(0);
  const [page,pageTo] = useState(0);
  const [expanded,expand] = useState(false);
  const [draft,edit] = useState<Passage>();
  const [selection,select] = useState<Range>();
  const [notice, say] = useState('');
  const [position,remember] = useState<Passage>();
  const userUntil = useRef(0);
  const located = useRef('');
  const clearFlash = useRef<()=>void>(()=>{});
  const {platform, platformId, captureTime} = record;
  const title = Array.from(record.title||'').slice(0,300).join('');
  const path = '/passages?'+new URLSearchParams({platform,platformId,page:String(page),size:'80'});
  const {data,error} = useRead<List>(path,revision,target,true);
  const rows = data?.items.filter(p=>!p.removed && p.slot!=='position') || [];
  useEffect(()=>{
    if (data && page === 0) {
      const p = data.items.find(p=>p.slot==='position' && !p.removed);
      remember(old => p && (!old || p.changedAt > old.changedAt) ? p : old);
    }
  },[data,page]);

  // Selection is scoped to the actual article. Headers, comments and the diff view cannot leak into a note.
  useEffect(()=>{
    function change() {
      const s = window.getSelection();
      const range = s && !s.isCollapsed && s.rangeCount === 1 ? s.getRangeAt(0) : undefined;
      select(range && body.current?.contains(range.commonAncestorContainer) ? range.cloneRange() : undefined);
    }
    document.addEventListener('selectionchange',change);
    return ()=>{ document.removeEventListener('selectionchange',change); clearFlash.current(); };
  },[body]);

  function collect() {
    const anchor = body.current && selection && fromSelection(body.current,selection);
    if (!anchor) return say('请重新选择正文中的文字。');
    if (anchor.quote.length > 1600) return alert('一次最多摘录 1600 字，请缩短选区。');
    select(undefined); window.getSelection()?.removeAllRanges();
    edit({...anchor,platform,platformId,captureTime,title,slot:newOpening().eventId,note:'',changedAt:0,removed:false});
  }

  function reveal(p:Passage) {
    clearFlash.current();
    const range = body.current && locatePassage(body.current,p), pane = scroll.current;
    if (!range || !pane) {
      say('当前正文无法唯一定位，原文可能已变更。请在摘录中核对。');
      expand(true);
      return;
    }
    say(''); userUntil.current = 0;
    const top = range.getClientRects()[0]?.top ?? range.getBoundingClientRect().top;
    pane.scrollTop += top - pane.getBoundingClientRect().top - pane.clientHeight*.25;
    if (typeof Highlight !== 'undefined' && CSS.highlights) {
      CSS.highlights.set('passage-target',new Highlight(range));
      const timer = window.setTimeout(()=>CSS.highlights.delete('passage-target'),3500);
      clearFlash.current = ()=>{ clearTimeout(timer); CSS.highlights.delete('passage-target'); };
    } else {
      const sel = getSelection();
      sel?.removeAllRanges(); sel?.addRange(range);
    }
  }

  useEffect(()=>{
    if (!ready || !data || !target || located.current === target.slot) return;
    const item = rows.find(p=>p.slot===target.slot);
    if (!item && (page+1)*data.size < data.total) { pageTo(page+1); return; }
    located.current = target.slot;
    if (item) reveal(item);
    else say('这条摘录已删除或不再属于当前记录。');
  },[ready,data,target,page]);

  // Scroll events also come from search highlighting and loaded images. Arm only for reader input.
  useLayoutEffect(()=>{
    const pane = scroll.current, root = body.current, guard = data;
    if (!ready || !pane || !root || !guard) return;
    let timeout = 0, last = 0, alive = true;
    function arm() { userUntil.current = Date.now()+1400; }
    function drag(e: PointerEvent) {
      if (e.target === pane && e.clientX >= pane!.getBoundingClientRect().left+pane!.clientWidth) arm();
    }
    function key(e:KeyboardEvent) {
      if (['ArrowDown','ArrowUp','PageDown','PageUp','Home','End',' '].includes(e.key)) arm();
    }
    async function flush() {
      clearTimeout(timeout); timeout=0;
      if (!last || !userUntil.current) return;
      const changedAt=last; last=0;
      const anchor=visibleAnchor(root!,pane!);
      if (!anchor) return;
      try {
        const saved=await save(guard!, {...anchor,platform,platformId,title,captureTime,
          slot:'position',note:'',changedAt,removed:false});
        if (alive) remember(old=>!old || old.changedAt<saved.changedAt ? saved : old);
      } catch { if(alive)say('阅读位置未能保存，请检查资料库连接。'); }
    }
    function moved() {
      if (Date.now()>userUntil.current || !document.getSelection()?.isCollapsed) return;
      clearTimeout(timeout); last=Date.now(); timeout=window.setTimeout(flush,800);
    }
    const controller=new AbortController();
    const options={passive:true,signal:controller.signal};
    pane.addEventListener('wheel',arm,options);
    pane.addEventListener('touchmove',arm,options);
    pane.addEventListener('pointerdown',drag,options);
    pane.addEventListener('scroll',moved,options);
    window.addEventListener('keydown',key,options);
    window.addEventListener('pagehide',flush,options);
    return ()=>{ alive=false; controller.abort(); void flush(); };
  },[ready,body,scroll,data,platform,platformId,captureTime,title]);

  if (error) return <button type="button" className="lib-inline" onClick={()=>reload(x=>x+1)}>读取摘录失败 · 重试</button>;
  if (!data) return null;
  return <section className="passage-tools">
    <div className="lib-actions">
      {position && <button className="pill-btn" onClick={()=>reveal(position)}><BookOpen size={14}/>继续上次阅读</button>}
      <button className={'pill-btn'+(expanded?' active':'')} aria-expanded={expanded} onClick={()=>expand(!expanded)}>
        <BookmarkPlus size={14}/>本篇摘录
      </button>
      <span className="lib-meta" role="status">{notice || '选中正文可摘录、写批注'}</span>
    </div>
    {expanded && <>
      {rows.length ? <Rows items={rows} open={reveal} edit={edit}/> : <Notice empty>本页暂无摘录。</Notice>}
      <Pages page={page} size={data.size} total={data.total} change={pageTo}/>
    </>}
    {selection && !draft && createPortal(
      <button type="button" className="btn btn-primary passage-collect" onPointerDown={e=>e.preventDefault()} onClick={collect}>
        <BookmarkPlus size={16}/>收藏摘录
      </button>, document.body)}
    {draft && <Editor draft={draft} guard={data} close={()=>edit(undefined)}
      done={()=>{edit(undefined);pageTo(0);reload(n=>n+1);say('摘录已更新');}}/>}
  </section>;
}
