/** No search text or images are sent. The server limits this to its already configured local models. */
const recent = new Map<string, number>();
export function warmOnIntent(field: HTMLInputElement, enabled: string[]) {
  const allowed = enabled.filter(s => s === 'TEXT_SEMANTIC' || s === 'IMAGE_VISUAL');
  if (!allowed.length) return;
  window.setTimeout(() => {
    if (!field.isConnected || field !== document.activeElement || !document.hasFocus()
        || document.visibilityState !== 'visible' || !navigator.onLine) return;
    const now = Date.now();
    const sources = allowed.filter(s => now - (recent.get(s) ?? 0) >= 60000);
    if (!sources.length) return;
    for (const s of sources) recent.set(s, now);
    void fetch('/api/v1/search/warmup', {
      method: 'POST', credentials: 'same-origin', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ sources }), redirect: 'error', cache: 'no-store'
    }).catch(() => { /* A failed hint must not interrupt the query. */ });
  }, 400);
}
