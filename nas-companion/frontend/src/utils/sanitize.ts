import katex from 'katex';
import hljs from 'highlight.js/lib/core';
import javascript from 'highlight.js/lib/languages/javascript';
import typescript from 'highlight.js/lib/languages/typescript';
import python from 'highlight.js/lib/languages/python';
import kotlin from 'highlight.js/lib/languages/kotlin';
import java from 'highlight.js/lib/languages/java';
import json from 'highlight.js/lib/languages/json';
import bash from 'highlight.js/lib/languages/bash';
import sql from 'highlight.js/lib/languages/sql';
import xml from 'highlight.js/lib/languages/xml';
import css from 'highlight.js/lib/languages/css';

hljs.registerLanguage('javascript', javascript);
hljs.registerLanguage('js', javascript);
hljs.registerLanguage('typescript', typescript);
hljs.registerLanguage('ts', typescript);
hljs.registerLanguage('python', python);
hljs.registerLanguage('py', python);
hljs.registerLanguage('kotlin', kotlin);
hljs.registerLanguage('java', java);
hljs.registerLanguage('json', json);
hljs.registerLanguage('bash', bash);
hljs.registerLanguage('sh', bash);
hljs.registerLanguage('sql', sql);
hljs.registerLanguage('html', xml);
hljs.registerLanguage('xml', xml);
hljs.registerLanguage('css', css);

const ALLOWED_TAGS = [
  'p', 'br', 'hr', 'div', 'span', 'blockquote', 'pre', 'code',
  'h1', 'h2', 'h3', 'h4', 'h5', 'h6', 'ul', 'ol', 'li', 'dl', 'dt', 'dd',
  'strong', 'b', 'em', 'i', 'u', 's', 'del', 'ins', 'sub', 'sup', 'mark',
  'a', 'img', 'figure', 'figcaption', 'table', 'thead', 'tbody', 'tfoot', 'tr', 'th', 'td',
  'details', 'summary',
];

const ALLOWED_ATTRS = ['href', 'title', 'src', 'alt', 'width', 'height', 'class', 'target', 'rel', 'loading', 'decoding', 'referrerpolicy', 'colspan', 'rowspan', 'start'];

let domPurifyPromise: Promise<typeof import('dompurify')['default']> | null = null;

function loadDOMPurify() {
  domPurifyPromise ??= import('dompurify').then((m) => m.default);
  return domPurifyPromise;
}

/**
 * Dual-layer client sanitization following Modern Web Guidance:
 * Uses native Element.prototype.setHTML when available, otherwise lazily imports DOMPurify.
 */
export async function safeRenderSanitizedHtml(
  container: HTMLElement,
  serverSafeHtml: string,
  options?: { isCancelled?: () => boolean; highlightTerms?: string[] }
): Promise<{ firstMark: HTMLElement | null; markCount: number }> {
  const htmlStr = serverSafeHtml || '';
  let renderedWithNative = false;
  if ('setHTML' in Element.prototype && typeof (container as unknown as { setHTML?: Function }).setHTML === 'function') {
    try {
      (container as unknown as { setHTML: (h: string, o?: unknown) => void }).setHTML(htmlStr, {
        sanitizer: { elements: ALLOWED_TAGS, attributes: ALLOWED_ATTRS },
      });
      renderedWithNative = true;
    } catch {
      renderedWithNative = false;
    }
  }
  if (!renderedWithNative) {
    const DOMPurify = await loadDOMPurify();
    if (options?.isCancelled?.()) {
      return { firstMark: null, markCount: 0 };
    }
    container.innerHTML = DOMPurify.sanitize(htmlStr, {
      ALLOWED_TAGS: [...ALLOWED_TAGS, '#text'],
      ALLOWED_ATTR: ALLOWED_ATTRS,
      FORBID_TAGS: ['script', 'style', 'iframe', 'object', 'embed', 'svg', 'math', 'form', 'template', 'noscript'],
      ALLOW_ARIA_ATTR: false,
      ALLOW_DATA_ATTR: false,
      KEEP_CONTENT: true,
    });
  }

  if (options?.isCancelled?.()) {
    return { firstMark: null, markCount: 0 };
  }

  // Render math formulas locally via KaTeX without touching external CDNs
  container.querySelectorAll('code.language-math').forEach((codeEl) => {
    const expr = codeEl.textContent || '';
    const isBlock = codeEl.parentElement?.classList.contains('math-block') ?? false;
    try {
      const target = document.createElement(isBlock ? 'div' : 'span');
      katex.render(expr, target, { displayMode: isBlock, throwOnError: false, strict: false });
      codeEl.replaceWith(target);
    } catch {
      // Keep raw code fallback
    }
  });

  // Syntax-highlight fenced code blocks
  container.querySelectorAll('pre > code').forEach((block) => {
    if (block.classList.contains('language-math')) return;
    try {
      hljs.highlightElement(block as HTMLElement);
    } catch {
      // Ignore unknown grammar
    }
  });

  // Enforce strict same-origin image invariant on client side too, plus graceful broken-image degradation
  container.querySelectorAll('img').forEach((img) => {
    const src = img.getAttribute('src') || '';
    if (!src.startsWith('/api/v1/media/')) {
      img.remove();
      return;
    }
    img.setAttribute('loading', 'lazy');
    img.setAttribute('decoding', 'async');
    img.addEventListener(
      'error',
      () => {
        if (img.dataset.fallbackApplied) return;
        img.dataset.fallbackApplied = '1';
        const holder = document.createElement('span');
        holder.className = 'img-fallback-box';
        holder.textContent = '图片暂未归档或原站不可达';
        img.replaceWith(holder);
      },
      { once: true }
    );
  });

  if (options?.highlightTerms && options.highlightTerms.length > 0) {
    return highlightTermsInContainer(container, options.highlightTerms);
  }
  return { firstMark: null, markCount: 0 };
}

/**
 * Safely wraps search terms in <mark class="search-mark"> using DOM TextNode traversal only
 * (zero innerHTML rewriting, zero XSS surface, capped at 120 marks to protect huge articles).
 */
export function highlightTermsInContainer(
  container: HTMLElement,
  rawTerms: string[],
  maxMarks = 120
): { firstMark: HTMLElement | null; markCount: number } {
  const valid = Array.from(
    new Set(
      rawTerms
        .map((t) => t.trim())
        .filter((t) => t.length > 0 && t.length <= 64)
    )
  ).slice(0, 12);
  if (valid.length === 0) return { firstMark: null, markCount: 0 };

  const escaped = valid.map((t) => {
    const safe = t.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
    return /^[a-zA-Z0-9_]+$/.test(t) ? `\\b${safe}\\b` : safe;
  });
  const re = new RegExp(`(${escaped.join('|')})`, 'gi');
  const skipTags = new Set(['SCRIPT', 'STYLE', 'PRE', 'CODE', 'MARK', 'TEXTAREA', 'INPUT']);

  const textNodes: Text[] = [];
  const walker = document.createTreeWalker(container, NodeFilter.SHOW_TEXT, {
    acceptNode(node) {
      const parent = node.parentElement;
      if (!parent || skipTags.has(parent.tagName)) return NodeFilter.FILTER_REJECT;
      if (parent.closest('.katex')) return NodeFilter.FILTER_REJECT;
      const val = node.nodeValue;
      if (!val || !val.trim()) return NodeFilter.FILTER_SKIP;
      return NodeFilter.FILTER_ACCEPT;
    },
  });
  let cur = walker.nextNode();
  while (cur) {
    textNodes.push(cur as Text);
    cur = walker.nextNode();
  }

  let firstMark: HTMLElement | null = null;
  let markCount = 0;

  for (const node of textNodes) {
    if (markCount >= maxMarks) break;
    const text = node.nodeValue || '';
    re.lastIndex = 0;
    if (!re.test(text)) continue;
    re.lastIndex = 0;
    const frag = document.createDocumentFragment();
    let lastIdx = 0;
    let m: RegExpExecArray | null;
    while ((m = re.exec(text)) !== null) {
      if (m[0].length === 0) break;
      if (m.index > lastIdx) {
        frag.appendChild(document.createTextNode(text.slice(lastIdx, m.index)));
      }
      const mark = document.createElement('mark');
      mark.className = 'search-mark';
      mark.textContent = m[0];
      frag.appendChild(mark);
      if (!firstMark) firstMark = mark;
      markCount += 1;
      lastIdx = m.index + m[0].length;
      if (markCount >= maxMarks) break;
    }
    if (lastIdx < text.length) {
      frag.appendChild(document.createTextNode(text.slice(lastIdx)));
    }
    node.parentNode?.replaceChild(frag, node);
  }
  return { firstMark, markCount };
}

/**
 * Fallback click-outside dismissal for browsers without native <dialog closedby="any"> (e.g. Safari).
 */
export function attachDialogLightDismiss(dialog: HTMLDialogElement, onClose: () => void): () => void {
  if ('closedBy' in HTMLDialogElement.prototype) {
    return () => {};
  }
  const outside = (e: PointerEvent) => {
    const r = dialog.getBoundingClientRect();
    return e.clientX < r.left || e.clientX > r.right || e.clientY < r.top || e.clientY > r.bottom;
  };
  let pressedOutside = false;
  const onDown = (e: PointerEvent) => {
    pressedOutside = outside(e);
  };
  const onUp = (e: PointerEvent) => {
    if (pressedOutside && outside(e)) {
      dialog.close();
      onClose();
    }
    pressedOutside = false;
  };
  dialog.addEventListener('pointerdown', onDown);
  dialog.addEventListener('pointerup', onUp);
  return () => {
    dialog.removeEventListener('pointerdown', onDown);
    dialog.removeEventListener('pointerup', onUp);
  };
}
