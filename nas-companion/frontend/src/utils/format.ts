const PLATFORM_LABELS: Record<string, string> = {
  zhihu: '知乎',
  douban: '豆瓣',
  tieba: '贴吧',
  twitter: 'X',
  threads: 'Threads',
  reddit: 'Reddit',
  weibo: '微博',
  coolapk: '酷安',
  hupu: '虎扑',
  xiaoheihe: '小黑盒',
  bluesky: 'Bluesky',
  nga: 'NGA',
  bilibili: 'Bilibili',
  netease: '网易云音乐',
  xiaohongshu: '小红书',
  stage1st: 'Stage1st',
};

const TYPE_LABELS: Record<string, string> = {
  question: '问题',
  answer: '回答',
  article: '文章',
  pin: '想法',
  comment: '评论',
  lou: '主帖',
  thread: '帖子',
  floor: '楼层',
  topic: '帖子',
  post: '帖子',
  review: '长评',
  interest: '短评',
  subject: '条目',
  note: '日记',
  tweet: '推文',
  status: '微博',
  feed: '动态',
  rating: '点评',
  feedArticle: '图文',
  video: '视频',
  opus: '图文',
  song: '歌曲',
  playlist: '歌单',
  album: '专辑',
  program: '播客',
  image_note: '图文笔记',
  video_note: '视频笔记',
};

export function platformDisplayName(platform: string): string {
  const key = (platform || '').trim().toLowerCase();
  return PLATFORM_LABELS[key] || platform.trim() || '未知平台';
}

export function typeDisplayName(platform: string, recordType: string): string {
  const p = (platform || '').toLowerCase();
  const t = (recordType || '').trim();
  if (t === 'comment' && p === 'tieba') return '楼中楼';
  if (t === 'comment' && ['reddit', 'threads', 'hupu', 'xiaoheihe', 'bluesky', 'nga', 'stage1st'].includes(p)) {
    return '回复';
  }
  return TYPE_LABELS[t] || t || '记录';
}

/** Deterministic muted badge colors for both known & arbitrary future unknown platforms (zero hardcoded allowlist). */
export function platformColorStyle(platform: string): { background: string; color: string } {
  const presets: Record<string, number> = {
    zhihu: 212,
    douban: 142,
    tieba: 222,
    twitter: 205,
    reddit: 18,
    weibo: 4,
    xiaohongshu: 350,
    bilibili: 334,
    coolapk: 145,
    stage1st: 42,
    nga: 34,
    netease: 356,
  };
  const key = (platform || '').toLowerCase();
  let hue = presets[key];
  if (hue === undefined) {
    let hash = 0;
    for (let i = 0; i < key.length; i++) {
      hash = (hash * 31 + key.charCodeAt(i)) % 360;
    }
    hue = hash;
  }
  return {
    background: `light-dark(hsl(${hue} 68% 93%), hsla(${hue} 55% 48% / 0.22))`,
    color: `light-dark(hsl(${hue} 62% 30%), hsl(${hue} 78% 76%))`,
  };
}

export function formatTime(ms: number | null | undefined): string {
  if (!ms || ms <= 0) return '时间未知';
  const d = new Date(ms);
  const now = new Date();
  const pad = (n: number) => String(n).padStart(2, '0');
  const sameYear = d.getFullYear() === now.getFullYear();
  if (sameYear) {
    return `${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`;
  }
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
}

export function formatBytes(bytes: number | null | undefined): string {
  const n = Math.max(0, Number(bytes || 0));
  if (n < 1024) return `${n} B`;
  if (n < 1024 * 1024) return `${(n / 1024).toFixed(1)} KB`;
  if (n < 1024 * 1024 * 1024) return `${(n / (1024 * 1024)).toFixed(2)} MB`;
  return `${(n / (1024 * 1024 * 1024)).toFixed(2)} GB`;
}

export type ThemeChoice = 'system' | 'light' | 'dark';

export function readStoredTheme(): ThemeChoice {
  try {
    const val = localStorage.getItem('color-scheme');
    if (val === 'light' || val === 'dark') return val;
  } catch {
    // ignore
  }
  return 'system';
}

export function applyThemeChoice(choice: ThemeChoice): void {
  const meta = document.querySelector('meta[name="color-scheme"]');
  if (choice === 'system') {
    try {
      localStorage.removeItem('color-scheme');
    } catch {
      // ignore
    }
    meta?.setAttribute('content', 'light dark');
  } else {
    try {
      localStorage.setItem('color-scheme', choice);
    } catch {
      // ignore
    }
    meta?.setAttribute('content', choice);
  }
}

export function getResolvedRenderedScheme(): 'light' | 'dark' {
  const stored = readStoredTheme();
  if (stored === 'light' || stored === 'dark') return stored;
  return window.matchMedia('(prefers-color-scheme: dark)').matches ? 'dark' : 'light';
}

/** Two-state quick comfort toggle per Modern Web Guidance: invert rendered scheme, revert to system if matching OS. */
export function toggleComfortTheme(): ThemeChoice {
  const systemDark = window.matchMedia('(prefers-color-scheme: dark)').matches;
  const systemScheme: 'light' | 'dark' = systemDark ? 'dark' : 'light';
  const rendered = getResolvedRenderedScheme();
  const target: 'light' | 'dark' = rendered === 'dark' ? 'light' : 'dark';
  const next: ThemeChoice = target === systemScheme ? 'system' : target;
  applyThemeChoice(next);
  return next;
}

/** Strict http/https allowlist for external record links (blocks javascript:/data: href injection). */
export function safeExternalHref(raw?: string | null): string | null {
  const trimmed = (raw || '').trim();
  if (!trimmed) return null;
  try {
    const parsed = new URL(trimmed);
    if (parsed.protocol === 'http:' || parsed.protocol === 'https:') {
      return parsed.href;
    }
  } catch {
    return null;
  }
  return null;
}

/** Clipboard helper that works both on HTTPS/localhost AND plain LAN HTTP (e.g. http://192.168.x.x:8787). */
export async function copyTextToClipboard(text: string): Promise<boolean> {
  if (!text) return false;
  if (typeof navigator !== 'undefined' && navigator.clipboard && typeof navigator.clipboard.writeText === 'function') {
    try {
      await navigator.clipboard.writeText(text);
      return true;
    } catch {
      // Fall back to execCommand below
    }
  }
  try {
    const ta = document.createElement('textarea');
    ta.value = text;
    ta.setAttribute('readonly', '');
    ta.style.position = 'fixed';
    ta.style.top = '-9999px';
    ta.style.left = '-9999px';
    ta.style.opacity = '0';
    document.body.appendChild(ta);
    ta.focus();
    ta.select();
    ta.setSelectionRange(0, text.length);
    const ok = document.execCommand('copy');
    document.body.removeChild(ta);
    return ok;
  } catch {
    return false;
  }
}

export type StreamDensity = 'comfortable' | 'compact';
export type ReaderFontSize = 'sm' | 'md' | 'lg';

const KEY_DENSITY = 'irnas_stream_density';
const KEY_FONT_SIZE = 'irnas_reader_font_size';
const KEY_SEARCH_HISTORY = 'irnas_search_history_v1';

export function readStreamDensity(): StreamDensity {
  try {
    return localStorage.getItem(KEY_DENSITY) === 'compact' ? 'compact' : 'comfortable';
  } catch {
    return 'comfortable';
  }
}

export function saveStreamDensity(density: StreamDensity): void {
  try {
    localStorage.setItem(KEY_DENSITY, density);
  } catch {
    // ignore
  }
}

export function readReaderFontSize(): ReaderFontSize {
  try {
    const v = localStorage.getItem(KEY_FONT_SIZE);
    if (v === 'sm' || v === 'lg') return v;
  } catch {
    // ignore
  }
  return 'md';
}

export function saveReaderFontSize(size: ReaderFontSize): void {
  try {
    localStorage.setItem(KEY_FONT_SIZE, size);
  } catch {
    // ignore
  }
}

export function readSearchHistory(): string[] {
  try {
    const raw = localStorage.getItem(KEY_SEARCH_HISTORY);
    if (!raw) return [];
    const parsed = JSON.parse(raw);
    if (Array.isArray(parsed)) {
      return parsed.filter((x): x is string => typeof x === 'string' && x.trim().length > 0).slice(0, 12);
    }
  } catch {
    // ignore
  }
  return [];
}

export function pushSearchHistory(term: string): string[] {
  const clean = term.trim();
  if (!clean) return readSearchHistory();
  const next = [clean, ...readSearchHistory().filter((x) => x.toLowerCase() !== clean.toLowerCase())].slice(0, 12);
  try {
    localStorage.setItem(KEY_SEARCH_HISTORY, JSON.stringify(next));
  } catch {
    // ignore
  }
  return next;
}

export function removeSearchHistoryItem(term: string): string[] {
  const next = readSearchHistory().filter((x) => x !== term);
  try {
    localStorage.setItem(KEY_SEARCH_HISTORY, JSON.stringify(next));
  } catch {
    // ignore
  }
  return next;
}

export function clearSearchHistory(): string[] {
  try {
    localStorage.removeItem(KEY_SEARCH_HISTORY);
  } catch {
    // ignore
  }
  return [];
}

export function formatReadingEstimate(charCount: number): string {
  const n = Math.max(0, Math.floor(charCount));
  if (n === 0) return '0 字';
  const mins = Math.max(1, Math.round(n / 420));
  return `${n.toLocaleString()} 字 · 约 ${mins} 分钟`;
}

export function formatDateInputValue(date: Date): string {
  const y = date.getFullYear();
  const m = String(date.getMonth() + 1).padStart(2, '0');
  const d = String(date.getDate()).padStart(2, '0');
  return `${y}-${m}-${d}`;
}

export interface EmblemSkin {
  id: string;
  label: string;
  src: string;
}

export const EMBLEM_SKINS: EmblemSkin[] = [
  { id: 'christmas_sphynx', label: '圣诞猫帽', src: '/emblems/christmas_sphynx.png' },
  { id: 'classic', label: '经典修女服', src: '/emblems/classic.png' },
  { id: 'nt22r', label: '晚宴礼服', src: '/emblems/nt22r.png' },
  { id: 'pajamas', label: '兔耳睡衣', src: '/emblems/pajamas.png' },
  { id: 'kimono', label: '紫蓝和服', src: '/emblems/kimono.png' },
  { id: 'cheerleader', label: '大霸星祭', src: '/emblems/cheerleader.png' },
];

const KEY_EMBLEM_SKIN = 'irnas_emblem_skin_v1';

export function readEmblemSkin(): EmblemSkin {
  try {
    const id = localStorage.getItem(KEY_EMBLEM_SKIN);
    const found = EMBLEM_SKINS.find((s) => s.id === id);
    if (found) return found;
  } catch {
    // ignore
  }
  return EMBLEM_SKINS[0];
}

export function applyEmblemFavicon(skin: EmblemSkin): void {
  try {
    const link = document.querySelector<HTMLLinkElement>('link[rel="icon"]');
    if (link) link.href = skin.src;
  } catch {
    // ignore
  }
}

export function cycleEmblemSkin(currentId: string): EmblemSkin {
  const idx = EMBLEM_SKINS.findIndex((s) => s.id === currentId);
  const next = EMBLEM_SKINS[(idx + 1 + EMBLEM_SKINS.length) % EMBLEM_SKINS.length];
  try {
    localStorage.setItem(KEY_EMBLEM_SKIN, next.id);
  } catch {
    // ignore
  }
  applyEmblemFavicon(next);
  return next;
}
