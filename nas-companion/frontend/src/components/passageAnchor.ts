/** Read actual rendered text, including search marks and code spans. Never rewrite the sanitized DOM. */
export type Anchor = {index: number; quote: string; before: string; after: string};
type Run = {node: Text; start: number; index: number};
const omitted = /[\s\u200b\ufffc]/g;
const separator = /[\s\u200b\ufffc]/;
const compact = (s: string) => s.replace(omitted, '');
const safeEdges = (s: string) => s.replace(/^[\uDC00-\uDFFF]|[\uD800-\uDBFF]$/g, '');

function documentText(body: HTMLElement) {
  const walker = document.createTreeWalker(body, NodeFilter.SHOW_TEXT);
  let raw = '', block: Element | null = null, index = -1;
  const runs: Run[] = [];
  for (let current = walker.nextNode(); current; current = walker.nextNode()) {
    const node = current as Text, parent = node.parentElement;
    if (!parent || parent.closest('[hidden], .katex, .img-fallback-box, script, style, [aria-hidden=true]')) continue;
    const next = parent.closest('p,li,pre,td,th,blockquote,h1,h2,h3,h4,h5,h6,div') || body;
    if (block !== next || node.previousSibling?.nodeName === 'BR') {
      if (raw) raw += '\n';
      index++;
      block = next;
    }
    runs.push({node, start: raw.length, index});
    raw += node.data;
  }
  return {raw, runs};
}

function anchor(raw: string, index: number, start: number, end: number): Anchor {
  return {
    index, quote: safeEdges(raw.slice(start,end).trim()),
    before: safeEdges(raw.slice(Math.max(0,start-90),start)),
    after: safeEdges(raw.slice(end,end+90)),
  };
}

export function fromSelection(body: HTMLElement, selection: Range) {
  if (selection.collapsed || !body.contains(selection.commonAncestorContainer)) return;
  const {raw, runs} = documentText(body);
  const selected = runs.filter(r => selection.intersectsNode(r.node));
  const first = selected[0], last = selected.at(-1);
  if (!first || !last) return;
  const start = first.start + (selection.startContainer === first.node ? selection.startOffset : 0);
  const end = last.start + (selection.endContainer === last.node ? selection.endOffset : last.node.length);
  const item = anchor(raw, first.index, start, end);
  if (compact(item.quote)) return item;
}

/** Choose a visible text line instead of persisting a pixel offset or guessed reading percentage. */
export function visibleAnchor(body: HTMLElement, scroller: HTMLElement) {
  const box = body.getBoundingClientRect(), viewport = scroller.getBoundingClientRect();
  const top = Math.max(box.top,viewport.top), bottom = Math.min(box.bottom,viewport.bottom);
  if (bottom - top < 20 || box.width < 1) return;
  const x = box.left + Math.min(60, box.width / 3);
  for (const fraction of [.25, .4, .6, .05]) {
    const y = top + (bottom-top) * fraction;
    const caret = document.caretPositionFromPoint?.(x,y);
    const fallback = !caret && document.caretRangeFromPoint?.(x,y);
    const text = caret?.offsetNode ?? (fallback && fallback.startContainer);
    if (!text || text.nodeType !== Node.TEXT_NODE || !body.contains(text)) continue;
    const {raw, runs} = documentText(body);
    const run = runs.find(r => r.node === text);
    if (!run) continue;
    const offset = caret?.offset ?? (fallback ? fallback.startOffset : 0);
    const start = Math.max(0, Math.min(run.start + offset, raw.length - 60));
    const item = anchor(raw, run.index, start, start + 140);
    if (compact(item.quote)) return item;
  }
}

/** Same rule as Android. A repeated quote needs a clear lead in surrounding text, never an ordinal tie-break. */
export function locatePassage(body: HTMLElement, item: Anchor): Range | undefined {
  const {raw, runs} = documentText(body);
  const text = compact(raw), needle = compact(item.quote);
  if (!needle) return;
  const left = compact(item.before).slice(-72), right = compact(item.after).slice(0,72);
  let best = -1, score = -1, runnerUp = -1;
  for (let i = text.indexOf(needle); i !== -1; i = text.indexOf(needle, i+1)) {
    let a = 0, b = 0;
    while (a < left.length && text[i-a-1] === left[left.length-a-1]) a++;
    while (b < right.length && text[i+needle.length+b] === right[b]) b++;
    if (a+b > score) { runnerUp = score; score = a+b; best = i; }
    else runnerUp = Math.max(runnerUp,a+b);
  }
  if (best < 0 || (runnerUp >= 0 && score - runnerUp < 3)) return;
  const range = document.createRange();
  let n = 0;
  for (const {node} of runs) {
    const part = node.data;
    for (let i = 0; i < part.length; i++) {
      if (separator.test(part[i])) continue;
      if (n === best) range.setStart(node,i);
      if (++n === best + needle.length) { range.setEnd(node,i+1); return range; }
    }
  }
}
