import React, { useEffect, useRef, useState } from 'react';
import { Clock, Search, Sparkles, Trash2, X } from 'lucide-react';
import type { PlatformsSummary, SearchSortMode } from '../api/client';
import { formatDateInputValue, platformDisplayName } from '../utils/format';
import { attachDialogLightDismiss } from '../utils/sanitize';
import { warmOnIntent } from '../api/warmup';

export interface ActiveSearchQuery {
  query: string;
  sources: string[];
  platforms: string[];
  startDate: string;
  endDate: string;
  onlyPrimary: boolean;
  onlyWithImages: boolean;
  onlyStarred: boolean;
  author: string;
  sort: SearchSortMode;
}

interface CommandSearchModalProps {
  open: boolean;
  initial: ActiveSearchQuery;
  summary: PlatformsSummary | null;
  searchHistory: string[];
  onRemoveHistory: (term: string) => void;
  onClearHistory: () => void;
  onClose: () => void;
  onSubmit: (q: ActiveSearchQuery) => void;
}

const SOURCE_OPTIONS = [
  { id: 'TEXT_EXACT', label: '精确正文' },
  { id: 'TEXT_SEMANTIC', label: '语义理解' },
  { id: 'OCR_EXACT', label: '图内文字 OCR' },
  { id: 'IMAGE_VISUAL', label: '以文搜图' },
];

const SORT_OPTIONS: { id: SearchSortMode; label: string }[] = [
  { id: 'relevance', label: '相关度优先' },
  { id: 'capture_desc', label: '最新捕获' },
  { id: 'publish_desc', label: '最新发布' },
  { id: 'capture_asc', label: '最早捕获' },
];

export const CommandSearchModal: React.FC<CommandSearchModalProps> = ({
  open,
  initial,
  summary,
  searchHistory,
  onRemoveHistory,
  onClearHistory,
  onClose,
  onSubmit,
}) => {
  const dialogRef = useRef<HTMLDialogElement>(null);
  const inputRef = useRef<HTMLInputElement>(null);
  const [draft, setDraft] = useState<ActiveSearchQuery>(initial);

  useEffect(() => {
    setDraft(initial);
  }, [initial, open]);

  useEffect(() => {
    const dialog = dialogRef.current;
    if (!dialog) return;
    if (open && !dialog.open) {
      dialog.showModal();
      setTimeout(() => inputRef.current?.focus(), 20);
    } else if (!open && dialog.open) {
      dialog.close();
    }
  }, [open]);

  useEffect(() => {
    const dialog = dialogRef.current;
    if (!dialog) return;
    const handleClose = () => onClose();
    dialog.addEventListener('close', handleClose);
    const cleanupLight = attachDialogLightDismiss(dialog, onClose);
    return () => {
      dialog.removeEventListener('close', handleClose);
      cleanupLight();
    };
  }, [onClose]);

  const toggleSource = (id: string) => {
    setDraft((prev) => {
      const exists = prev.sources.includes(id);
      const next = exists ? prev.sources.filter((s) => s !== id) : [...prev.sources, id];
      return { ...prev, sources: next.length ? next : prev.sources };
    });
  };

  const togglePlatform = (p: string) => {
    setDraft((prev) => ({
      ...prev,
      platforms: prev.platforms.includes(p) ? prev.platforms.filter((x) => x !== p) : [...prev.platforms, p],
    }));
  };

  const applyQuickDays = (days: number | 'year' | 'all') => {
    if (days === 'all') {
      setDraft((prev) => ({ ...prev, startDate: '', endDate: '' }));
      return;
    }
    const now = new Date();
    const endDate = formatDateInputValue(now);
    const start =
      days === 'year'
        ? new Date(now.getFullYear(), 0, 1)
        : new Date(now.getTime() - days * 24 * 60 * 60 * 1000);
    setDraft((prev) => ({ ...prev, startDate: formatDateInputValue(start), endDate }));
  };

  const handleFormSubmit = (e: React.FormEvent) => {
    e.preventDefault();
    onSubmit(draft);
    dialogRef.current?.close();
  };

  return (
    <dialog
      ref={dialogRef}
      aria-labelledby="cmd-search-title"
      {...({ closedby: 'any' } as Record<string, string>)}
      style={{ width: 'min(92vw, 680px)' }}
    >
      <form onSubmit={handleFormSubmit} style={{ display: 'flex', flexDirection: 'column' }}>
        <div
          style={{
            display: 'flex',
            alignItems: 'center',
            gap: 10,
            padding: '14px 16px',
            borderBottom: '1px solid var(--border-subtle)',
          }}
        >
          <Search size={18} style={{ color: 'var(--accent)', flexShrink: 0 }} />
          <h1 id="cmd-search-title" className="visually-hidden">
            全局混合检索
          </h1>
          <input
            ref={inputRef}
            onFocus={e => warmOnIntent(e.currentTarget, draft.sources)}
            type="text"
            inputMode="search"
            value={draft.query}
            onChange={(e) => setDraft({ ...draft, query: e.target.value })}
            onKeyDown={(e) => {
              if (e.key === 'Escape') {
                e.preventDefault();
                dialogRef.current?.close();
              }
            }}
            placeholder="搜索正文、语义概念、图片内文字 OCR 或画面内容…"
            style={{
              flex: 1,
              border: 'none',
              background: 'transparent',
              outline: 'none',
              fontSize: 15,
            }}
          />
          <button type="button" className="btn-icon" onClick={() => dialogRef.current?.close()} aria-label="关闭搜索">
            <X size={17} />
          </button>
        </div>

        <div style={{ padding: '14px 16px', display: 'flex', flexDirection: 'column', gap: 14, overflowY: 'auto' }}>
          {searchHistory.length > 0 && (
            <div>
              <div
                style={{
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'space-between',
                  marginBottom: 6,
                }}
              >
                <span style={{ fontSize: 11.5, color: 'var(--ink-muted)', fontWeight: 600 }}>最近搜索</span>
                <button
                  type="button"
                  className="pill-btn"
                  style={{ padding: '1px 7px', fontSize: 11 }}
                  onClick={onClearHistory}
                >
                  <Trash2 size={11} />
                  清空
                </button>
              </div>
              <div className="filter-strip">
                {searchHistory.slice(0, 8).map((term) => (
                  <span key={term} className="pill-btn" style={{ gap: 4 }}>
                    <button
                      type="button"
                      style={{ border: 'none', background: 'none', padding: 0, cursor: 'pointer', display: 'inline-flex', alignItems: 'center', gap: 4 }}
                      onClick={() => {
                        const next = { ...draft, query: term };
                        setDraft(next);
                        onSubmit(next);
                        dialogRef.current?.close();
                      }}
                    >
                      <Clock size={11} />
                      {term}
                    </button>
                    <button
                      type="button"
                      aria-label={`删除历史 ${term}`}
                      style={{ border: 'none', background: 'none', padding: 0, cursor: 'pointer', display: 'inline-flex', color: 'var(--ink-muted)' }}
                      onClick={() => onRemoveHistory(term)}
                    >
                      <X size={11} />
                    </button>
                  </span>
                ))}
              </div>
            </div>
          )}

          <div>
            <div style={{ fontSize: 11.5, color: 'var(--ink-muted)', marginBottom: 7, fontWeight: 600 }}>
              四路检索引擎组合
            </div>
            <div className="filter-strip">
              <button
                type="button"
                className={`pill-btn ${draft.sources.length === 4 ? 'active' : ''}`}
                onClick={() => setDraft({ ...draft, sources: SOURCE_OPTIONS.map((s) => s.id) })}
              >
                <Sparkles size={12} />
                智能混合
              </button>
              {SOURCE_OPTIONS.map((opt) => (
                <button
                  key={opt.id}
                  type="button"
                  className={`pill-btn ${draft.sources.includes(opt.id) ? 'active' : ''}`}
                  onClick={() => toggleSource(opt.id)}
                >
                  {opt.label}
                </button>
              ))}
            </div>
          </div>

          <div style={{ display: 'flex', flexWrap: 'wrap', gap: 12, alignItems: 'center' }}>
            <label style={{ display: 'inline-flex', alignItems: 'center', gap: 6, fontSize: 12.5 }}>
              <span style={{ color: 'var(--ink-secondary)' }}>排序</span>
              <select
                className="select"
                style={{ width: 'auto', padding: '4px 8px', fontSize: 12.5 }}
                value={draft.sort}
                onChange={(e) => setDraft({ ...draft, sort: e.target.value as SearchSortMode })}
              >
                {SORT_OPTIONS.map((o) => (
                  <option key={o.id} value={o.id}>
                    {o.label}
                  </option>
                ))}
              </select>
            </label>

            <label style={{ display: 'inline-flex', alignItems: 'center', gap: 6, fontSize: 12.5, flex: '1 1 180px' }}>
              <span style={{ color: 'var(--ink-secondary)', flexShrink: 0 }}>作者</span>
              <input
                type="text"
                className="input"
                style={{ padding: '4px 8px', fontSize: 12.5 }}
                placeholder="按作者昵称或 ID 筛选…"
                value={draft.author}
                onChange={(e) => setDraft({ ...draft, author: e.target.value })}
              />
            </label>
          </div>

          {summary && summary.platforms.length > 0 && (
            <div>
              <div style={{ fontSize: 11.5, color: 'var(--ink-muted)', marginBottom: 7, fontWeight: 600 }}>
                平台筛选（不选即全平台）
              </div>
              <div className="filter-strip">
                {summary.platforms.map((p) => (
                  <button
                    key={p.platform}
                    type="button"
                    className={`pill-btn ${draft.platforms.includes(p.platform) ? 'active' : ''}`}
                    onClick={() => togglePlatform(p.platform)}
                  >
                    {platformDisplayName(p.platform)} ({p.count})
                  </button>
                ))}
              </div>
            </div>
          )}

          <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
            <div className="filter-strip">
              <span style={{ fontSize: 11.5, color: 'var(--ink-muted)', fontWeight: 600 }}>时间范围：</span>
              <button type="button" className="pill-btn" onClick={() => applyQuickDays(7)}>
                近 7 天
              </button>
              <button type="button" className="pill-btn" onClick={() => applyQuickDays(30)}>
                近 30 天
              </button>
              <button type="button" className="pill-btn" onClick={() => applyQuickDays('year')}>
                今年
              </button>
              {(draft.startDate || draft.endDate) && (
                <button type="button" className="pill-btn" onClick={() => applyQuickDays('all')}>
                  不限
                </button>
              )}
            </div>
            <div style={{ display: 'flex', flexWrap: 'wrap', gap: 10, alignItems: 'center' }}>
              <label style={{ display: 'inline-flex', alignItems: 'center', gap: 6, fontSize: 12.5 }}>
                <span style={{ color: 'var(--ink-secondary)' }}>起</span>
                <input
                  type="date"
                  className="input"
                  style={{ width: 'auto', padding: '4px 8px' }}
                  value={draft.startDate}
                  onChange={(e) => setDraft({ ...draft, startDate: e.target.value })}
                />
              </label>
              <label style={{ display: 'inline-flex', alignItems: 'center', gap: 6, fontSize: 12.5 }}>
                <span style={{ color: 'var(--ink-secondary)' }}>止</span>
                <input
                  type="date"
                  className="input"
                  style={{ width: 'auto', padding: '4px 8px' }}
                  value={draft.endDate}
                  onChange={(e) => setDraft({ ...draft, endDate: e.target.value })}
                />
              </label>
              <button
                type="button"
                className={`pill-btn ${draft.onlyWithImages ? 'active' : ''}`}
                onClick={() => setDraft({ ...draft, onlyWithImages: !draft.onlyWithImages })}
              >
                仅含图
              </button>
              <button
                type="button"
                className={`pill-btn ${draft.onlyPrimary ? 'active' : ''}`}
                onClick={() => setDraft({ ...draft, onlyPrimary: !draft.onlyPrimary })}
              >
                仅主帖
              </button>
              <button
                type="button"
                className={`pill-btn ${draft.onlyStarred ? 'active' : ''}`}
                onClick={() => setDraft({ ...draft, onlyStarred: !draft.onlyStarred })}
              >
                仅星标
              </button>
            </div>
          </div>
        </div>

        <div
          style={{
            display: 'flex',
            justifyContent: 'space-between',
            alignItems: 'center',
            padding: '10px 16px',
            borderTop: '1px solid var(--border-subtle)',
            background: 'var(--bg-canvas)',
          }}
        >
          <span style={{ fontSize: 11.5, color: 'var(--ink-muted)' }}>Esc 退出 · Enter 执行检索</span>
          <div style={{ display: 'flex', gap: 8 }}>
            <button
              type="button"
              className="btn"
              onClick={() =>
                setDraft({
                  query: '',
                  sources: SOURCE_OPTIONS.map((s) => s.id),
                  platforms: [],
                  startDate: '',
                  endDate: '',
                  onlyPrimary: false,
                  onlyWithImages: false,
                  onlyStarred: false,
                  author: '',
                  sort: 'relevance',
                })
              }
            >
              重置条件
            </button>
            <button type="submit" className="btn btn-primary">
              开始检索
            </button>
          </div>
        </div>
      </form>
    </dialog>
  );
};
