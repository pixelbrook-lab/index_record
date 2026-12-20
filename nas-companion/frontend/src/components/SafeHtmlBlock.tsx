import React, { useEffect, useRef } from 'react';
import { safeRenderSanitizedHtml } from '../utils/sanitize';

export const SafeHtmlBlock: React.FC<{
  html: string;
  className?: string;
  highlightTerms?: string[];
  onImageClick?: (src: string) => void;
  onHighlightsReady?: (info: { firstMark: HTMLElement | null; markCount: number }) => void;
}> = ({ html, className, highlightTerms, onImageClick, onHighlightsReady }) => {
  const ref = useRef<HTMLDivElement>(null);
  const clickHandlerRef = useRef(onImageClick);
  const highlightCbRef = useRef(onHighlightsReady);
  clickHandlerRef.current = onImageClick;
  highlightCbRef.current = onHighlightsReady;

  const termsKey = (highlightTerms || []).join('\u0001');

  useEffect(() => {
    const el = ref.current;
    if (!el) return;
    let cancelled = false;
    el.textContent = '';

    const onContainerClick = (e: MouseEvent) => {
      const target = e.target as HTMLElement | null;
      if (target && target.tagName === 'IMG') {
        const src = target.getAttribute('src');
        if (src) clickHandlerRef.current?.(src);
      }
    };
    el.addEventListener('click', onContainerClick);

    safeRenderSanitizedHtml(el, html, {
      isCancelled: () => cancelled,
      highlightTerms,
    }).then((info) => {
      if (cancelled) return;
      highlightCbRef.current?.(info);
    });

    return () => {
      cancelled = true;
      el.removeEventListener('click', onContainerClick);
    };
  }, [html, termsKey]);

  return <div ref={ref} className={className} />;
};
