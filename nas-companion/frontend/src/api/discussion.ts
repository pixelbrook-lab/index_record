import type { RecordItem } from './client';
import type { OpenIntent } from './activity';
import type { Page } from './library';

export type DiscussionView = 'members' | 'replies' | 'references' | 'backlinks' | 'all';
export type DiscussionSort = 'default' | 'votes' | 'publish_desc' | 'capture_desc';
export type DiscussionTarget = {
  platform: string;
  platformId: string;
  intent?: OpenIntent;
  terms?: string[];
  view?: DiscussionView;
  article?: boolean;
};
export type OpenDiscussion = (target: DiscussionTarget) => void;

export interface DiscussionNode {
  platform: string;
  platformId: string;
  record: RecordItem | null;
  parentId: string;
  authorName: string;
  authorId: string;
  title: string;
  excerpt: string;
  publishTime: number;
  captureTime: number;
  voteCount: number;
  replyCount: number;
  referenceIds: string[];
  backlinkCount: number;
  floor: number | null;
  partial: boolean;
  state: 'stored' | 'summary' | 'missing';
}

export interface DiscussionPage extends Page<DiscussionNode> {
  topic: {
    platform: string;
    platformId: string;
    title: string;
    record: RecordItem | null;
    memberCount: number;
    summaryCount: number;
    hasDescription: boolean;
    description: string;
  };
  target: DiscussionNode | null;
  branch: DiscussionNode | null;
  ancestors: DiscussionNode[];
  page: number;
  targetIndex: number | null;
  previousId: string | null;
  nextId: string | null;
  partial: boolean;
}

export function discussionPath(
  platform: string,
  platformId: string,
  params: {
    view?: DiscussionView;
    size?: number;
    page?: number;
    query?: string;
    authorId?: string;
    sort?: DiscussionSort;
    locate?: string;
    floor?: string;
    renderTarget?: boolean;
    sinceMillis?: number;
  } = {},
) {
  const search = new URLSearchParams({ platform, platformId, brief: 'true' });
  for (const [key, value] of Object.entries(params)) {
    if (value !== undefined && value !== '') search.set(key, String(value));
  }
  return '/topic?' + search;
}

export function discussionIdentity(platform: string, key: string) {
  return platform === 'twitter' ? key.replace(/^twitter_(tweet|comment)_([1-9][0-9]*)$/, 'twitter_status_$2') : key;
}

export function supportsDirectory(record: Pick<RecordItem, 'platform' | 'platformId' | 'recordType'>) {
  if (record.platform === 'twitter') return /^twitter_(tweet|comment|status)_[1-9][0-9]*$/.test(record.platformId);
  if (record.platform === 'bilibili') {
    return /^bilibili_(video_\d+|opus_\d+_\d+|comment_\d+_\d+_\d+)$/.test(record.platformId);
  }
  if (record.platform === 'zhihu') return ['question', 'answer', 'comment'].includes(record.recordType);
  return ['stage1st', 'nga', 'tieba'].includes(record.platform);
}

const prefix = '#discussion?';
export function currentDiscussion(): DiscussionTarget | null {
  if (!location.hash.startsWith(prefix)) return null;
  const params = new URLSearchParams(location.hash.slice(prefix.length));
  const platform = params.get('platform');
  const platformId = params.get('platformId');
  return platform && platformId && platform.length <= 100 && platformId.length <= 512
    ? { platform, platformId, article: true }
    : null;
}

export function discussionUrl(platform: string, platformId: string) {
  return location.origin + location.pathname + prefix + new URLSearchParams({ platform, platformId });
}
