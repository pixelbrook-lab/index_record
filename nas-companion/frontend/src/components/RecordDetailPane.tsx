import React, { useEffect, useRef, useState } from 'react';
import {
  ArrowLeft,
  Check,
  Copy,
  Crosshair,
  ExternalLink,
  History,
  Maximize2,
  MessageSquare,
  Minimize2,
  Plus,
  Star,
  Type,
  X,
} from 'lucide-react';
import { LaterToggle, AnswerStatus } from './ReadingTools';
import { ActivityTools } from './ActivityTools';
import { ArchiveHistory, ArchiveStatus } from './ArchiveHistory';
import type { OpenIntent } from '../api/activity';
import { api, type MediaItem, type RecordDetailResponse, type RecordItem } from '../api/client';
import {
  copyTextToClipboard,
  formatReadingEstimate,
  formatTime,
  platformColorStyle,
  platformDisplayName,
  readReaderFontSize,
  type ReaderFontSize,
  safeExternalHref,
  saveReaderFontSize,
  typeDisplayName,
} from '../utils/format';
import { DiscussionEntry } from './DiscussionReader';
import { supportsDirectory, type OpenDiscussion } from '../api/discussion';
import { SafeHtmlBlock } from './SafeHtmlBlock';
import { PassageTools, type PassageTarget } from './PassageTools';

export interface RecordMutationPatch {
  id: number;
  isStarred?: boolean;
  tags?: string[];
}

interface RecordDetailPaneProps {
  onDiscussion: OpenDiscussion;
  onRead:(r:import('../api/library').Reader)=>void;
  onSimilar:(id:number)=>void;
  recordId: number | null;
  intent?: OpenIntent;
  passage?: PassageTarget;
  highlightTerms?: string[];
  focusReading: boolean;
  onToggleFocusReading: () => void;
  mobileHidden: boolean;
  onMobileBack: () => void;
  onSelectRecordId: (id: number) => void;
  onFilterByAuthor: (authorName: string) => void;
  onFilterByTag: (tag: string) => void;
  onRecordMutated: (patch: RecordMutationPatch) => void;
  onOpenLightbox: (urls: { origUrl: string; ocrText?: string }[], index: number) => void;
}

const FONT_LABELS: Record<ReaderFontSize, string> = {
  sm: '小字',
  md: '标准',
  lg: '大字',
};

function renderHighlightedHeading(text: string, terms?: string[]): React.ReactNode {
  const valid = (terms || []).map((t) => t.trim()).filter((t) => t.length > 0 && t.length <= 64).slice(0, 12);
  if (valid.length === 0 || !text) return text;
  const escaped = valid.map((t) => {
    const safe = t.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
    return /^[a-zA-Z0-9_]+$/.test(t) ? `\\b${safe}\\b` : safe;
  });
  const re = new RegExp(`(${escaped.join('|')})`, 'gi');
  const parts = text.split(re);
  return parts.map((part, idx) =>
    valid.some((t) => t.toLowerCase() === part.toLowerCase()) ? (
      <mark key={idx} className="search-mark">
        {part}
      </mark>
    ) : (
      <React.Fragment key={idx}>{part}</React.Fragment>
    )
  );
}

const CommentTreeNode: React.FC<{
  node: RecordItem;
  onDiscussion: OpenDiscussion;
  depth: number;
  highlightTerms?: string[];
  onFilterByAuthor: (author: string) => void;
  onImageClick: (src: string, media?: MediaItem[]) => void;
}> = ({ node, depth, highlightTerms, onFilterByAuthor, onImageClick, onDiscussion }) => {
  const [collapsed, setCollapsed] = useState(false);
  const children = node.children || [];
  const flattenChildren = depth >= 5;

  return (
    <div className="comment-node">
      <div className="comment-card">
        <div
          style={{
            display: 'flex',
            justifyContent: 'space-between',
            gap: 8,
            fontSize: 12,
            color: 'var(--ink-secondary)',
            marginBottom: 4,
          }}
        >
          <span style={{ display: 'inline-flex', alignItems: 'center', gap: 6 }}>
            {node.authorName ? (
              <button
                type="button"
                className="author-filter-btn"
                title="点击筛选该作者全部归档"
                onClick={() => onFilterByAuthor(node.authorName)}
              >
                {node.authorName}
              </button>
            ) : (
              <strong style={{ color: 'var(--ink-primary)' }}>匿名用户</strong>
            )}
            {depth >= 5 && (
              <span style={{ fontSize: 10.5, color: 'var(--ink-muted)' }}>L{depth + 1}</span>
            )}
          </span>
          <span>{formatTime(node.publishTime || node.captureTime)}</span>
        </div>
        <SafeHtmlBlock
          html={node.safeHtml || ''}
          className="article-body font-sm"
          highlightTerms={highlightTerms}
          onImageClick={(src) => onImageClick(src, node.media)}
        />
        {supportsDirectory(node) && <button className="lib-inline" style={{marginRight:12}}
          onClick={()=>onDiscussion({platform:node.platform,platformId:node.platformId,terms:highlightTerms,article:true})}>查看上下文</button>}
        {children.length > 0 && (
          <button
            type="button"
            className="pill-btn"
            style={{ marginTop: 6 }}
            onClick={() => setCollapsed((c) => !c)}
          >
            {collapsed ? `展开 ${children.length} 条回复` : '收起回复'}
          </button>
        )}
      </div>
      {!collapsed && children.length > 0 && (
        <div className={flattenChildren ? '' : 'comment-children'}>
          {children.map((child) => (
            <CommentTreeNode
              key={child.id}
              node={child}
              onDiscussion={onDiscussion}
              depth={depth + 1}
              highlightTerms={highlightTerms}
              onFilterByAuthor={onFilterByAuthor}
              onImageClick={onImageClick}
            />
          ))}
        </div>
      )}
    </div>
  );
};

export const RecordDetailPane: React.FC<RecordDetailPaneProps> = ({
  onRead,onSimilar,onDiscussion,intent,passage,
  recordId,
  highlightTerms,
  focusReading,
  onToggleFocusReading,
  mobileHidden,
  onMobileBack,
  onSelectRecordId,
  onFilterByAuthor,
  onFilterByTag,
  onRecordMutated,
  onOpenLightbox,
}) => {
  const scrollRef = useRef<HTMLDivElement>(null);
  const bodyRef = useRef<HTMLDivElement>(null);
  const [rendered, markRendered] = useState<number>();
  const firstMarkRef = useRef<HTMLElement | null>(null);
  const [detail, setDetail] = useState<RecordDetailResponse | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState('');
  const [copiedMd, setCopiedMd] = useState(false);
  const [tagInput, setTagInput] = useState('');
  const [tagSaving, setTagSaving] = useState(false);
  const [tagError, setTagError] = useState('');
  const [fontSize, setFontSize] = useState<ReaderFontSize>(() => readReaderFontSize());
  const [markCount, setMarkCount] = useState(0);
  const [brokenMediaIds, setBrokenMediaIds] = useState<Record<number, boolean>>({});
  const [mediaRetryNonce, setMediaRetryNonce] = useState<Record<number, number>>({});
  const [showDiff, setShowDiff] = useState(false);
  const [diffSideBySide, setDiffSideBySide] = useState(false);
  const [fromSnapId, setFromSnapId] = useState<number | null>(null);
  const [toSnapId, setToSnapId] = useState<number | null>(null);
  const [diffData, setDiffData] = useState<{
    added_lines: number;
    removed_lines: number;
    changed: boolean;
    lines: { type: string; old: string; new: string }[];
  } | null>(null);

  useEffect(() => {
    setShowDiff(false);
    markRendered(undefined);
    setDiffData(null);
    setFromSnapId(null);
    setToSnapId(null);
    setBrokenMediaIds({});
    setMediaRetryNonce({});
    setTagError('');
    setTagInput('');
    setMarkCount(0);
    firstMarkRef.current = null;
    if (!recordId) {
      setDetail(null);
      setError('');
      setLoading(false);
      return;
    }
    const ctrl = new AbortController();
    let cancelled = false;
    setLoading(true);
    setError('');
    if (scrollRef.current) {
      scrollRef.current.scrollTop = 0;
    }

    api
      .recordDetail(recordId, ctrl.signal)
      .then((res) => {
        if (cancelled) return;
        setDetail(res);
        if (res.snapshots.length >= 2) {
          setToSnapId(res.snapshots[0].id);
          setFromSnapId(res.snapshots[1].id);
        } else {
          setToSnapId(null);
          setFromSnapId(null);
        }
      })
      .catch((err) => {
        if (cancelled || ctrl.signal.aborted) return;
        setError(err instanceof Error ? err.message : '加载详情失败');
      })
      .finally(() => {
        if (!cancelled) setLoading(false);
      });
    return () => {
      cancelled = true;
      ctrl.abort();
    };
  }, [recordId]);

  useEffect(() => {
    if (!showDiff || !recordId || !fromSnapId || !toSnapId) return;
    if (!detail || detail.record.id !== recordId) return;
    const snapIds = new Set(detail.snapshots.map((s) => s.id));
    if (!snapIds.has(fromSnapId) || !snapIds.has(toSnapId)) return;
    let cancelled = false;
    api
      .recordDiff(recordId, fromSnapId, toSnapId)
      .then((res) => {
        if (!cancelled) setDiffData(res.diff);
      })
      .catch(() => {
        if (!cancelled) setDiffData(null);
      });
    return () => {
      cancelled = true;
    };
  }, [showDiff, recordId, detail, fromSnapId, toSnapId]);

  const cycleFontSize = () => {
    const order: ReaderFontSize[] = ['sm', 'md', 'lg'];
    const next = order[(order.indexOf(fontSize) + 1) % order.length];
    setFontSize(next);
    saveReaderFontSize(next);
  };

  const handleToggleStar = async () => {
    if (!detail) return;
    const next = !detail.record.isStarred;
    try {
      await api.bookmark(detail.record.id, next);
      setDetail({ ...detail, record: { ...detail.record, isStarred: next } });
      onRecordMutated({ id: detail.record.id, isStarred: next });
    } catch {
      // ignore transient error
    }
  };

  const handleAddTag = async (e: React.FormEvent) => {
    e.preventDefault();
    const trimmed = tagInput.trim();
    if (!detail || !trimmed || tagSaving) return;
    const current = detail.record.tags || [];
    if (current.includes(trimmed)) {
      setTagInput('');
      setTagError('');
      return;
    }
    const targetId = detail.record.id;
    const next = Array.from(new Set([...current, trimmed]));
    setTagSaving(true);
    setTagError('');
    try {
      const res = await api.setTags(targetId, next);
      setDetail((prev) =>
        prev && prev.record.id === targetId ? { ...prev, record: { ...prev.record, tags: res.tags } } : prev
      );
      setTagInput('');
      onRecordMutated({ id: targetId, tags: res.tags });
    } catch (err) {
      setTagError(err instanceof Error ? err.message : '添加标签失败，请稍后重试');
    } finally {
      setTagSaving(false);
    }
  };

  const handleRemoveTag = async (tag: string) => {
    if (!detail || tagSaving) return;
    const targetId = detail.record.id;
    const next = (detail.record.tags || []).filter((t) => t !== tag);
    setTagSaving(true);
    setTagError('');
    try {
      const res = await api.setTags(targetId, next);
      setDetail((prev) =>
        prev && prev.record.id === targetId ? { ...prev, record: { ...prev.record, tags: res.tags } } : prev
      );
      onRecordMutated({ id: targetId, tags: res.tags });
    } catch (err) {
      setTagError(err instanceof Error ? err.message : '移除标签失败，请稍后重试');
    } finally {
      setTagSaving(false);
    }
  };

  const handleCopyMarkdown = async () => {
    if (!detail?.record.cleanMarkdown) return;
    const ok = await copyTextToClipboard(detail.record.cleanMarkdown);
    if (ok) {
      setCopiedMd(true);
      setTimeout(() => setCopiedMd(false), 1800);
    }
  };

  const openMediaAt = (src: string, mediaList?: MediaItem[]) => {
    const media = mediaList ?? detail?.record.media ?? [];
    const list = media.map((m) => ({ origUrl: m.orig_url, ocrText: m.ocr_text }));
    const idx = media.findIndex((m) => m.orig_url === src || m.thumb_url === src || m.url === src);
    if (idx >= 0) {
      onOpenLightbox(list, idx);
    } else {
      onOpenLightbox([{ origUrl: src }], 0);
    }
  };

  const jumpToFirstHighlight = () => {
    firstMarkRef.current?.scrollIntoView({ behavior: 'smooth', block: 'center' });
  };

  if (!recordId) {
    return (
      <section className={`detail-pane ${mobileHidden ? 'mobile-hidden' : ''}`} aria-label="详情阅读区">
        <div style={{ margin: 'auto', textAlign: 'center', color: 'var(--ink-muted)', padding: 32 }}>
          <div style={{ fontSize: 16, fontWeight: 600, color: 'var(--ink-secondary)', marginBottom: 6 }}>
            从左侧选择任意归档条目开始阅读
          </div>
          <div style={{ fontSize: 12.5 }}>
            快捷键：J / K 上下翻阅 · S 星标 · F 专注阅读 · Ctrl + K 或 / 秒开四路混合检索
          </div>
        </div>
      </section>
    );
  }

  return (
    <section className={`detail-pane ${mobileHidden ? 'mobile-hidden' : ''}`} aria-label="详情阅读区">
      <div className="detail-topbar">
        <div style={{ display: 'flex', alignItems: 'center', gap: 8, minWidth: 0, flexWrap: 'wrap' }}>
          <button type="button" className="btn-icon mobile-only" onClick={onMobileBack} aria-label="返回列表">
            <ArrowLeft size={18} />
          </button>
          {detail && (
            <span className="platform-pill" style={platformColorStyle(detail.record.platform)}>
              {platformDisplayName(detail.record.platform)} ·{' '}
              {typeDisplayName(detail.record.platform, detail.record.recordType)}
            </span>
          )}
          {detail && <AnswerStatus record={detail.record}/>}
          {markCount > 0 && (
            <button
              type="button"
              className="pill-btn active"
              onClick={jumpToFirstHighlight}
              title="滚动定位至正文首个命中关键词"
            >
              <Crosshair size={12} />
              正文命中 {markCount} 处
            </button>
          )}
          {detail && detail.snapshots.length >= 2 && (
            <button
              type="button"
              className={`pill-btn ${showDiff ? 'active' : ''}`}
              onClick={() => setShowDiff((s) => !s)}
            >
              <History size={13} />
              比较快照 ({detail.snapshots.length})
            </button>
          )}
        </div>

        {detail && (
          <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap' }}>
            <button
              type="button"
              className="pill-btn"
              onClick={cycleFontSize}
              title="切换正文字号（小 / 标准 / 大）"
            >
              <Type size={13} />
              {FONT_LABELS[fontSize]}
            </button>
            <button
              type="button"
              className={`pill-btn ${focusReading ? 'active' : ''}`}
              onClick={onToggleFocusReading}
              title="专注阅读模式（快捷键 F）"
              aria-pressed={focusReading}
            >
              {focusReading ? <Minimize2 size={13} /> : <Maximize2 size={13} />}
              {focusReading ? '退专注' : '专注'}
            </button>
            <button
              type="button"
              className={`pill-btn ${detail.record.isStarred ? 'active' : ''}`}
              onClick={handleToggleStar}
              title="星标收藏（快捷键 S）"
              aria-pressed={detail.record.isStarred}
            >
              <Star size={13} fill={detail.record.isStarred ? 'currentColor' : 'none'} />
              {detail.record.isStarred ? '已星标' : '星标'}
            </button>
            <LaterToggle key={detail.record.id} record={detail.record}/>
            <button type="button" className="pill-btn" onClick={handleCopyMarkdown} title="复制纯净 Markdown">
              {copiedMd ? <Check size={13} /> : <Copy size={13} />}
              {copiedMd ? '已复制' : 'Markdown'}
            </button>
            {safeExternalHref(detail.record.sourceUrl) && (
              <a
                href={safeExternalHref(detail.record.sourceUrl)!}
                target="_blank"
                rel="noopener noreferrer nofollow"
                className="pill-btn"
                style={{ textDecoration: 'none' }}
              >
                <ExternalLink size={13} />
                原帖
              </a>
            )}
          </div>
        )}
      </div>

      <div ref={scrollRef} className="detail-scroll">
        {loading && <div style={{ color: 'var(--ink-muted)' }}>正在加载全文与关联数据…</div>}
        {error && <div style={{ color: 'var(--status-err)' }}>{error}</div>}
        {!loading && detail && detail.record.id === recordId && (
          <article className="article-container">
            <div className="lib-actions lib-detail-actions">
              <ActivityTools key={detail.record.id} record={detail.record} intent={intent}
                open={item => supportsDirectory(detail.record)
                  ? onDiscussion({platform:item.platform,platformId:item.platformId,article:true})
                  : onSelectRecordId(item.id)}/>
              <button className="pill-btn" onClick={()=>onRead({type:'thread',id:detail.record.id,terms:highlightTerms})}>完整讨论与定位</button>
              <ArchiveHistory key={'history-' + detail.record.id} record={detail.record}
                selectRef={platformId => onDiscussion({platform:detail.record.platform,platformId,article:true})}/>
              <button className="pill-btn" onClick={()=>onRead({type:'versions',id:detail.record.id})}>查看文本版本</button>
              <button className="pill-btn" onClick={()=>onRead({type:'export',id:detail.record.id})}>离线摘录</button>
              <ArchiveStatus record={detail.record}/>
            </div>
            {supportsDirectory(detail.record) && <DiscussionEntry record={detail.record} open={onDiscussion} terms={highlightTerms}/>}
            {detail.relatedParent && (
              <button
                type="button"
                className="record-card"
                style={{ marginBottom: 18, background: 'var(--bg-canvas)' }}
                onClick={() => supportsDirectory(detail.record)
                  ? onDiscussion({platform:detail.relatedParent!.platform,platformId:detail.relatedParent!.platformId,
                      terms:highlightTerms,article:true})
                  : onSelectRecordId(detail.relatedParent!.id)}
              >
                <div style={{ fontSize: 11.5, color: 'var(--accent)', fontWeight: 600, marginBottom: 3 }}>
                  所属主题 / 上级内容 →
                </div>
                <div style={{ fontWeight: 650 }}>
                  {detail.relatedParent.title || detail.relatedParent.plainText?.slice(0, 80)}
                </div>
              </button>
            )}

            <h1 className="article-title">
              {renderHighlightedHeading(detail.record.title || '无标题记录', highlightTerms)}
            </h1>
            <div className="article-byline">
              {detail.record.authorName ? (
                <button
                  type="button"
                  className="author-filter-btn"
                  title="点击在左侧列出该作者的全部归档"
                  onClick={() => onFilterByAuthor(detail.record.authorName)}
                >
                  {detail.record.authorName}
                </button>
              ) : (
                <strong style={{ color: 'var(--ink-primary)' }}>作者未知</strong>
              )}
              <span>发布：{formatTime(detail.record.publishTime)}</span>
              <span>捕获：{formatTime(detail.record.captureTime)}</span>
              <span>{formatReadingEstimate(detail.record.charCount ?? detail.record.plainText?.length ?? 0)}</span>
            </div>

            {showDiff && detail.snapshots.length >= 2 && (
              <div className="diff-panel">
                <div
                  style={{
                    display: 'flex',
                    flexWrap: 'wrap',
                    alignItems: 'center',
                    justifyContent: 'space-between',
                    gap: 8,
                    padding: '10px 12px',
                    borderBottom: '1px solid var(--border-subtle)',
                  }}
                >
                  <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
                    <select
                      className="select"
                      style={{ width: 'auto' }}
                      value={fromSnapId ?? ''}
                      onChange={(e) => setFromSnapId(Number(e.target.value))}
                    >
                      {detail.snapshots.map((s) => (
                        <option key={s.id} value={s.id}>
                          旧版 · {formatTime(s.captureTime)} ({s.charCount} 字)
                        </option>
                      ))}
                    </select>
                    <span style={{ color: 'var(--ink-muted)' }}>对比</span>
                    <select
                      className="select"
                      style={{ width: 'auto' }}
                      value={toSnapId ?? ''}
                      onChange={(e) => setToSnapId(Number(e.target.value))}
                    >
                      {detail.snapshots.map((s) => (
                        <option key={s.id} value={s.id}>
                          新版 · {formatTime(s.captureTime)} ({s.charCount} 字)
                        </option>
                      ))}
                    </select>
                  </div>
                  <button type="button" className="pill-btn" onClick={() => setDiffSideBySide((v) => !v)}>
                    {diffSideBySide ? '切为行内对比' : '切为左右对比'}
                  </button>
                </div>
                <div style={{ maxHeight: 320, overflowY: 'auto' }}>
                  {diffData && !diffData.changed && (
                    <div style={{ padding: 14, color: 'var(--ink-muted)' }}>两个版本正文内容完全一致。</div>
                  )}
                  {diffData?.lines.map((line, i) => {
                    if (diffSideBySide) {
                      return (
                        <div
                          key={i}
                          style={{
                            display: 'grid',
                            gridTemplateColumns: '1fr 1fr',
                            borderBottom: '1px solid var(--border-subtle)',
                          }}
                        >
                          <div
                            className={`diff-line ${line.type === 'delete' || line.type === 'replace' ? 'delete' : ''}`}
                          >
                            {line.old}
                          </div>
                          <div
                            className={`diff-line ${line.type === 'insert' || line.type === 'replace' ? 'insert' : ''}`}
                          >
                            {line.new}
                          </div>
                        </div>
                      );
                    }
                    if (line.type === 'replace') {
                      return (
                        <React.Fragment key={i}>
                          {line.old && <div className="diff-line delete">- {line.old}</div>}
                          {line.new && <div className="diff-line insert">+ {line.new}</div>}
                        </React.Fragment>
                      );
                    }
                    return (
                      <div key={i} className={`diff-line ${line.type}`}>
                        {line.type === 'insert' ? `+ ${line.new}` : line.type === 'delete' ? `- ${line.old}` : `  ${line.old}`}
                      </div>
                    );
                  })}
                </div>
              </div>
            )}

            <PassageTools key={detail.record.id} record={detail.record} body={bodyRef}
              scroll={scrollRef} ready={rendered === detail.record.id} target={passage}/>
            <div ref={bodyRef}>
              <SafeHtmlBlock
                html={detail.record.safeHtml || ''}
                className={`article-body font-${fontSize}`}
                highlightTerms={highlightTerms}
                onImageClick={openMediaAt}
                onHighlightsReady={({ firstMark, markCount: count }) => {
                  firstMarkRef.current = firstMark;
                  setMarkCount(count);
                  markRendered(detail.record.id);
                  if (firstMark && count > 0) {
                    setTimeout(() => {
                      if (firstMark.isConnected) firstMark.scrollIntoView({ behavior: 'smooth', block: 'center' });
                    }, 60);
                  }
                }}
              />
            </div>

            {/* Attached media gallery */}
            {detail.record.media && detail.record.media.length > 0 && (
              <div style={{ marginTop: 22 }}>
                <div style={{ fontSize: 12, fontWeight: 600, color: 'var(--ink-muted)', marginBottom: 10 }}>
                  归档配图（{detail.record.media.length} 张 · 全同源代理零追踪）
                </div>
                <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fill, minmax(150px, 1fr))', gap: 10 }}>
                  {detail.record.media.map((m, idx) => (
                    <div
                      key={m.media_id}
                      style={{
                        borderRadius: 'var(--radius-md)',
                        overflow: 'hidden',
                        border: '1px solid var(--border-subtle)',
                        cursor: 'zoom-in',
                        background: 'var(--bg-canvas)',
                      }}
                      onClick={() =>
                        onOpenLightbox(
                          detail.record.media!.map((x) => ({ origUrl: x.orig_url, ocrText: x.ocr_text })),
                          idx
                        )
                      }
                    >
                      {m.status==='DONE'&&<button className="lib-inline lib-pic-match" onClick={e=>{e.stopPropagation();onSimilar(m.media_id)}}>相似图与出处</button>}
                      {brokenMediaIds[m.media_id] ? (
                        <div
                          style={{
                            height: 140,
                            display: 'flex',
                            flexDirection: 'column',
                            alignItems: 'center',
                            justifyContent: 'center',
                            gap: 8,
                            padding: 12,
                            textAlign: 'center',
                            fontSize: 11.5,
                            color: 'var(--ink-muted)',
                          }}
                          onClick={(e) => e.stopPropagation()}
                        >
                          <span>配图暂未拉取成功</span>
                          <div style={{ display: 'flex', gap: 6, flexWrap: 'wrap', justifyContent: 'center' }}>
                            <button
                              type="button"
                              className="pill-btn"
                              style={{ padding: '2px 8px', fontSize: 11 }}
                              onClick={() => {
                                setBrokenMediaIds((prev) => ({ ...prev, [m.media_id]: false }));
                                setMediaRetryNonce((prev) => ({ ...prev, [m.media_id]: (prev[m.media_id] || 0) + 1 }));
                              }}
                            >
                              直连重拉
                            </button>
                            {safeExternalHref(m.url) && (
                              <a
                                href={safeExternalHref(m.url)!}
                                target="_blank"
                                rel="noopener noreferrer nofollow"
                                className="pill-btn"
                                style={{ padding: '2px 8px', fontSize: 11, textDecoration: 'none' }}
                              >
                                原图源
                              </a>
                            )}
                          </div>
                        </div>
                      ) : (
                        <img
                          src={
                            mediaRetryNonce[m.media_id]
                              ? `/api/v1/media/proxy?url=${encodeURIComponent(m.url)}&thumb=1&force_retry=1&r=${mediaRetryNonce[m.media_id]}`
                              : m.thumb_url
                          }
                          alt=""
                          loading="lazy"
                          decoding="async"
                          onError={() => setBrokenMediaIds((prev) => ({ ...prev, [m.media_id]: true }))}
                          style={{ width: '100%', height: 140, objectFit: 'cover', display: 'block' }}
                        />
                      )}
                      {m.ocr_text && (
                        <div
                          style={{
                            padding: '5px 8px',
                            fontSize: 11,
                            color: 'var(--ink-secondary)',
                            whiteSpace: 'nowrap',
                            overflow: 'hidden',
                            textOverflow: 'ellipsis',
                          }}
                        >
                          OCR: {m.ocr_text}
                        </div>
                      )}
                    </div>
                  ))}
                </div>
              </div>
            )}

            {/* Personal Private Tags */}
            <div style={{ marginTop: 26, display: 'flex', flexDirection: 'column', gap: 8 }}>
              <div style={{ display: 'flex', flexWrap: 'wrap', alignItems: 'center', gap: 8 }}>
                {(detail.record.tags || []).map((tag) => (
                  <span key={tag} className="pill-btn active">
                    <button
                      type="button"
                      onClick={() => onFilterByTag(tag)}
                      title={`按标签 #${tag} 筛选`}
                      style={{ border: 'none', background: 'none', padding: 0, cursor: 'pointer', color: 'inherit', fontWeight: 'inherit' }}
                    >
                      #{tag}
                    </button>
                    <button
                      type="button"
                      disabled={tagSaving}
                      onClick={() => handleRemoveTag(tag)}
                      aria-label={`移除标签 ${tag}`}
                      style={{
                        border: 'none',
                        background: 'none',
                        padding: 0,
                        cursor: tagSaving ? 'not-allowed' : 'pointer',
                        display: 'inline-flex',
                      }}
                    >
                      <X size={12} />
                    </button>
                  </span>
                ))}
                <form onSubmit={handleAddTag} style={{ display: 'inline-flex', gap: 6 }}>
                  <input
                    className="input"
                    style={{ width: 130, padding: '4px 9px', fontSize: 12 }}
                    placeholder="添加私密标签…"
                    value={tagInput}
                    disabled={tagSaving}
                    onChange={(e) => setTagInput(e.target.value)}
                  />
                  <button type="submit" className="pill-btn" disabled={tagSaving || !tagInput.trim()}>
                    <Plus size={12} />
                    {tagSaving ? '保存中…' : '贴标'}
                  </button>
                </form>
              </div>
              {tagError && (
                <div
                  role="alert"
                  style={{
                    display: 'inline-flex',
                    alignItems: 'center',
                    justifyContent: 'space-between',
                    gap: 8,
                    padding: '6px 10px',
                    borderRadius: 'var(--radius-sm)',
                    background: 'var(--status-err-soft)',
                    color: 'var(--status-err)',
                    fontSize: 12,
                  }}
                >
                  <span>{tagError}</span>
                  <button
                    type="button"
                    className="btn-icon"
                    style={{ width: 20, height: 20, color: 'inherit' }}
                    aria-label="关闭标签错误提示"
                    onClick={() => setTagError('')}
                  >
                    <X size={12} />
                  </button>
                </div>
              )}
            </div>

            {detail.commentsCount > 0 && (
              <div className="comments-section">
                <h2 style={{ fontSize: 15, margin: '0 0 12px', display: 'flex', alignItems: 'center', gap: 7 }}>
                  <MessageSquare size={16} />
                  回复预览（已加载 {detail.commentsCount}）
                </h2>
                {detail.commentTree.map((node) => (
                  <CommentTreeNode
                    key={node.id}
                    node={node}
                    onDiscussion={onDiscussion}
                    depth={0}
                    highlightTerms={highlightTerms}
                    onFilterByAuthor={onFilterByAuthor}
                    onImageClick={openMediaAt}
                  />
                ))}
              </div>
            )}
          </article>
        )}
      </div>
    </section>
  );
};
