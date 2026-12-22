import React, { useEffect, useRef, useState } from 'react';
import { ArrowLeft, ChevronRight, Images, RefreshCw, X } from 'lucide-react';
import type { RecordItem } from '../api/client';
import { stateText, type ArchiveScope, type Visibility } from '../api/activity';
import { useRead, type Page } from '../api/library';
import { platformDisplayName } from '../utils/format';
import { Notice, Pages } from './LibraryReader';

type Picture = { position: number; state: 'stored' | 'missing' | 'unverified' };
type Frame = {
  version: number; status: Visibility; capturedAt: number; lastSeenAt: number;
  observations: number; title: string; preview: string; floor: number | null;
  references: string[]; imageCount: number; storedCount: number;
};
type Timeline<T> = ArchiveScope & Page<T> & {
  status: Visibility; observedAt: number; complete: boolean; lastReadableVersion: number | null;
};
type Version = Frame & { body: string; images: Picture[] };
type Anchor = Pick<RecordItem, 'platform' | 'platformId'>;
type RefOpen = (id: string) => void;
const stamp = (t: number) => t > 0 ? new Date(t).toLocaleString('zh-CN', { hour12:false }) : '时间未知';

export function ArchiveStatus({record}: {record: Pick<RecordItem,'extraMetadata'>}) {
  let label: string;
  try { label = stateText(JSON.parse(record.extraMetadata || '{}')?.archive_visibility); }
  catch { return null; }
  return label ? <span className="archive-state">{label} · 保留已有归档</span> : null;
}

function DisplayImage({ image, pageUrl }: { image: Picture; pageUrl: string }) {
  const [unavailable, failed] = useState(false);
  const name = '第 ' + (image.position + 1) + ' 张图';
  if (image.state !== 'stored' || unavailable) {
    const status = unavailable ? '文件缺失或校验未通过'
      : image.state === 'missing' ? '未存原图' : '无法确认该版本的图片';
    return <div className="archive-no-image">{name} · {status}</div>;
  }
  // Only serve bytes verified against this version, never a live CDN URL or
  // a different image currently occupying the same source URL.
  return <figure className="archive-image">
    <a href={pageUrl} target="_blank" rel="noopener noreferrer" aria-label={'查看该版本原图 · ' + name}>
      <img loading="lazy" decoding="async" src={pageUrl} alt={name} onError={() => failed(true)}/>
    </a>
    <figcaption>{name} · 点图查看原尺寸</figcaption>
  </figure>;
}

function VersionPage({ frame, query, selectRef }: { frame:Version; query:string; selectRef:RefOpen }) {
  const label = stateText(frame.status);
  return <article className="lib-stack archive-version">
    <div>
      <div className="lib-meta">{frame.floor != null ? '原 ' + frame.floor + ' 楼 · ' : ''}{stamp(frame.capturedAt)} 收录</div>
      {frame.title && <h2 className="lib-heading">{frame.title}</h2>}
      {frame.observations > 1 && <span className="lib-meta">相同内容共收录 {frame.observations} 次，上一次在 {stamp(frame.lastSeenAt)}</span>}
    </div>
    {label && <p className="archive-state">{label}。这次只留下状态记录。</p>}
    {!!frame.references.length && <div className="lib-actions"><span className="lib-meta">当时引用</span>
      {frame.references.map((id, i) =>
        <button type="button" className="lib-inline" key={id + i} onClick={() => selectRef(id)}>
          查看引用 {i+1}<ChevronRight size={13}/>
        </button>)}
    </div>}
    {frame.body && <p className="lib-text">{frame.body}</p>}
    {!label && !frame.body && !frame.images.length && <Notice>这一版没有可显示的正文或配图。</Notice>}
    {!!frame.images.length && <div className="lib-stack">
      <strong>当时的配图 · {frame.storedCount} / {frame.imageCount} 已保存</strong>
      {frame.images.map(image => <DisplayImage key={frame.version + ':' + image.position}
        image={image} pageUrl={'/api/v1/library/history/' + frame.version + '/images/' + image.position + '?' + query}/>)}
    </div>}
  </article>;
}

function HistoryDialog({ record, close, selectRef }: { record: Anchor; close:()=>void; selectRef:RefOpen }) {
  const dialog = useRef<HTMLDialogElement>(null);
  const body = useRef<HTMLDivElement>(null);
  const [page, pageTo] = useState(0);
  const [retry, refresh] = useState(0);
  const [selected, select] = useState<number>();
  const query = String(new URLSearchParams({ platform: record.platform, platformId: record.platformId }));
  const list = useRead<Timeline<Frame>>('/history?' + query + '&page=' + page + '&size=20', retry);
  const data = list.data;
  const snapshot = useRead<Timeline<Version>>(selected && data ? '/history/' + selected + '?' + query : null, retry, data);
  const error = list.error || snapshot.error;
  const selectedFrame = snapshot.data?.items[0];
  useEffect(() => {
    const el = dialog.current!;
    el.showModal();
    return () => el.close();
  }, []);
  useEffect(() => {
    if (body.current) body.current.scrollTop = 0;
  }, [page, selected]);
  return <dialog className="lib-dialog activity-dialog" ref={dialog} aria-label="图文版本"
    onCancel={e => {e.preventDefault(); if (selected) select(undefined); else close();}}>
    <div className="lib-dialog-top">
      {selected && <button type="button" className="btn-icon" aria-label="返回版本列表" onClick={() => select(undefined)}>
        <ArrowLeft size={18}/>
      </button>}
      <strong>{platformDisplayName(record.platform)} · {selected ? '查看存档' : '图文版本'}</strong>
      <button type="button" className="btn-icon" onClick={close} aria-label="关闭图文版本"><X size={18}/></button>
    </div>
    <div className="lib-dialog-body" ref={body}>
      {error ? <><Notice error={error}/><button className="lib-inline" onClick={() => refresh(r=>r+1)}>
        <RefreshCw size={15}/>重试</button></>
        : !data || (selected && !selectedFrame) ? <Notice/> : selectedFrame
          ? <VersionPage frame={selectedFrame} query={query} selectRef={id=>{close();selectRef(id);}}/>
          : <>
            {stateText(data.status) && <div className="lib-actions lib-warning">
              <strong>{stateText(data.status)}</strong><span>{stamp(data.observedAt)}</span>
              {data.lastReadableVersion && <button className="lib-inline" onClick={() => select(data.lastReadableVersion!)}>
                查看最近可读版<ChevronRight size={13}/>
              </button>}
            </div>}
            <p className="lib-meta">{data.total} 个图文版本或状态记录。正文、配图、引用或楼号不同时分开保存。</p>
            {!data.complete && <p className="lib-warning">此次仅显示可核对的部分版本，未改动历史快照。</p>}
            <div className="lib-rows">{data.items.map(frame =>
              <button className="lib-row activity-item" key={frame.version} onClick={() => select(frame.version)}>
                <span className="lib-row-head"><b>{stamp(frame.lastSeenAt)}</b>
                  {frame.floor != null && <span>原 {frame.floor} 楼</span>}
                </span>
                {stateText(frame.status)
                  ? <span className="archive-state">{stateText(frame.status)}</span>
                  : <span className="activity-preview">{frame.preview || frame.title || '图片或附件'}</span>}
                <span className="lib-meta">
                  {frame.observations} 次收录
                  {frame.imageCount > 0 && ' · 已存 ' + frame.storedCount + ' / ' + frame.imageCount + ' 张图'}
                  {frame.references.length > 0 && ' · 引用 ' + frame.references.length + ' 条'}
                </span>
              </button>)}
            </div>
            <Pages page={page} total={data.total} size={data.size} change={pageTo}/>
          </>}
    </div>
  </dialog>;
}

export function ArchiveHistory({ record, selectRef }: {record: Anchor; selectRef:RefOpen}) {
  const [show, set] = useState(false);
  return <>
    <button type="button" className="pill-btn" onClick={() => set(true)}>
      <Images size={13}/>图文版本
    </button>
    {show && <HistoryDialog record={record} close={() => set(false)} selectRef={selectRef}/>}
  </>;
}
