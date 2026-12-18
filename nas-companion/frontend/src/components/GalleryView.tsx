import React, { useEffect, useRef, useState } from 'react';
import { ChevronLeft, ChevronRight, ExternalLink, Menu, RotateCcw, Search, X, ZoomIn, ZoomOut } from 'lucide-react';
import { api, type GalleryItem, type GallerySortMode, type PlatformsSummary } from '../api/client';
import { formatTime, platformColorStyle, platformDisplayName } from '../utils/format';
import { attachDialogLightDismiss } from '../utils/sanitize';

export interface LightboxSlide {
  mediaId?:number;
  origUrl: string;
  ocrText?: string;
  highlightTerms?: string[];
  recordId?: number;
  title?: string;
}

function renderHighlightedText(text: string, terms?: string[]): React.ReactNode {
  const valid = (terms || []).map((t) => t.trim()).filter(Boolean);
  if (valid.length === 0) return text;
  const escaped = valid.map((t) => t.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'));
  const re = new RegExp(`(${escaped.join('|')})`, 'gi');
  const parts = text.split(re);
  return parts.map((part, idx) =>
    valid.some((t) => t.toLowerCase() === part.toLowerCase()) ? (
      <mark key={idx} style={{ background: '#eab308', color: '#111827', padding: '0 2px', borderRadius: 3 }}>
        {part}
      </mark>
    ) : (
      <React.Fragment key={idx}>{part}</React.Fragment>
    )
  );
}

interface LightboxDialogProps {
  onSimilar?:(id:number)=>void;
  slides: LightboxSlide[];
  initialIndex: number;
  open: boolean;
  onClose: () => void;
  onJumpToRecord?: (recordId: number) => void;
}

export const LightboxDialog: React.FC<LightboxDialogProps> = ({
  onSimilar,
  slides,
  initialIndex,
  open,
  onClose,
  onJumpToRecord,
}) => {
  const dialogRef = useRef<HTMLDialogElement>(null);
  const stageRef = useRef<HTMLDivElement>(null);
  const [index, setIndex] = useState(initialIndex);
  const [scale, setScale] = useState(1);
  const [offset, setOffset] = useState({ x: 0, y: 0 });
  const [dragging, setDragging] = useState(false);

  const scaleRef = useRef(1);
  const offsetRef = useRef({ x: 0, y: 0 });
  const dragStateRef = useRef<{
    active: boolean;
    pointerId: number;
    startX: number;
    startY: number;
    originX: number;
    originY: number;
    moved: boolean;
  }>({
    active: false,
    pointerId: -1,
    startX: 0,
    startY: 0,
    originX: 0,
    originY: 0,
    moved: false,
  });

  useEffect(() => {
    scaleRef.current = scale;
  }, [scale]);

  useEffect(() => {
    offsetRef.current = offset;
  }, [offset]);

  const resetView = () => {
    setScale(1);
    setOffset({ x: 0, y: 0 });
  };

  const stepZoom = (nextScale: number, anchorClientX?: number, anchorClientY?: number) => {
    const clamped = Math.max(0.25, Math.min(5, Number(nextScale.toFixed(2))));
    const prevScale = scaleRef.current;
    if (clamped === prevScale) return;

    const stage = stageRef.current;
    if (stage && anchorClientX !== undefined && anchorClientY !== undefined) {
      const rect = stage.getBoundingClientRect();
      const cx = anchorClientX - (rect.left + rect.width / 2);
      const cy = anchorClientY - (rect.top + rect.height / 2);
      const ratio = clamped / prevScale;
      const cur = offsetRef.current;
      const nx = cx - (cx - cur.x) * ratio;
      const ny = cy - (cy - cur.y) * ratio;
      setOffset({ x: nx, y: ny });
    } else if (clamped <= 1) {
      setOffset({ x: 0, y: 0 });
    }
    setScale(clamped);
  };

  useEffect(() => {
    const el = stageRef.current;
    if (!el || !open) return;
    const onWheel = (e: WheelEvent) => {
      e.preventDefault();
      const factor = e.deltaY < 0 ? 1.15 : 1 / 1.15;
      stepZoom(scaleRef.current * factor, e.clientX, e.clientY);
    };
    el.addEventListener('wheel', onWheel, { passive: false });
    return () => el.removeEventListener('wheel', onWheel);
  }, [open, slides.length]);

  useEffect(() => {
    setIndex(initialIndex);
    setScale(1);
    setOffset({ x: 0, y: 0 });
    setDragging(false);
    dragStateRef.current.active = false;
  }, [initialIndex, slides, open]);

  useEffect(() => {
    const dialog = dialogRef.current;
    if (!dialog) return;
    if (open && slides.length > 0 && !dialog.open) {
      dialog.showModal();
    } else if (!open && dialog.open) {
      dialog.close();
    }
  }, [open, slides.length]);

  useEffect(() => {
    const dialog = dialogRef.current;
    if (!dialog) return;
    const onDialogClose = () => onClose();
    dialog.addEventListener('close', onDialogClose);
    const cleanupLight = attachDialogLightDismiss(dialog, onClose);
    return () => {
      dialog.removeEventListener('close', onDialogClose);
      cleanupLight();
    };
  }, [onClose]);

  useEffect(() => {
    if (!open || slides.length === 0) return;
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'ArrowRight') {
        setIndex((i) => (i + 1) % slides.length);
        resetView();
      } else if (e.key === 'ArrowLeft') {
        setIndex((i) => (i - 1 + slides.length) % slides.length);
        resetView();
      } else if (e.key === '+' || e.key === '=') {
        e.preventDefault();
        stepZoom(scaleRef.current + 0.25);
      } else if (e.key === '-') {
        e.preventDefault();
        stepZoom(scaleRef.current - 0.25);
      } else if (e.key === '0') {
        e.preventDefault();
        resetView();
      }
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [open, slides.length]);

  const handleStagePointerDown = (e: React.PointerEvent<HTMLDivElement>) => {
    if (e.button !== 0) return;
    if ((e.target as HTMLElement).closest('button')) return;
    e.preventDefault();
    dragStateRef.current = {
      active: true,
      pointerId: e.pointerId,
      startX: e.clientX,
      startY: e.clientY,
      originX: offsetRef.current.x,
      originY: offsetRef.current.y,
      moved: false,
    };
    setDragging(true);
    try {
      e.currentTarget.setPointerCapture(e.pointerId);
    } catch {
      // ignore if capture unsupported
    }
  };

  const handleStagePointerMove = (e: React.PointerEvent<HTMLDivElement>) => {
    const st = dragStateRef.current;
    if (!st.active || st.pointerId !== e.pointerId) return;
    const dx = e.clientX - st.startX;
    const dy = e.clientY - st.startY;
    if (Math.abs(dx) > 2 || Math.abs(dy) > 2) {
      st.moved = true;
    }
    setOffset({ x: st.originX + dx, y: st.originY + dy });
  };

  const handleStagePointerUp = (e: React.PointerEvent<HTMLDivElement>) => {
    const st = dragStateRef.current;
    if (!st.active || st.pointerId !== e.pointerId) return;
    st.active = false;
    setDragging(false);
    try {
      if (e.currentTarget.hasPointerCapture(e.pointerId)) {
        e.currentTarget.releasePointerCapture(e.pointerId);
      }
    } catch {
      // ignore
    }
  };

  const handleStageDoubleClick = (e: React.MouseEvent<HTMLDivElement>) => {
    if ((e.target as HTMLElement).closest('button')) return;
    if (scaleRef.current > 1.05 || Math.abs(offsetRef.current.x) > 8 || Math.abs(offsetRef.current.y) > 8) {
      resetView();
    } else {
      stepZoom(2.2, e.clientX, e.clientY);
    }
  };

  const current = slides[index];

  return (
    <dialog
      ref={dialogRef}
      aria-label="原图灯箱"
      {...({ closedby: 'any' } as Record<string, string>)}
      style={{
        width: 'min(96vw, 1180px)',
        maxWidth: '96vw',
        height: 'min(92vh, 860px)',
        maxHeight: '92vh',
        background: '#0f1215',
        color: '#eef2f6',
      }}
    >
      {current && (
        <div style={{ display: 'flex', flexDirection: 'column', height: '100%' }}>
          <div
            style={{
              display: 'flex',
              alignItems: 'center',
              justifyContent: 'space-between',
              padding: '10px 14px',
              borderBottom: '1px solid rgba(255,255,255,0.1)',
              gap: 10,
            }}
          >
            <div style={{ display: 'flex', alignItems: 'center', gap: 10, minWidth: 0, flex: 1 }}>
              <div style={{ fontSize: 13, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
                {index + 1} / {slides.length}
                {current.title ? ` · ${current.title}` : ''}
              </div>
              <span
                style={{
                  fontSize: 11,
                  color: 'rgba(203, 213, 223, 0.65)',
                  whiteSpace: 'nowrap',
                  flexShrink: 0,
                }}
              >
                滚轮缩放 · 按住拖拽 · 双击放大/复位
              </span>
            </div>
            <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexShrink: 0 }}>
              <button
                type="button"
                className="btn-icon"
                style={{ color: '#e6ebf0' }}
                onClick={() => stepZoom(scale - 0.25)}
                aria-label="缩小"
              >
                <ZoomOut size={16} />
              </button>
              <span style={{ fontSize: 12, minWidth: 44, textAlign: 'center', fontVariantNumeric: 'tabular-nums' }}>
                {Math.round(scale * 100)}%
              </span>
              <button
                type="button"
                className="btn-icon"
                style={{ color: '#e6ebf0' }}
                onClick={() => stepZoom(scale + 0.25)}
                aria-label="放大"
              >
                <ZoomIn size={16} />
              </button>
              <button
                type="button"
                className="btn-icon"
                style={{ color: '#e6ebf0' }}
                onClick={resetView}
                aria-label="重置视图"
                title="重置缩放与位置 (0)"
              >
                <RotateCcw size={15} />
              </button>
              {current.mediaId && onSimilar && <button type="button" className="pill-btn" style={{background:'#fff',color:'#223650'}} onClick={()=>{
                dialogRef.current?.close();onSimilar(current.mediaId!);
              }}>相似图与出处</button>}
              {current.recordId && onJumpToRecord && (
                <button
                  type="button"
                  className="pill-btn"
                  style={{ background: 'rgba(255,255,255,0.12)', color: '#fff', borderColor: 'transparent' }}
                  onClick={() => {
                    dialogRef.current?.close();
                    onJumpToRecord(current.recordId!);
                  }}
                >
                  <ExternalLink size={13} />
                  回跳原帖
                </button>
              )}
              <button
                type="button"
                className="btn-icon"
                style={{ color: '#e6ebf0' }}
                onClick={() => dialogRef.current?.close()}
                aria-label="关闭灯箱"
              >
                <X size={18} />
              </button>
            </div>
          </div>

          <div
            ref={stageRef}
            onPointerDown={handleStagePointerDown}
            onPointerMove={handleStagePointerMove}
            onPointerUp={handleStagePointerUp}
            onPointerCancel={handleStagePointerUp}
            onDoubleClick={handleStageDoubleClick}
            style={{
              flex: 1,
              position: 'relative',
              display: 'flex',
              alignItems: 'center',
              justifyContent: 'center',
              overflow: 'hidden',
              padding: 16,
              cursor: dragging ? 'grabbing' : 'grab',
              userSelect: 'none',
              touchAction: 'none',
            }}
          >
            {slides.length > 1 && (
              <button
                type="button"
                className="btn-icon"
                aria-label="上一张"
                onClick={(e) => {
                  e.stopPropagation();
                  setIndex((i) => (i - 1 + slides.length) % slides.length);
                  resetView();
                }}
                style={{
                  position: 'absolute',
                  left: 14,
                  top: '50%',
                  transform: 'translateY(-50%)',
                  zIndex: 4,
                  background: 'rgba(15, 18, 21, 0.65)',
                  border: '1px solid rgba(255,255,255,0.16)',
                  color: '#fff',
                  width: 40,
                  height: 40,
                }}
              >
                <ChevronLeft size={20} />
              </button>
            )}

            <img
              src={current.origUrl}
              alt=""
              draggable={false}
              onDragStart={(e) => e.preventDefault()}
              style={{
                maxWidth: '100%',
                maxHeight: '100%',
                objectFit: 'contain',
                transform: `translate3d(${offset.x}px, ${offset.y}px, 0) scale(${scale})`,
                transformOrigin: 'center center',
                transition: dragging ? 'none' : 'transform 0.12s cubic-bezier(0.2, 0.8, 0.2, 1)',
                borderRadius: 6,
                pointerEvents: 'none',
                userSelect: 'none',
                willChange: 'transform',
              }}
            />

            {slides.length > 1 && (
              <button
                type="button"
                className="btn-icon"
                aria-label="下一张"
                onClick={(e) => {
                  e.stopPropagation();
                  setIndex((i) => (i + 1) % slides.length);
                  resetView();
                }}
                style={{
                  position: 'absolute',
                  right: 14,
                  top: '50%',
                  transform: 'translateY(-50%)',
                  zIndex: 4,
                  background: 'rgba(15, 18, 21, 0.65)',
                  border: '1px solid rgba(255,255,255,0.16)',
                  color: '#fff',
                  width: 40,
                  height: 40,
                }}
              >
                <ChevronRight size={20} />
              </button>
            )}
          </div>

          {current.ocrText && (
            <div
              style={{
                padding: '10px 16px',
                borderTop: '1px solid rgba(255,255,255,0.1)',
                fontSize: 12.5,
                color: '#cbd5df',
                maxHeight: 110,
                overflowY: 'auto',
              }}
            >
              <strong style={{ color: '#fff' }}>OCR 识别文本：</strong>
              {renderHighlightedText(current.ocrText, current.highlightTerms)}
            </div>
          )}
        </div>
      )}
    </dialog>
  );
};

interface GalleryViewProps {
  onReverse:()=>void;
  summary: PlatformsSummary | null;
  onOpenMobileMenu: () => void;
  onJumpToRecord: (recordId: number) => void;
  onOpenLightbox: (slides: LightboxSlide[], index: number) => void;
}

export const GalleryView: React.FC<GalleryViewProps> = ({
  onReverse,
  summary,
  onOpenMobileMenu,
  onJumpToRecord,
  onOpenLightbox,
}) => {
  const [items, setItems] = useState<GalleryItem[]>([]);
  const [total, setTotal] = useState(0);
  const [platform, setPlatform] = useState<string>('');
  const [onlyWithOcr, setOnlyWithOcr] = useState(false);
  const [sort, setSort] = useState<GallerySortMode>('capture_desc');
  const [queryText, setQueryText] = useState('');
  const [debouncedQuery, setDebouncedQuery] = useState('');
  const [loading, setLoading] = useState(false);
  const abortRef = useRef<AbortController | null>(null);
  const reqSeqRef = useRef(0);

  useEffect(() => {
    const t = setTimeout(() => setDebouncedQuery(queryText.trim()), 260);
    return () => clearTimeout(t);
  }, [queryText]);

  const load = async (
    offset = 0,
    append = false,
    opts?: { platform?: string; onlyWithOcr?: boolean; sort?: GallerySortMode; q?: string }
  ) => {
    abortRef.current?.abort();
    const ctrl = new AbortController();
    abortRef.current = ctrl;
    const seq = ++reqSeqRef.current;

    const effPlatform = opts?.platform ?? platform;
    const effOcr = opts?.onlyWithOcr ?? onlyWithOcr;
    const effSort = opts?.sort ?? sort;
    const effQ = opts?.q ?? debouncedQuery;

    setLoading(true);
    try {
      const res = await api.gallery(
        {
          platform: effPlatform || undefined,
          only_with_ocr: effOcr,
          sort: effSort,
          q: effQ || undefined,
          offset,
          limit: 48,
        },
        ctrl.signal
      );
      if (seq !== reqSeqRef.current) return;
      setTotal(res.total);
      setItems((prev) => (append ? [...prev, ...res.items] : res.items));
    } catch {
      // ignore abort or transient error
    } finally {
      if (seq === reqSeqRef.current) {
        setLoading(false);
      }
    }
  };

  useEffect(() => {
    load(0, false, { platform, onlyWithOcr, sort, q: debouncedQuery });
    return () => {
      abortRef.current?.abort();
    };
  }, [platform, onlyWithOcr, sort, debouncedQuery]);

  const slides: LightboxSlide[] = items.map((it) => ({
    origUrl: it.origUrl,
    mediaId:it.status==="DONE"?it.mediaId:undefined,
    ocrText: it.ocrText,
    highlightTerms: debouncedQuery ? [debouncedQuery] : undefined,
    recordId: it.recordId,
    title: it.title,
  }));

  return (
    <section style={{ display: 'flex', flexDirection: 'column', height: '100%', overflow: 'hidden' }}>
      <header className="detail-topbar" style={{ flexWrap: 'wrap', gap: 10 }}>
        <div style={{ display: 'flex', alignItems: 'center', gap: 10 }}>
          <button type="button" className="btn-icon mobile-only" onClick={onOpenMobileMenu} aria-label="打开菜单">
            <Menu size={18} />
          </button>
          <h2 style={{ margin: 0, fontSize: 16, fontWeight: 650 }}>瀑布流图库画廊</h2>
          <span style={{ fontSize: 12, color: 'var(--ink-muted)' }}>共 {total} 张</span>
        </div>

        <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
          <button type="button" className="pill-btn" onClick={onReverse}>以图搜图</button>
          <div className="stream-quick-search" style={{ width: 'min(240px, 60vw)' }}>
            <Search size={14} style={{ color: 'var(--ink-muted)', flexShrink: 0 }} />
            <input
              type="search"
              value={queryText}
              onChange={(e) => setQueryText(e.target.value)}
              placeholder="按图内 OCR / 标题滤图…"
              aria-label="筛选图库"
            />
            {queryText && (
              <button
                type="button"
                className="btn-icon"
                style={{ width: 22, height: 22 }}
                onClick={() => setQueryText('')}
                aria-label="清空滤图词"
              >
                <X size={13} />
              </button>
            )}
          </div>
          <select
            className="sort-select-compact"
            aria-label="图库排序"
            value={sort}
            onChange={(e) => setSort(e.target.value as GallerySortMode)}
          >
            <option value="capture_desc">最新捕获</option>
            <option value="capture_asc">最早捕获</option>
            <option value="size_desc">高清大图优先</option>
          </select>
          <button
            type="button"
            className={`pill-btn ${onlyWithOcr ? 'active' : ''}`}
            aria-pressed={onlyWithOcr}
            onClick={() => setOnlyWithOcr((v) => !v)}
          >
            仅含 OCR 字
          </button>
        </div>

        <div className="filter-strip" style={{ width: '100%' }}>
          <button
            type="button"
            className={`pill-btn ${platform === '' ? 'active' : ''}`}
            onClick={() => setPlatform('')}
          >
            全部平台
          </button>
          {summary?.platforms.slice(0, 8).map((p) => (
            <button
              key={p.platform}
              type="button"
              className={`pill-btn ${platform === p.platform ? 'active' : ''}`}
              onClick={() => setPlatform(p.platform)}
            >
              {platformDisplayName(p.platform)}
            </button>
          ))}
        </div>
      </header>

      <div className="gallery-wrap">
        {items.length === 0 && !loading ? (
          <div style={{ textAlign: 'center', color: 'var(--ink-muted)', padding: '60px 20px' }}>
            暂无归档配图，同步含图帖子后将自动经 NAS 防盗链归档并生成 WebP 缩略图。
          </div>
        ) : (
          <div className="masonry-grid">
            {items.map((item, idx) => (
              <div
                key={`${item.mediaId}-${item.recordId}-${idx}`}
                className="masonry-card"
                onClick={() => onOpenLightbox(slides, idx)}
              >
                <img
                  src={item.thumbUrl}
                  alt=""
                  loading="lazy"
                  decoding="async"
                  onError={(e) => {
                    (e.currentTarget as HTMLImageElement).style.opacity = '0.25';
                  }}
                />
                <div className="masonry-caption">
                  <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 6, marginBottom: 4 }}>
                    <span className="platform-pill" style={platformColorStyle(item.platform)}>
                      {platformDisplayName(item.platform)}
                    </span>
                    <span style={{ fontSize: 11, color: 'var(--ink-muted)' }}>{formatTime(item.captureTime)}</span>
                  </div>
                  <div
                    style={{
                      color: 'var(--ink-primary)',
                      fontWeight: 550,
                      overflow: 'hidden',
                      textOverflow: 'ellipsis',
                      whiteSpace: 'nowrap',
                    }}
                  >
                    {item.title || '无标题'}
                  </div>
                  <button
                    type="button"
                    className="pill-btn"
                    style={{ marginTop: 6, padding: '2px 8px', fontSize: 11 }}
                    onClick={(e) => {
                      e.stopPropagation();
                      onJumpToRecord(item.recordId);
                    }}
                  >
                    查看原帖
                  </button>
                </div>
              </div>
            ))}
          </div>
        )}
        {items.length < total && (
          <div style={{ textAlign: 'center', marginTop: 16 }}>
            <button type="button" className="btn" disabled={loading} onClick={() => load(items.length, true)}>
              {loading ? '加载中…' : `加载更多（已展示 ${items.length}/${total}）`}
            </button>
          </div>
        )}
      </div>
    </section>
  );
};
