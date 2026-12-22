export type RecordSortMode = 'capture_desc' | 'capture_asc' | 'publish_desc' | 'publish_asc' | 'images_desc' | 'length_desc';
export type SearchSortMode = 'relevance' | 'capture_desc' | 'capture_asc' | 'publish_desc';
export type GallerySortMode = 'capture_desc' | 'capture_asc' | 'size_desc';

export interface MediaItem {
  media_id: number;
  url: string;
  sha256: string;
  ext: string;
  status: string;
  width?: number;
  height?: number;
  ocr_text?: string;
  orig_url: string;
  thumb_url: string;
}

export interface RecordItem {
  id: number;
  clientRecordId?: number;
  platform: string;
  recordType: string;
  sourceApp?: string | null;
  platformId: string;
  title: string;
  content: string;
  contentFormat: string;
  authorId: string;
  authorName: string;
  authorAvatar?: string;
  authorAvatarProxy?: string;
  sourceUrl: string;
  parentId: string;
  publishTime: number;
  captureTime: number;
  extraMetadata: string;
  plainText?: string;
  plainSnippet?: string;
  charCount?: number;
  imageCount: number;
  isPrimary: boolean;
  isStarred: boolean;
  tags?: string[];
  media?: MediaItem[];
  safeHtml?: string;
  cleanMarkdown?: string;
  children?: RecordItem[];
}

export interface SearchHitItem {
  thread?: { rootId:number;topicId?:string;rooted:boolean;title:string;matches:{id:number;platformId:string;author:string;text:string;sources:string[]}[] };
  record: RecordItem;
  rrfScore: number;
  sources: string[];
  textExactSnippet?: string | null;
  textSemanticSnippet?: string | null;
  textSimilarity?: number | null;
  matchedOcrItems: { image_url: string; thumb_url: string; orig_url?: string; snippet: string }[];
  matchedVisualItems: { image_url: string; thumb_url: string; orig_url?: string; similarity: number }[];
}

export interface SearchResponse {
  matchedCount?:number;
  windowFull?:boolean;
  groupingPending?:boolean;
  query: string;
  highlight_terms: string[];
  used_vector_search: boolean;
  latency_ms?: number;
  embedding_provider?: string;
  embedding_model?: string;
  vector_dimensions?: number;
  sort?: SearchSortMode;
  offset?: number;
  route_counts?: Record<string, number>;
  results: SearchHitItem[];
  total: number;
  error_message?: string | null;
}

export interface SnapshotSummary {
  id: number;
  key: string;
  captureTime: number;
  legacy: boolean;
  title: string;
  preview: string;
  charCount: number;
}

export interface RecordDetailResponse {
  record: RecordItem;
  relatedParent: RecordItem | null;
  commentTree: RecordItem[];
  commentsCount: number;
  snapshots: SnapshotSummary[];
}

export interface GalleryItem {
  mediaId: number;
  recordId: number;
  platform: string;
  recordType: string;
  title: string;
  authorName: string;
  captureTime: number;
  width: number;
  height: number;
  status: string;
  ocrText: string;
  origUrl: string;
  thumbUrl: string;
}

export interface PlatformsSummary {
  total: number;
  starred: number;
  withImages: number;
  platforms: { platform: string; count: number; primaryCount: number }[];
  types: { platform: string; recordType: string; key: string; count: number }[];
}

export interface LastSyncInfo {
  device_name?: string;
  protocol_version?: number | string | null;
  records_received?: number;
  records_inserted?: number;
  records_merged?: number;
  snapshots_inserted?: number;
  snapshots_received?: number | null;
  snapshots_skipped?: number | null;
  snapshots_rejected?: number | null;
  created_at?: number;
  [key: string]: unknown;
}

export interface HealthReport {
  uptime_seconds: number;
  checks: { id: string; label: string; status: 'ok' | 'warn' | 'error' | 'idle'; detail: string }[];
  queues: {
    paused: { media: boolean; ocr: boolean; vector: boolean };
    ingest: { archive_id?: string; records: number; snapshots: number; last_sync: LastSyncInfo | null };
    media: { total: number; done: number; pending: number; failed: number; gone: number; bytes: number };
    ocr: { done: number; pending: number; failed: number };
    vector: {
      done: number;
      pending: number;
      failed: number;
      vision: { done: number; pending: number; failed?: number };
      active_index: {
        engine: string;
        text: { fingerprint: string; dimensions: number; count: number };
        vision: { fingerprint: string; dimensions: number; count: number };
        shadow_rebuild: { active: boolean; kind: string; target_fingerprint: string; processed: number; total: number; last_error: string };
      };
    };
  };
  circuit_breakers: { host: string; remaining_seconds: number; reason: string }[];
  storage: {
    total_data_bytes: number;
    breakdown: Record<string, number>;
    disk_total_bytes: number;
    disk_free_bytes: number;
    backups: { name: string; size: number; modified_at: number }[];
    by_platform: { platform: string; count: number; primary_count: number; text_bytes: number }[];
  };
  alerts: { timestamp: number; level: string; component: string; message: string }[];
}

export interface ApiTokenRow {
  id: number;
  name: string;
  token_prefix: string;
  created_at: number;
  last_used_at: number;
  revoked_at: number;
}

class ApiError extends Error {
  status: number;
  constructor(status: number, message: string) {
    super(message);
    this.status = status;
  }
}

export async function request<T>(path: string, init?: RequestInit): Promise<T> {
  const resp = await fetch(path, {
    credentials: 'same-origin',
    ...init,
    headers: {
      ...(init?.body instanceof FormData ? {} : { 'Content-Type': 'application/json' }),
      ...(init?.headers || {}),
    },
  });
  if (!resp.ok) {
    let msg = `请求失败 (HTTP ${resp.status})`;
    try {
      const body = await resp.json();
      if (body?.detail) msg = String(body.detail);
    } catch {
      // ignore
    }
    throw new ApiError(resp.status, msg);
  }
  return resp.json() as Promise<T>;
}

export const api = {
  authStatus: () => request<{ initialized: boolean; authenticated: boolean }>('/api/v1/auth/status'),
  setup: (password: string) => request<{ ok: boolean }>('/api/v1/auth/setup', { method: 'POST', body: JSON.stringify({ password }) }),
  login: (password: string) => request<{ ok: boolean }>('/api/v1/auth/login', { method: 'POST', body: JSON.stringify({ password }) }),
  logout: () => request<{ ok: boolean }>('/api/v1/auth/logout', { method: 'POST' }),
  changePassword: (current_password: string, new_password: string) =>
    request<{ ok: boolean }>('/api/v1/auth/change-password', {
      method: 'POST',
      body: JSON.stringify({ current_password, new_password }),
    }),
  listTokens: () => request<{ tokens: ApiTokenRow[] }>('/api/v1/auth/tokens'),
  createToken: (name: string) =>
    request<{ id: number; name: string; token_prefix: string; token: string; created_at: number }>('/api/v1/auth/tokens', {
      method: 'POST',
      body: JSON.stringify({ name }),
    }),
  revokeToken: (id: number) => request<{ ok: boolean }>(`/api/v1/auth/tokens/${id}`, { method: 'DELETE' }),

  platforms: () => request<PlatformsSummary>('/api/v1/platforms'),
  tags: () => request<{ tags: { name: string; count: number }[] }>('/api/v1/tags'),
  records: (params: Record<string, string | number | boolean | undefined>, signal?: AbortSignal) => {
    const qs = new URLSearchParams();
    Object.entries(params).forEach(([k, v]) => {
      if (v !== undefined && v !== '') qs.set(k, String(v));
    });
    return request<{ total: number; offset: number; limit: number; sort?: RecordSortMode; items: RecordItem[] }>(
      `/api/v1/records?${qs}`,
      { signal }
    );
  },
  recordDetail: (id: number, signal?: AbortSignal) => request<RecordDetailResponse>(`/api/v1/records/${id}`, { signal }),
  recordDiff: (id: number, fromId: number, toId: number) =>
    request<{
      from: { id: number; captureTime: number };
      to: { id: number; captureTime: number };
      diff: { added_lines: number; removed_lines: number; changed: boolean; lines: { type: string; old: string; new: string }[] };
    }>(`/api/v1/records/${id}/diff?from_snapshot=${fromId}&to_snapshot=${toId}`),
  bookmark: (id: number, starred: boolean) =>
    request<{ ok: boolean; isStarred: boolean }>(`/api/v1/records/${id}/bookmark`, {
      method: 'POST',
      body: JSON.stringify({ starred }),
    }),
  setTags: (id: number, tags: string[]) =>
    request<{ ok: boolean; tags: string[] }>(`/api/v1/records/${id}/tags`, {
      method: 'PUT',
      body: JSON.stringify({ tags }),
    }),
  gallery: (
    params: {
      platform?: string;
      only_archived?: boolean;
      only_with_ocr?: boolean;
      q?: string;
      sort?: GallerySortMode;
      offset?: number;
      limit?: number;
    },
    signal?: AbortSignal
  ) => {
    const qs = new URLSearchParams();
    if (params.platform) qs.set('platform', params.platform);
    if (params.only_archived) qs.set('only_archived', 'true');
    if (params.only_with_ocr) qs.set('only_with_ocr', 'true');
    if (params.q && params.q.trim()) qs.set('q', params.q.trim());
    if (params.sort) qs.set('sort', params.sort);
    if (params.offset) qs.set('offset', String(params.offset));
    if (params.limit) qs.set('limit', String(params.limit));
    return request<{ total: number; items: GalleryItem[] }>(`/api/v1/gallery?${qs}`, { signal });
  },
  search: (
    payload: {
      query: string;
      sources: string[];
      limit?: number;
      offset?: number;
      webPage?: boolean;
      groupThreads?: boolean;
      groupTopics?: boolean;
      platforms?: string[];
      types?: string[];
      startMillis?: number;
      endMillis?: number;
      onlyPrimary?: boolean;
      onlyWithImages?: boolean;
      onlyStarred?: boolean;
      tag?: string;
      author?: string;
      sort?: SearchSortMode;
    },
    signal?: AbortSignal
  ) => request<SearchResponse>('/api/v1/search', { method: 'POST', body: JSON.stringify(payload), signal }),

  adminSettings: () =>
    request<{ settings: Record<string, any>; vector_index: Record<string, any>; ocr_engine: Record<string, any> }>(
      '/api/v1/admin/settings'
    ),
  updateAdminSettings: (patch: Record<string, any>) =>
    request<{
      ok: boolean;
      settings: Record<string, any>;
      embeddingChanged: boolean;
      visionChanged?: boolean;
      visionRequeued?: number;
      shadowRebuildStarted: boolean;
    }>('/api/v1/admin/settings', { method: 'PUT', body: JSON.stringify(patch) }),
  testModel: (payload: Record<string, any>) =>
    request<{ ok: boolean; dimensions: number; latency_ms: number; message: string; error?: string }>(
      '/api/v1/admin/models/test',
      { method: 'POST', body: JSON.stringify(payload) }
    ),
  rebuildIndex: (scope: 'fts' | 'vector_shadow' | 'all') =>
    request<{ ok: boolean; fts?: Record<string, number>; vector_shadow?: { started: boolean; message: string } }>(
      '/api/v1/admin/index/rebuild',
      { method: 'POST', body: JSON.stringify({ scope }) }
    ),
  health: (signal?: AbortSignal) => request<HealthReport>('/api/v1/admin/health', { signal }),
  queueAction: (action: 'pause' | 'resume' | 'retry-failed', queue: 'all' | 'media' | 'ocr' | 'vector') =>
    request<Record<string, any>>(`/api/v1/admin/queues/${action}`, {
      method: 'POST',
      body: JSON.stringify({ queue }),
    }),
  backupNow: () => request<{ ok: boolean; filename: string; size: number }>('/api/v1/admin/backup/now', { method: 'POST' }),
  importZip: (file: File) => {
    const fd = new FormData();
    fd.append('file', file);
    return request<Record<string, any>>('/api/v1/import/zip', { method: 'POST', body: fd });
  },
};
