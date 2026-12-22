import React, { useEffect, useLayoutEffect, useRef, useState } from 'react';
import { ArrowLeft, ArrowRight, BookOpen, CornerUpLeft, Link2, ListTree, Search, X } from 'lucide-react';
import { useRead } from '../api/library';
import {
  discussionIdentity,
  discussionPath,
  discussionUrl,
  type DiscussionNode,
  type DiscussionPage,
  type DiscussionSort,
  type DiscussionTarget,
  type DiscussionView,
  type OpenDiscussion,
} from '../api/discussion';
import { PositionTools } from './ReadingTools';
import { ActivityTools } from './ActivityTools';
import { ArchiveHistory, ArchiveStatus } from './ArchiveHistory';
import { newOpening } from '../api/activity';
import type { RecordItem } from '../api/client';
import { copyTextToClipboard, formatTime, platformDisplayName, safeExternalHref, typeDisplayName } from '../utils/format';
import { Notice, Pages } from './LibraryReader';
import { SafeHtmlBlock } from './SafeHtmlBlock';
import '../styles/discussion.css';

function name(node: DiscussionNode) {
  const floor = node.floor !== null ? `${node.floor} 楼 · ` : '';
  return floor + (node.authorName || '匿名用户');
}

function label(topic: DiscussionPage['topic']) {
  if (topic.platform === 'zhihu' && topic.platformId.startsWith('zhihu_question_')) return '同题回答';
  if (topic.platform === 'bilibili') return '根评目录';
  if (topic.platform === 'twitter') return '对话串';
  return ['nga', 'tieba', 'stage1st'].includes(topic.platform) ? '主题楼层' : '关联记录';
}

export function DiscussionEntry({
  record,
  open,
  terms,
}: {
  record: RecordItem;
  open: OpenDiscussion;
  terms?: string[];
}) {
  const { data } = useRead<DiscussionPage>(discussionPath(record.platform, record.platformId, { size: 1 }));
  const topic = data?.topic;
  const target = data?.target;
  const show = (view: DiscussionView) =>
    open({ platform: record.platform, platformId: record.platformId, terms, view });
  return (
    <section className="discussion-entry">
      <button type="button" className="discussion-launch" onClick={() => show('members')}>
        <ListTree size={17} />
        <span>
          {topic ? label(topic) : '讨论目录'}
          {topic && ` · 已收录 ${topic.memberCount} 条`}
        </span>
        <ArrowRight size={16} />
      </button>
      {!!target?.replyCount && (record.platform === 'bilibili' || record.platform === 'twitter') && (
        <button className="lib-inline" onClick={() => show('replies')}>
          {record.platform === 'bilibili' && record.recordType === 'comment' ? '楼中楼' : '回复'} {target.replyCount}
        </button>
      )}
      {!!target?.referenceIds.length && (
        <button className="lib-inline" onClick={() => show('references')}>
          引用 {target.referenceIds.length}
        </button>
      )}
      {!!target?.backlinkCount && (
        <button className="lib-inline" onClick={() => show('backlinks')}>
          被引用 {target.backlinkCount}
        </button>
      )}
      {topic && !topic.record && <span className="lib-meta">原页未收录</span>}
    </section>
  );
}

type Place = {
  sinceMillis?: number;
  selected: string;
  anchor: string;
  view: DiscussionView;
  page: number | undefined;
  query: string;
  authorId: string;
  sort: DiscussionSort;
  floor: string;
  article: boolean;
};

function place(selected: string, view: DiscussionView = 'members', article = false): Place {
  return {
    selected,
    anchor: selected,
    view,
    article,
    page: undefined,
    query: '',
    authorId: '',
    sort: 'default',
    floor: '',
  };
}

function nodeType(node: DiscussionNode) {
  if (node.state === 'missing') return '目标未收录';
  if (node.state === 'summary') return '仅有摘要';
  if (node.platform === 'zhihu' && node.record?.recordType === 'answer') return '已收录回答';
  return typeDisplayName(node.platform, node.record?.recordType || '');
}

function TopicImage({ src, close }: { src: string; close: () => void }) {
  const ref = useRef<HTMLDialogElement>(null);
  useEffect(() => {
    const d = ref.current!;
    d.showModal();
    return () => d.close();
  }, []);
  return (
    <dialog ref={ref} className="discussion-image" onCancel={close} aria-label="讨论配图">
      <button className="btn-icon" aria-label="关闭配图" onClick={close}>
        <X size={20} />
      </button>
      <img src={src} alt="讨论配图" onClick={close} />
    </dialog>
  );
}

export function DiscussionReader({ seed, close }: { seed: DiscussionTarget; close: () => void }) {
  const { platform } = seed;
  const startId = discussionIdentity(platform, seed.platformId);
  const [current, setCurrent] = useState(() => place(startId, seed.view, !!seed.article));
  const [intent, setIntent] = useState(seed.intent);
  const { selected, anchor, view, page, query, authorId, sort, floor, article } = current;
  const dialog = useRef<HTMLDialogElement>(null);
  const rows = useRef<HTMLDivElement>(null);
  const articlePane = useRef<HTMLElement>(null);
  const stack = useRef<{ state: Place; list: number; article: number }[]>([]);
  const pending = useRef<{ list: number; article: number } | null>(null);
  const [copyStatus, setCopyStatus] = useState('');
  const [picture, setPicture] = useState('');
  const [retry, setRetry] = useState(0);
  const [text, setText] = useState('');
  const [floorText, setFloorText] = useState('');
  const list = useRead<DiscussionPage>(
    discussionPath(platform, anchor, {
      size: 30,
      sinceMillis: current.sinceMillis,
      view,
      page,
      sort,
      query,
      authorId,
      floor,
      locate: page === undefined ? selected : '',
    }),
    retry,
  );
  const reading = useRead<DiscussionPage>(
    discussionPath(platform, selected, {
      size: 1,
      view: 'members',
      locate: selected,
      sort,
      renderTarget: true,
      ...(view === 'members' ? { authorId, query, floor } : {}),
    }),
    retry,
  );
  const topic = reading.data?.topic || list.data?.topic;
  const target = reading.data?.target;
  const branch = reading.data?.branch;
  const record = target?.record;
  const isQuestion = topic?.platformId.startsWith('zhihu_question_');
  const forum = ['tieba', 'stage1st', 'nga'].includes(platform);
  const x = platform === 'twitter';
  const bili = platform === 'bilibili';
  const video = bili && topic?.platformId.startsWith('bilibili_video_');
  const subject = isQuestion ? '问题' : x ? '原帖' : bili ? (video ? '视频' : '动态') : '主帖';
  const mainAuthor = topic?.record?.authorId;
  const owner = topic?.record;
  const head = topic?.title || (topic?.record ? '讨论详情' : '已收录的讨论');
  const selectedRow = bili && view === 'members' && branch?.record ? branch.platformId : selected;
  const isSelectedInList = !!list.data?.items.some((n) => n.platformId === selectedRow);
  const original = x && /^twitter_status_\d+$/.test(selected)
    ? 'https://x.com/i/status/' + selected.slice('twitter_status_'.length)
    : video && topic ? 'https://www.bilibili.com/video/av' + topic.platformId.slice('bilibili_video_'.length)
    : bili && record?.recordType === 'opus' ? safeExternalHref(record.sourceUrl) : null;

  function showPanel(next: boolean) {
    if (next === article) return;
    setIntent(next ? newOpening() : undefined);
    pending.current = {
      list: !article ? rows.current?.scrollTop || 0 : pending.current?.list || 0,
      article: article ? articlePane.current?.scrollTop || 0 : pending.current?.article || 0,
    };
    setCurrent({ ...current, article: next });
  }
  function mark() {
    stack.current.push({
      state: current,
      list: rows.current?.clientHeight ? rows.current.scrollTop : pending.current?.list || 0,
      article: articlePane.current?.clientHeight
        ? articlePane.current.scrollTop
        : pending.current?.article || 0,
    });
    if (stack.current.length > 48) stack.current.shift();
  }
  function move(state: Place, keepList = false, keepArticle = false) {
    mark();
    setIntent(state.article ? newOpening() : undefined);
    const old = stack.current[stack.current.length - 1];
    pending.current = { list: keepList ? old.list : 0, article: keepArticle ? old.article : 0 };
    setCurrent(state);
    setText(state.query);
    setFloorText(state.floor);
    setCopyStatus('');
  }
  function back() {
    const last = stack.current.pop();
    if (!last) {
      close();
      return;
    }
    pending.current = { list: last.list, article: last.article };
    setIntent(undefined);
    setCurrent(last.state);
    setText(last.state.query);
    setFloorText(last.state.floor);
    setCopyStatus('');
  }
  function inspect(key: string) {
    if (key === selected && article) return;
    move({ ...current, selected: key, article: true, page: list.data?.page ?? page }, true, key === selected);
  }
  function directory(next: DiscussionView) {
    move(place(selected, next), false, true);
  }
  function peer(key: string) {
    move({ ...place(key, 'members', true), sort, ...(view === 'members' ? { query, authorId, floor } : {}) });
  }
  function filter(patch: Partial<Place>) {
    move({ ...current, ...patch, page: 0, article: false }, false, true);
  }
  function restore() {
    if (!pending.current || !articlePane.current) return;
    const top = pending.current.article;
    articlePane.current.scrollTop = top;
  }

  useEffect(() => {
    const d = dialog.current!;
    d.showModal();
    return () => d.close();
  }, []);
  useLayoutEffect(() => {
    if (!list.data || !rows.current) return;
    if (pending.current) rows.current.scrollTop = pending.current.list;
    if (page === undefined && view === 'members' && isSelectedInList && !pending.current?.list) {
      const item = rows.current.querySelector<HTMLElement>('[aria-current="true"]');
      if (item) rows.current.scrollTop = Math.max(0, item.offsetTop - rows.current.clientHeight / 3);
    }
  }, [list.data, current, selectedRow]);
  useLayoutEffect(() => {
    restore();
  }, [reading.data, current]);

  const tabs: [DiscussionView, string][] = [
    ['members', topic ? label(topic) : '讨论目录'],
    ['all', '全部内容'],
  ];
  if (view === 'replies') tabs.push(['replies', '下级回复']);
  if (view === 'references') tabs.push(['references', '引用来源']);
  if (view === 'backlinks') tabs.push(['backlinks', '被引用']);
  const changePage = (n: number) => move({ ...current, page: n, article: false }, false, true);
  const selectedAuthor = target?.authorId;
  const targeted = !['members', 'all'].includes(view);
  const origin = list.data?.target;
  const replyPath = reading.data?.ancestors.filter((n) => n.platformId !== branch?.platformId) ?? [];
  const title = record?.title && record.title !== head && record.recordType !== 'comment' ? record.title : '';
  const pageControls = list.data && (
    <Pages page={list.data.page} size={list.data.size} total={list.data.total} change={changePage} />
  );
  const error = reading.error || list.error;
  return (
    <dialog
      ref={dialog}
      className="lib-dialog discussion"
      aria-label="讨论目录"
      onCancel={(e) => {
        e.preventDefault();
        back();
      }}
    >
      <div className="lib-dialog-top">
        {stack.current.length > 0 && (
          <button className="btn-icon" aria-label="返回上一步" onClick={back}>
            <ArrowLeft size={18} />
          </button>
        )}
        <strong>
          {platformDisplayName(platform)} · {isQuestion ? '问题与回答' : forum ? '主题与楼层' : x ? '对话串' : bili ? subject + '与评论' : '讨论目录'}
        </strong>
        <button
          className="lib-inline"
          onClick={async () =>
            setCopyStatus(
              (await copyTextToClipboard(discussionUrl(platform, selected))) ? '已复制' : '复制失败',
            )
          }
        >
          <Link2 size={14} />
          {copyStatus || '复制定位链接'}
        </button>
        <button type="button" className="btn-icon" aria-label="关闭目录" onClick={close}>
          <X size={18} />
        </button>
      </div>
      {error && (
        <div className="discussion-error" role="alert">
          {error}
          <button className="btn" onClick={() => setRetry((n) => n + 1)}>
            重试
          </button>
        </div>
      )}
      <div className="discussion-head">
        <h2>{head}</h2>
        {topic && (
          <div className="lib-actions">
            <ActivityTools key={selected} record={{platform, platformId:selected}} topicId={topic.platformId}
              intent={article && record ? intent : undefined} open={item => inspect(item.platformId)}/>
            <span>
              {topic.memberCount} {isQuestion ? '篇已收录回答' : forum ? '个已收录楼层' : bili ? '组评论' : '条已收录内容'}
            </span>
            {topic.summaryCount > 0 && <span>{topic.summaryCount} 篇仅有摘要</span>}
            {!owner ? (
              <span>原页未收录，按已存记录整理</span>
            ) : (
              selected !== topic.platformId && (
                <button className="lib-inline" onClick={() => inspect(topic.platformId)}>
                  <BookOpen size={14} />
                  查看{subject}
                </button>
              )
            )}
          </div>
        )}
        {topic && <PositionTools
        key={platform + ':' + topic.platformId} platform={platform} topicId={topic.platformId}
        target={target} reading={article && !!record} since={current.sinceMillis}
        jump={(key) => move(place(key, 'members', true))}
        filter={(sinceMillis) => move({...place(selected, 'all'), page:0, sinceMillis, sort:'capture_desc'})}
        />}
      </div>
      <div className="discussion-switch" role="group" aria-label="切换目录或正文">
        <button className="lib-tab" aria-pressed={!article} onClick={() => showPanel(false)}>
          目录
        </button>
        <button className="lib-tab" aria-pressed={article} onClick={() => showPanel(true)}>
          正文
        </button>
      </div>
      <div className={'discussion-body ' + (article ? 'show-reading' : 'show-list')}>
        <aside aria-label="讨论列表">
          <div className="discussion-tools">
            <div className="lib-actions">
              {tabs.map(([id, title]) => (
                <button
                  key={id}
                  className={'pill-btn' + (id === view ? ' active' : '')}
                  aria-pressed={id === view}
                  onClick={() => directory(id)}
                >
                  {title}
                </button>
              ))}
            </div>
            {targeted && origin && (
              <button className="lib-path" onClick={() => inspect(anchor)}>
                <CornerUpLeft size={13} /> {name(origin)} · {origin.excerpt.slice(0, 36) || '查看起始记录'}
              </button>
            )}
            <form
              className="discussion-query"
              onSubmit={(e) => {
                e.preventDefault();
                filter({ query: text.trim(), floor: floorText });
              }}
            >
              <input
                className="lib-input"
                type="search"
                placeholder={view === 'all' ? '搜索整个主题' : '搜索当前列表'}
                aria-label="讨论内搜索"
                maxLength={256}
                value={text}
                onChange={(e) => setText(e.target.value)}
              />
              {forum && (
                <input
                  type="number"
                  className="lib-input"
                  min={0}
                  max={2147483647}
                  value={floorText}
                  aria-label="原帖楼层"
                  placeholder="楼号"
                  onChange={(e) => setFloorText(e.target.value)}
                />
              )}
              <button className="btn-icon" type="submit" aria-label="提交讨论筛选">
                <Search size={16} />
              </button>
            </form>
            <div className="lib-actions">
              <select
                className="lib-input"
                value={sort}
                aria-label="讨论排序"
                onChange={(e) => filter({ sort: e.target.value as DiscussionSort })}
              >
                <option value="default">
                  {view === 'references'
                    ? '引用顺序'
                    : isQuestion && view === 'members'
                      ? '赞同优先'
                      : forum
                        ? '原帖楼层'
                        : '发布顺序'}
                </option>
                {!(isQuestion && view === 'members') && <option value="votes">赞同优先</option>}
                <option value="publish_desc">最新发布</option>
                <option value="capture_desc">最近收录</option>
              </select>
              {mainAuthor && (forum || x) && (
                <button
                  className={'pill-btn' + (authorId === mainAuthor ? ' active' : '')}
                  onClick={() => filter({ authorId: authorId === mainAuthor ? '' : mainAuthor })}
                >
                  {x ? '只看原帖作者' : '只看楼主'}
                </button>
              )}
              {selectedAuthor && (selectedAuthor !== mainAuthor || bili) && (
                <button
                  className={'pill-btn' + (authorId === selectedAuthor ? ' active' : '')}
                  onClick={() => filter({ authorId: authorId === selectedAuthor ? '' : selectedAuthor })}
                >
                  {x || bili ? '只看当前作者' : '只看此人'}
                </button>
              )}
              {(query || authorId || floor) && (
                <button className="lib-inline" onClick={() => filter({ query: '', authorId: '', floor: '' })}>
                  清除筛选
                </button>
              )}
            </div>
          </div>
          <div className="discussion-list" ref={rows} aria-busy={!list.data && !list.error}>
            {!list.error && !list.data && <Notice />}
            {list.data?.total === 0 && (
              <Notice>{query || authorId || floor ? '没有符合条件的内容' : '尚未收录这部分内容'}</Notice>
            )}
            {list.data?.items.map((node) => (
              <button
                key={node.platformId}
                className="discussion-row"
                disabled={!node.record}
                aria-current={node.platformId === selectedRow}
                onClick={() => inspect(node.platformId)}
              >
                <span>
                  <b>{node.state === 'missing' ? '引用楼层未收录' : name(node)}</b>
                  <small>{node.platformId === selected ? '当前' : node.platformId === selectedRow ? '所属根评' : nodeType(node)}</small>
                </span>
                <span className="discussion-excerpt">
                  {node.excerpt || node.title || (node.state === 'missing' ? node.platformId : '图片或附件')}
                </span>
                <small>
                  {node.publishTime || node.captureTime ? formatTime(node.publishTime || node.captureTime) : ''}
                  {node.voteCount > 0 && ` · ${node.voteCount} 赞同`}
                  {!!node.replyCount && ` · ${node.replyCount} 回复`}
                  {!!node.referenceIds.length && ` · 引用 ${node.referenceIds.length}`}
                  {!!node.backlinkCount && ` · 被引用 ${node.backlinkCount}`}
                  {node.partial && node.record ? ' · 路径不全' : ''}
                </small>
              </button>
            ))}
          </div>
          {pageControls}
        </aside>
        <section aria-label="当前正文" className="discussion-article" ref={articlePane}>
          {!reading.data && !reading.error && <Notice />}
          {reading.data && !record && (
            <Notice>
              {target?.state === 'summary'
                ? target.excerpt || '仅收录摘要'
                : '原页未收录，请从目录选择已收录的记录。'}
            </Notice>
          )}
          {target && record && (
            <>
              <div className="discussion-context">
                {branch?.record &&
                  branch.platformId !== selected &&
                  branch.platformId !== topic?.platformId && (
                    <button className="lib-inline" onClick={() => inspect(branch.platformId)}>
                      回到{name(branch)}的{isQuestion ? '回答' : bili ? '根评论' : '内容'}
                    </button>
                  )}
                {branch?.state === 'missing' && bili && <div className="lib-meta">根评论未收录</div>}
                {replyPath.length > 3 && (
                  <details key={selected}>
                    <summary>另有 {replyPath.length - 3} 条上级回复</summary>
                    {replyPath.slice(0, -3).map((n) => (
                      <button key={n.platformId} className="lib-path" onClick={() => inspect(n.platformId)}>
                        <CornerUpLeft size={13} /> {name(n)} · {n.excerpt.slice(0, 65)}
                      </button>
                    ))}
                  </details>
                )}
                {replyPath.slice(-3).map((n) => (
                  <button key={n.platformId} className="lib-path" onClick={() => inspect(n.platformId)}>
                    <CornerUpLeft size={13} /> {name(n)} · {n.excerpt.slice(0, 65)}
                  </button>
                ))}
                {target.partial && <div className="lib-meta">上级未完整收录，仅展示可确认的关联。</div>}
              </div>
              {title && <h3>{title}</h3>}
              <div className="lib-row-head">
                <strong>{name(target)}</strong>
                <span>
                  {nodeType(target)} · {formatTime(target.publishTime || target.captureTime)}
                </span>
              </div>
              <div className="lib-actions discussion-links">
                <ArchiveHistory key={record.id} record={record} selectRef={inspect}/>
                <ArchiveStatus record={record}/>
                <button className="pill-btn" onClick={() => directory('replies')}>
                  {bili && record.recordType === 'comment' ? '查看楼中楼' : '查看回复'} {target.replyCount}
                </button>
                {!!target.referenceIds.length && (
                  <button className="pill-btn" onClick={() => directory('references')}>
                    引用来源 {target.referenceIds.length}
                  </button>
                )}
                {!!target.backlinkCount && (
                  <button className="pill-btn" onClick={() => directory('backlinks')}>
                    被引用 {target.backlinkCount}
                  </button>
                )}
                {original && (
                  <a className="lib-inline" href={original} target="_blank" rel="noopener noreferrer">打开原站</a>
                )}
                {selected !== startId && (
                  <button className="lib-inline" onClick={() => move(place(startId, 'members', true))}>
                    返回起点
                  </button>
                )}
              </div>
              {record.safeHtml ? (
                <SafeHtmlBlock
                  html={record.safeHtml}
                  className="article-body font-md"
                  highlightTerms={query ? [query] : seed.terms}
                  onImageClick={(src) => {
                    if (src.startsWith('/api/v1/media/')) setPicture(src);
                  }}
                  onHighlightsReady={restore}
                />
              ) : (
                <p className="lib-text">{record.plainText || (isQuestion ? '问题正文未收录' : '暂无正文')}</p>
              )}
              {!!record.media?.length && (
                <div className="lib-actions">
                  {record.media
                    .filter((m) => m.status === 'DONE')
                    .map((m) => (
                      <button className="lib-inline" key={m.media_id} onClick={() => setPicture(m.orig_url)}>
                        <img className="lib-mini" loading="lazy" src={m.thumb_url} alt="已归档配图" />
                      </button>
                    ))}
                </div>
              )}
              {reading.data?.targetIndex != null && (
                <nav className="discussion-peers" aria-label="相邻记录">
                  <button
                    className="lib-inline"
                    disabled={!reading.data.previousId}
                    onClick={() => peer(reading.data!.previousId!)}
                  >
                    <ArrowLeft size={14} />
                    上一{isQuestion ? '篇' : '条'}
                  </button>
                  <button className="lib-inline" onClick={() => directory('members')}>
                    返回目录
                  </button>
                  <button
                    className="lib-inline"
                    disabled={!reading.data.nextId}
                    onClick={() => peer(reading.data!.nextId!)}
                  >
                    下一{isQuestion ? '篇' : '条'}
                    <ArrowRight size={14} />
                  </button>
                </nav>
              )}
            </>
          )}
        </section>
      </div>
      {picture && <TopicImage src={picture} close={() => setPicture('')} />}
    </dialog>
  );
}
