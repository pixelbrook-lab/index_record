import { lib } from './library';

export interface ArchiveScope {
  archiveId: string;
  archiveGeneration: number;
}
export interface OpenIntent {
  eventId: string;
  openedAt: number;
}
export type FocusScope = 'followed' | 'repeated' | 'muted';
export type FocusState = 'followed' | 'muted' | 'default';
export type Visibility = 'visible' | 'deleted' | 'unavailable' | 'unknown';

export interface TopicItem {
  id: number | null;
  platform: string;
  topicId: string;
  platformId: string;
  title: string;
  changedAt: number;
  state: FocusState;
  lastOpenedAt: number;
  sessions: number;
  days: number;
  newCount: number;
  lateCount: number;
  stored: boolean;
  visibility: Visibility;
}

export interface TopicChange {
  id: number;
  platform: string;
  platformId: string;
  topicId: string;
  title: string;
  excerpt: string;
  author: string;
  floor: number | null;
  captureTime: number;
  publishTime: number;
  kind: 'new' | 'late';
  visibility: Visibility;
}

export type FocusResponse = ArchiveScope & { item: TopicItem };

export function archiveHeaders(guard: ArchiveScope) {
  return {
    'X-Archive-Id': guard.archiveId,
    'X-Archive-Min-Generation': String(guard.archiveGeneration),
  };
}

export function putActivity<T>(route: string, payload: unknown, guard: ArchiveScope) {
  return lib<T>(route, {
    method: 'PUT',
    headers: { 'Content-Type': 'application/json', ...archiveHeaders(guard) },
    body: JSON.stringify(payload),
  });
}

// Mint a key at the user's action, never during fetch/render. crypto.randomUUID
// is unavailable on plain HTTP LAN origins; getRandomValues works there too.
export function newOpening(): OpenIntent {
  const bytes = crypto.getRandomValues(new Uint8Array(16));
  bytes[6] = (bytes[6] & 15) | 64;
  bytes[8] = (bytes[8] & 63) | 128;
  const hex = Array.from(bytes, (n) => n.toString(16).padStart(2, '0')).join('');
  const eventId = [hex.slice(0, 8), hex.slice(8, 12), hex.slice(12, 16), hex.slice(16, 20), hex.slice(20)].join('-');
  return { eventId, openedAt: Date.now() };
}

export function stateText(status?: Visibility) {
  if (status === 'deleted') return '原站提示已删除';
  if (status === 'unavailable') return '原站当时不可见';
  return '';
}
