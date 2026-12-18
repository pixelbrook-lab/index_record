import React from 'react';
import { Image as ImageIcon, Star } from 'lucide-react';
import type { RecordItem, SearchHitItem } from '../api/client';
import {
  formatTime,
  platformColorStyle,
  platformDisplayName,
  type StreamDensity,
  typeDisplayName,
} from '../utils/format';
import type { LightboxSlide } from './GalleryView';

interface RecordCardProps {
  record: RecordItem;
  searchHit?: SearchHitItem;
  highlightTerms?: string[];
  density?: StreamDensity;
  deferred?: boolean;
  selected: boolean;
  onSelect: () => void;
  onToggleStar?: (recordId: number, nextStarred: boolean) => void;
  onOpenThumbLightbox?: (slides: LightboxSlide[], index: number) => void;
}

function renderHighlighted(text: string, terms?: string[]): React.ReactNode {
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

export const RecordCard: React.FC<RecordCardProps> = ({
  record,
  searchHit,
  highlightTerms,
  density = 'comfortable',
  deferred = false,
  selected,
  onSelect,
  onToggleStar,
  onOpenThumbLightbox,
}) => {
  const isCompact = density === 'compact';
  const badgeStyle = platformColorStyle(record.platform);
  const displayTitle =
    record.title?.trim() || record.plainSnippet?.slice(0, 60) || record.plainText?.slice(0, 60) || '无标题记录';
  const snippet =
    searchHit?.textExactSnippet ||
    searchHit?.textSemanticSnippet ||
    searchHit?.matchedOcrItems?.[0]?.snippet ||
    record.plainSnippet ||
    record.plainText?.slice(0, 140) ||
    '';

  const thumbItems: { thumbUrl: string; slide: LightboxSlide }[] = [];
  const seenThumb = new Set<string>();
  const pushThumb = (thumbUrl: string, origUrl: string, ocrText?: string) => {
    if (!thumbUrl || seenThumb.has(thumbUrl)) return;
    seenThumb.add(thumbUrl);
    thumbItems.push({
      thumbUrl,
      slide: {
        origUrl: origUrl || thumbUrl,
        ocrText,
        highlightTerms,
        recordId: record.id,
        title: displayTitle,
      },
    });
  };

  if (!isCompact) {
    if (searchHit) {
      for (const v of searchHit.matchedVisualItems) {
        pushThumb(v.thumb_url, v.orig_url || v.thumb_url);
      }
      for (const o of searchHit.matchedOcrItems) {
        pushThumb(o.thumb_url, o.orig_url || o.thumb_url, o.snippet);
      }
    }
    for (const m of record.media || []) {
      pushThumb(m.thumb_url, m.orig_url, m.ocr_text);
    }
  }
  const visibleThumbs = thumbItems.slice(0, 4);

  return (
    <article
      role="button"
      tabIndex={0}
      data-record-id={record.id}
      aria-current={selected ? 'true' : undefined}
      className={`record-card ${selected ? 'selected' : ''} ${isCompact ? 'compact' : ''} ${deferred ? 'deferred-card' : ''}`}
      onClick={onSelect}
      onKeyDown={(e) => {
        if (e.key === 'Enter' || e.key === ' ') {
          e.preventDefault();
          onSelect();
        }
      }}
    >
      <div className="card-meta-row">
        <span className="platform-pill" style={badgeStyle}>
          {platformDisplayName(record.platform)} · {typeDisplayName(record.platform, record.recordType)}
        </span>
        <span className="card-time">{formatTime(record.captureTime)}</span>
      </div>

      <h3 className="card-title">{renderHighlighted(displayTitle, highlightTerms)}</h3>
      {snippet && snippet !== displayTitle && (
        <p className="card-snippet">{renderHighlighted(snippet, highlightTerms)}</p>
      )}

      {searchHit && searchHit.sources.length > 0 && (
        <div className="source-badges">
          {searchHit.sources.includes('TEXT_EXACT') && <span className="source-chip">正文</span>}
          {searchHit.sources.includes('TEXT_SEMANTIC') && (
            <span className="source-chip semantic">
              语义 {searchHit.textSimilarity ? `${Math.round(searchHit.textSimilarity * 100)}%` : ''}
            </span>
          )}
          {searchHit.sources.includes('OCR_EXACT') && <span className="source-chip ocr">OCR</span>}
          {searchHit.sources.includes('IMAGE_VISUAL') && (
            <span className="source-chip visual">
              搜图{' '}
              {searchHit.matchedVisualItems[0]?.similarity
                ? `${Math.round(searchHit.matchedVisualItems[0].similarity * 100)}%`
                : ''}
            </span>
          )}
        </div>
      )}

      {!isCompact && visibleThumbs.length > 0 && (
        <div className="thumb-strip">
          {visibleThumbs.map((item, i) => (
            <button
              key={i}
              type="button"
              title={item.slide.ocrText ? `点击看原图 · OCR: ${item.slide.ocrText}` : '点击直达原图灯箱'}
              style={{ border: 'none', padding: 0, background: 'none', cursor: 'zoom-in', flexShrink: 0 }}
              onClick={(e) => {
                if (onOpenThumbLightbox) {
                  e.stopPropagation();
                  onOpenThumbLightbox(
                    visibleThumbs.map((t) => t.slide),
                    i
                  );
                }
              }}
            >
              <img
                src={item.thumbUrl}
                alt=""
                loading="lazy"
                decoding="async"
                onError={(e) => {
                  (e.currentTarget as HTMLImageElement).style.display = 'none';
                }}
              />
            </button>
          ))}
        </div>
      )}

      <div className="card-footer-row">
        <span style={{ overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
          {record.authorName || '作者未知'}
          {record.charCount && record.charCount >= 400 ? ` · ${record.charCount} 字` : ''}
        </span>
        <span style={{ display: 'inline-flex', alignItems: 'center', gap: 8, flexShrink: 0 }}>
          {record.imageCount > 0 && (
            <span style={{ display: 'inline-flex', alignItems: 'center', gap: 3 }}>
              <ImageIcon size={12} />
              {record.imageCount}
            </span>
          )}
          {onToggleStar ? (
            <button
              type="button"
              className={`card-star-btn ${record.isStarred ? 'starred' : ''}`}
              title={record.isStarred ? '取消星标' : '星标收藏'}
              aria-label={record.isStarred ? '取消星标' : '星标收藏'}
              aria-pressed={record.isStarred}
              onClick={(e) => {
                e.stopPropagation();
                onToggleStar(record.id, !record.isStarred);
              }}
            >
              <Star size={12} fill={record.isStarred ? 'currentColor' : 'none'} />
            </button>
          ) : (
            record.isStarred && <Star size={12} fill="currentColor" style={{ color: 'var(--status-warn)' }} />
          )}
        </span>
      </div>
    </article>
  );
};
