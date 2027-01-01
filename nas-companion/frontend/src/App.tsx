import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  ArrowUp,
  LayoutList,
  Menu,
  Moon,
  Rows3,
  Search,
  SlidersHorizontal,
  Sun,
  User,
  X,
} from 'lucide-react';
import {
  api,
  type PlatformsSummary,
  type RecordItem,
  type RecordSortMode,
  type SearchHitItem,
  type SearchResponse,
  type SearchSortMode,
} from './api/client';
import { LibraryDesk,SaveFolder } from './components/LibraryDesk';
import { LibraryReader,Pages } from './components/LibraryReader';
import type { Reader,Tab } from './api/library';
import { newOpening, type OpenIntent } from './api/activity';
import './styles/library.css';
import { DiscussionReader } from './components/DiscussionReader';
import { currentDiscussion, type DiscussionTarget } from './api/discussion';
import { AuthGate } from './components/AuthGate';
import { CommandSearchModal, type ActiveSearchQuery } from './components/CommandSearchModal';
import { warmOnIntent } from './api/warmup';
import { ControlCenter } from './components/ControlCenter';
import { GalleryView, LightboxDialog, type LightboxSlide } from './components/GalleryView';
import { RecordCard } from './components/RecordCard';
import { RecordDetailPane, type RecordMutationPatch } from './components/RecordDetailPane';
import type { PassageTarget } from './components/PassageTools';
import { Sidebar, type NavView } from './components/Sidebar';
import {
  applyThemeChoice,
  clearSearchHistory,
  formatDateInputValue,
  getResolvedRenderedScheme,
  platformDisplayName,
  pushSearchHistory,
  readSearchHistory,
  readStoredTheme,
  readStreamDensity,
  removeSearchHistoryItem,
  saveStreamDensity,
  type StreamDensity,
  toggleComfortTheme,
  typeDisplayName,
} from './utils/format';

const ALL_SEARCH_SOURCES = ['TEXT_EXACT', 'TEXT_SEMANTIC', 'OCR_EXACT', 'IMAGE_VISUAL'];

const SEARCH_SOURCE_LABELS: Record<string, string> = {
  TEXT_EXACT: '正文',
  TEXT_SEMANTIC: '语义',
  OCR_EXACT: 'OCR',
  IMAGE_VISUAL: '搜图',
};

const EMPTY_SEARCH: ActiveSearchQuery = {
  query: '',
  sources: ALL_SEARCH_SOURCES,
  platforms: [],
  startDate: '',
  endDate: '',
  onlyPrimary: false,
  onlyWithImages: false,
  onlyStarred: false,
  author: '',
  sort: 'relevance',
};

function hasActiveSearchFilters(q: ActiveSearchQuery): boolean {
  return (
    q.platforms.length > 0 ||
    Boolean(q.author.trim()) ||
    Boolean(q.startDate || q.endDate) ||
    q.onlyPrimary ||
    q.onlyWithImages ||
    q.onlyStarred ||
    q.sources.length < ALL_SEARCH_SOURCES.length
  );
}

const STREAM_SORT_LABELS: Record<RecordSortMode, string> = {
  capture_desc: '最近捕获',
  capture_asc: '最早捕获',
  publish_desc: '最新发布',
  publish_asc: '最早发布',
  images_desc: '配图最多',
  length_desc: '长文优先',
};

const SEARCH_SORT_LABELS: Record<SearchSortMode, string> = {
  relevance: '相关度优先',
  capture_desc: '最新捕获',
  publish_desc: '最新发布',
  capture_asc: '最早捕获',
};

function parseDateBoundary(dateStr: string, endOfDay: boolean): number | undefined {
  if (!dateStr) return undefined;
  const ts = new Date(`${dateStr}T${endOfDay ? '23:59:59.999' : '00:00:00'}`).getTime();
  return Number.isFinite(ts) ? ts : undefined;
}

export const App: React.FC = () => {
  const [authState, setAuthState] = useState<{ checked: boolean; initialized: boolean; authenticated: boolean }>({
    checked: false,
    initialized: true,
    authenticated: false,
  });

  const [sidebarCollapsed, setSidebarCollapsed] = useState(false);
  const [mobileMenuOpen, setMobileMenuOpen] = useState(false);
  const [activeView, setActiveView] = useState<NavView>('stream');
  const [reader, setReader] = useState<Reader|null>(null);
  function read(target: Reader | null) {
    setReader(target?.type === 'thread' ? { ...target, intent: newOpening() } : target);
  }
  const [libraryTab,setLibraryTab] = useState<Tab>('calendar');
  const [pictureSeed,seed] = useState<number>();
  const [grouped,setGrouped] = useState<'thread'|'topic'|'single'>('thread');
  const [discussion, setDiscussion] = useState<DiscussionTarget | null>(currentDiscussion);
  function showDiscussion(target: DiscussionTarget) {
    setDiscussion(target.article ? { ...target, intent: newOpening() } : target);
  }
  useEffect(()=>{
    const follow = () => setDiscussion(currentDiscussion());
    window.addEventListener('hashchange', follow);
    return () => window.removeEventListener('hashchange', follow);
  },[]);
  function closeDiscussion(){
    setDiscussion(null);
    if(currentDiscussion()) history.replaceState(history.state,'',location.pathname+location.search);
  }
  const [resultPage,setResultPage] = useState(0);
  const pageSize=40;
  function showTab(tab:Tab, media?:number){
    setMobileShowDetail(false);setFocusReading(false);setLibraryTab(tab);
    seed(media);setLightboxOpen(false);
    setActiveView(['calendar','versions','pictures','stats','annual'].includes(tab)?'time':
                  ['reading','folders','links','projects','collections'].includes(tab)?'shelf':'manage');
  }
  const [focusReading, setFocusReading] = useState(false);

  // Stream filters & sorting
  const [selectedPlatform, setSelectedPlatform] = useState<string | null>(null);
  const [selectedRecordType, setSelectedRecordType] = useState<string | null>(null);
  const [onlyStarred, setOnlyStarred] = useState(false);
  const [selectedTag, setSelectedTag] = useState<string | null>(null);
  const [authorFilter, setAuthorFilter] = useState<string>('');
  const [onlyPrimary, setOnlyPrimary] = useState(true);
  const [onlyWithImages, setOnlyWithImages] = useState(false);
  const [streamSort, setStreamSort] = useState<RecordSortMode>('capture_desc');
  const [streamStartDate, setStreamStartDate] = useState('');
  const [streamEndDate, setStreamEndDate] = useState('');
  const [showAdvFilters, setShowAdvFilters] = useState(false);
  const [density, setDensity] = useState<StreamDensity>(() => readStreamDensity());

  // Data
  const [summary, setSummary] = useState<PlatformsSummary | null>(null);
  const [tags, setTags] = useState<{ name: string; count: number }[]>([]);
  const [records, setRecords] = useState<RecordItem[]>([]);
  const [recordsTotal, setRecordsTotal] = useState(0);
  const [listLoading, setListLoading] = useState(false);
  const [listError, setListError] = useState<string | null>(null);
  const [a11yAnnouncement, setA11yAnnouncement] = useState('');

  // Search mode
  const [quickSearchInput, setQuickSearchInput] = useState('');
  const [searchModalOpen, setSearchModalOpen] = useState(false);
  const [activeSearch, setActiveSearch] = useState<ActiveSearchQuery>(EMPTY_SEARCH);
  const [searchHits, setSearchHits] = useState<SearchHitItem[] | null>(null);
  const [searchMeta, setSearchMeta] = useState<Omit<SearchResponse, 'results'> | null>(null);
  const [searchSourceFilter, setSearchSourceFilter] = useState<string>('ALL');
  const [searchHighlightTerms, setSearchHighlightTerms] = useState<string[]>([]);
  const [searchError, setSearchError] = useState<string | null>(null);
  const [searchHistory, setSearchHistory] = useState<string[]>(() => readSearchHistory());

  // Detail & Lightbox
  const [selectedRecordId, setSelectedRecordId] = useState<number | null>(null);
  const [opened, setOpened] = useState<{id: number; intent: OpenIntent; passage?: PassageTarget}>();
  const openRecord = useCallback((id: number, passage?: PassageTarget) => {
    setOpened({ id, intent: newOpening(), passage });
    setSelectedRecordId(id);
  }, []);
  const [mobileShowDetail, setMobileShowDetail] = useState(false);
  const [lightboxSlides, setLightboxSlides] = useState<LightboxSlide[]>([]);
  const [lightboxIndex, setLightboxIndex] = useState(0);
  const [lightboxOpen, setLightboxOpen] = useState(false);
  const [renderedDark, setRenderedDark] = useState(() => getResolvedRenderedScheme() === 'dark');
  const [showScrollTop, setShowScrollTop] = useState(false);

  // Refs for race-condition protection, scroll-to-top, infinite scroll, and quick search focus
  const streamListRef = useRef<HTMLDivElement>(null);
  const loadMoreSentinelRef = useRef<HTMLDivElement>(null);
  const quickSearchInputRef = useRef<HTMLInputElement>(null);
  const streamAbortRef = useRef<AbortController | null>(null);
  const streamReqSeqRef = useRef(0);
  const searchAbortRef = useRef<AbortController | null>(null);
  const searchReqSeqRef = useRef(0);
  const selectedRecordIdRef = useRef<number | null>(null);
  selectedRecordIdRef.current = selectedRecordId;
  const preservedJumpRecordIdRef = useRef<number | null>(null);

  const refreshAuth = useCallback(async () => {
    try {
      const st = await api.authStatus();
      setAuthState({ checked: true, initialized: st.initialized, authenticated: st.authenticated });
    } catch {
      setAuthState({ checked: true, initialized: true, authenticated: false });
    }
  }, []);

  useEffect(() => {
    refreshAuth();
  }, [refreshAuth]);

  // Sync theme across tabs & OS changes
  useEffect(() => {
    const sync = () => {
      applyThemeChoice(readStoredTheme());
      setRenderedDark(getResolvedRenderedScheme() === 'dark');
    };
    const mq = window.matchMedia('(prefers-color-scheme: dark)');
    window.addEventListener('storage', sync);
    mq.addEventListener('change', sync);
    return () => {
      window.removeEventListener('storage', sync);
      mq.removeEventListener('change', sync);
    };
  }, []);

  const loadMetadata = useCallback(async () => {
    if (!authState.authenticated) return;
    try {
      const [p, t] = await Promise.all([api.platforms(), api.tags()]);
      setSummary(p);
      setTags(t.tags);
    } catch {
      // ignore
    }
  }, [authState.authenticated]);

  const loadRecords = useCallback(
    async (offset = 0, append = false) => {
      if (!authState.authenticated) return;
      streamAbortRef.current?.abort();
      const ctrl = new AbortController();
      streamAbortRef.current = ctrl;
      const seq = ++streamReqSeqRef.current;

      setListLoading(true);
      setListError(null);
      try {
        const res = await api.records(
          {
            platform: selectedPlatform || undefined,
            record_type: selectedRecordType || undefined,
            author: authorFilter.trim() || undefined,
            only_primary: onlyPrimary,
            only_with_images: onlyWithImages,
            only_starred: onlyStarred,
            tag: selectedTag || undefined,
            start_millis: parseDateBoundary(streamStartDate, false),
            end_millis: parseDateBoundary(streamEndDate, true),
            sort: streamSort,
            include_total: !append,
            offset,
            limit: 40,
          },
          ctrl.signal
        );
        if (seq !== streamReqSeqRef.current) return;
        if (!append && res.total >= 0) {
          setRecordsTotal(res.total);
        }
        setRecords((prev) => (append ? [...prev, ...res.items] : res.items));
        if (!append) {
          if (streamListRef.current) {
            streamListRef.current.scrollTop = 0;
          }
          const preservedId = preservedJumpRecordIdRef.current;
          if (preservedId !== null && selectedRecordIdRef.current === preservedId) {
            preservedJumpRecordIdRef.current = null;
          } else if (
            res.items.length > 0 &&
            (selectedRecordIdRef.current === null || !res.items.some((x) => x.id === selectedRecordIdRef.current))
          ) {
            setOpened(undefined);
            setSelectedRecordId(res.items[0].id);
          }
        }
      } catch (err) {
        if (ctrl.signal.aborted || seq !== streamReqSeqRef.current) return;
        setListError(err instanceof Error ? err.message : '加载归档列表失败');
      } finally {
        if (seq === streamReqSeqRef.current) {
          setListLoading(false);
        }
      }
    },
    [
      authState.authenticated,
      selectedPlatform,
      selectedRecordType,
      authorFilter,
      onlyPrimary,
      onlyWithImages,
      onlyStarred,
      selectedTag,
      streamStartDate,
      streamEndDate,
      streamSort,
    ]
  );

  useEffect(() => {
    if (authState.authenticated) {
      loadMetadata();
    }
  }, [authState.authenticated, loadMetadata]);

  useEffect(() => {
    if (authState.authenticated && activeView === 'stream' && searchHits === null) {
      loadRecords(0, false);
    }
    return () => {
      streamAbortRef.current?.abort();
    };
  }, [authState.authenticated, activeView, searchHits, loadRecords]);

  // Infinite scroll sentinel in stream list
  useEffect(() => {
    const sentinel = loadMoreSentinelRef.current;
    const root = streamListRef.current;
    if (!sentinel || !root || activeView !== 'stream' || searchHits !== null) return;
    const io = new IntersectionObserver(
      (entries) => {
        if (entries[0]?.isIntersecting && !listLoading && records.length > 0 && records.length < recordsTotal) {
          loadRecords(records.length, true);
        }
      },
      { root, rootMargin: '240px 0px' }
    );
    io.observe(sentinel);
    return () => io.disconnect();
  }, [activeView, searchHits, listLoading, records.length, recordsTotal, loadRecords]);

  const executeSearch = useCallback(async (q: ActiveSearchQuery, page=0, group=grouped) => {
    setResultPage(page);
    setGrouped(group);
    preservedJumpRecordIdRef.current = null;
    if (!q.query.trim()) {
      searchAbortRef.current?.abort();
      setActiveSearch(EMPTY_SEARCH);
      setQuickSearchInput('');
      setSearchHits(null);
      setSearchMeta(null);
      setSearchSourceFilter('ALL');
      setSearchError(null);
      setSearchHighlightTerms([]);
      return;
    }

    setActiveSearch(q);
    setQuickSearchInput(q.query);
    setSearchSourceFilter('ALL');

    searchAbortRef.current?.abort();
    const ctrl = new AbortController();
    searchAbortRef.current = ctrl;
    const seq = ++searchReqSeqRef.current;

    setActiveView('stream');
    setFocusReading(false);
    setListLoading(true);
    setSearchError(null);
    setSearchHistory(pushSearchHistory(q.query.trim()));
    try {
      const startMillis = parseDateBoundary(q.startDate, false);
      const endMillis = parseDateBoundary(q.endDate, true);
      const res = await api.search(
        {
          query: q.query.trim(),
          sources: q.sources,
          platforms: q.platforms,
          startMillis,
          endMillis,
          onlyPrimary: q.onlyPrimary,
          onlyWithImages: q.onlyWithImages,
          onlyStarred: q.onlyStarred,
          author: q.author.trim() || undefined,
          sort: q.sort,
          limit: pageSize, offset: page * pageSize, webPage:true, groupThreads:group==='thread', groupTopics:group==='topic',
        },
        ctrl.signal
      );
      if (seq !== searchReqSeqRef.current) return;
      const { results, ...meta } = res;
      setSearchHits(results);
      setSearchMeta(meta);
      if(meta.groupingPending) setGrouped('single');
      setSearchHighlightTerms(res.highlight_terms || []);
      setSearchError(res.error_message || null);
      if (streamListRef.current) {
        streamListRef.current.scrollTop = 0;
      }
      if (results.length > 0) {
        setOpened(undefined);
        setSelectedRecordId(results[0].record.id);
      }
      setA11yAnnouncement(`检索「${q.query.trim()}」完成，找到 ${results.length} 条结果`);
    } catch (err) {
      if (ctrl.signal.aborted || seq !== searchReqSeqRef.current) return;
      setSearchError(err instanceof Error ? err.message : '检索请求失败');
      setSearchHits([]);
      setSearchMeta(null);
    } finally {
      if (seq === searchReqSeqRef.current) {
        setListLoading(false);
      }
    }
  }, [grouped]);

  const clearSearch = useCallback(() => {
    searchAbortRef.current?.abort();
    setActiveSearch(EMPTY_SEARCH);
    setQuickSearchInput('');
    setSearchHits(null);
    setSearchMeta(null);
    setSearchSourceFilter('ALL');
    setSearchHighlightTerms([]);
    setSearchError(null);
  }, []);

  const jumpToRecord = useCallback(
    (rid: number, passage?: PassageTarget) => {
      const willReload =
        activeView !== 'stream' ||
        searchHits !== null ||
        Boolean(
          selectedPlatform ||
            selectedRecordType ||
            onlyStarred ||
            selectedTag ||
            authorFilter ||
            streamStartDate ||
            streamEndDate ||
            onlyWithImages
        );
      preservedJumpRecordIdRef.current = willReload ? rid : null;
      selectedRecordIdRef.current = rid;
      clearSearch();
      setSelectedPlatform(null);
      setSelectedRecordType(null);
      setOnlyStarred(false);
      setSelectedTag(null);
      setAuthorFilter('');
      setStreamStartDate('');
      setStreamEndDate('');
      setOnlyWithImages(false);
      setFocusReading(false);
      setActiveView('stream');
      openRecord(rid,passage);
      setMobileShowDetail(true);
    },
    [
      activeView,
      searchHits,
      selectedPlatform,
      selectedRecordType,
      onlyStarred,
      selectedTag,
      authorFilter,
      streamStartDate,
      streamEndDate,
      onlyWithImages,
      clearSearch,
      openRecord,
    ]
  );

  const filteredSearchHits = useMemo(() => {
    if (!searchHits) return null;
    if (searchSourceFilter === 'ALL') return searchHits;
    return searchHits.filter((h) => h.sources.includes(searchSourceFilter));
  }, [searchHits, searchSourceFilter]);

  const visibleRecordIds = useMemo(() => {
    if (filteredSearchHits !== null) {
      return filteredSearchHits.map((h) => h.record.id);
    }
    return records.map((r) => r.id);
  }, [filteredSearchHits, records]);

  // In-place local state sync for bookmark/tag mutations (preserves scroll position!)
  const handleRecordMutated = useCallback(
    (patch: RecordMutationPatch) => {
      setRecords((prev) => {
        const updated = prev.map((r) =>
          r.id === patch.id
            ? {
                ...r,
                isStarred: patch.isStarred !== undefined ? patch.isStarred : r.isStarred,
                tags: patch.tags !== undefined ? patch.tags : r.tags,
              }
            : r
        );
        if (onlyStarred && patch.isStarred === false) {
          return updated.filter((r) => r.id !== patch.id);
        }
        return updated;
      });
      setSearchHits((prev) =>
        prev
          ? prev.map((hit) =>
              hit.record.id === patch.id
                ? {
                    ...hit,
                    record: {
                      ...hit.record,
                      isStarred: patch.isStarred !== undefined ? patch.isStarred : hit.record.isStarred,
                      tags: patch.tags !== undefined ? patch.tags : hit.record.tags,
                    },
                  }
                : hit
            )
          : prev
      );
      loadMetadata();
    },
    [onlyStarred, loadMetadata]
  );

  const handleQuickToggleStar = useCallback(
    async (recordId: number, nextStarred: boolean) => {
      try {
        await api.bookmark(recordId, nextStarred);
        handleRecordMutated({ id: recordId, isStarred: nextStarred });
      } catch {
        // ignore transient error
      }
    },
    [handleRecordMutated]
  );

  // Global keyboard shortcuts: Ctrl+K, /, J/K navigation, S star, F focus reading, Esc
  useEffect(() => {
    if (!authState.authenticated) return;
    const onKeyDown = (e: KeyboardEvent) => {
      const tagName = (e.target as HTMLElement | null)?.tagName;
      const inInput = tagName === 'INPUT' || tagName === 'TEXTAREA' || tagName === 'SELECT';
      if (discussion) return;
      if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'k') {
        e.preventDefault();
        setSearchModalOpen(true);
        return;
      }
      if (inInput || searchModalOpen || lightboxOpen || document.querySelector("dialog[open]")) return;

      if (e.key === '/') {
        e.preventDefault();
        if (activeView === 'stream' && !focusReading && quickSearchInputRef.current) {
          quickSearchInputRef.current.focus();
          quickSearchInputRef.current.select();
        } else {
          setSearchModalOpen(true);
        }
      } else if (e.key === 'Escape' && focusReading) {
        setFocusReading(false);
      } else if (activeView === 'stream' && (e.key === 'f' || e.key === 'F')) {
        e.preventDefault();
        setFocusReading((v) => !v);
      } else if (activeView === 'stream' && (e.key === 'j' || e.key === 'J' || e.key === 'k' || e.key === 'K')) {
        if (visibleRecordIds.length === 0) return;
        e.preventDefault();
        const curIdx = selectedRecordId !== null ? visibleRecordIds.indexOf(selectedRecordId) : -1;
        const delta = e.key.toLowerCase() === 'j' ? 1 : -1;
        const nextIdx =
          curIdx < 0
            ? 0
            : Math.max(0, Math.min(visibleRecordIds.length - 1, curIdx + delta));
        const nextId = visibleRecordIds[nextIdx];
        if (nextId !== undefined) {
          preservedJumpRecordIdRef.current = null;
          if (nextId !== selectedRecordId) openRecord(nextId);
          const cardEl = streamListRef.current?.querySelector(`[data-record-id="${nextId}"]`);
          cardEl?.scrollIntoView({ block: 'nearest', behavior: 'smooth' });
        }
      } else if (activeView === 'stream' && (e.key === 's' || e.key === 'S') && selectedRecordId !== null) {
        const curRec =
          records.find((r) => r.id === selectedRecordId) ||
          searchHits?.find((h) => h.record.id === selectedRecordId)?.record;
        if (curRec) {
          e.preventDefault();
          handleQuickToggleStar(curRec.id, !curRec.isStarred);
        }
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [
    authState.authenticated,
    discussion,
    activeView,
    focusReading,
    searchModalOpen,
    lightboxOpen,
    visibleRecordIds,
    selectedRecordId,
    openRecord,
    records,
    searchHits,
    handleQuickToggleStar,
  ]);

  const handleLogout = async () => {
    await api.logout();
    setOpened(undefined);
    setSelectedRecordId(null);
    setRecords([]);
    setSearchHits(null);
    setAuthState((prev) => ({ ...prev, authenticated: false }));
  };

  const handleFilterByAuthor = (authorName: string) => {
    preservedJumpRecordIdRef.current = null;
    clearSearch();
    setActiveView('stream');
    setFocusReading(false);
    setAuthorFilter(authorName);
    setMobileShowDetail(false);
  };

  const handleFilterByTag = (tag: string) => {
    preservedJumpRecordIdRef.current = null;
    clearSearch();
    setActiveView('stream');
    setFocusReading(false);
    setSelectedPlatform(null);
    setSelectedRecordType(null);
    setOnlyStarred(false);
    setSelectedTag(tag);
    setMobileShowDetail(false);
  };

  const applyStreamQuickDays = (days: number | 'year' | 'all') => {
    if (days === 'all') {
      setStreamStartDate('');
      setStreamEndDate('');
      return;
    }
    const now = new Date();
    const end = formatDateInputValue(now);
    const start =
      days === 'year'
        ? new Date(now.getFullYear(), 0, 1)
        : new Date(now.getTime() - days * 24 * 60 * 60 * 1000);
    setStreamStartDate(formatDateInputValue(start));
    setStreamEndDate(end);
  };

  const availableTypesForCurrentPlatform = useMemo(() => {
    if (!summary) return [];
    const list = selectedPlatform
      ? summary.types.filter((t) => t.platform === selectedPlatform)
      : summary.types;
    return list.slice(0, 14);
  }, [summary, selectedPlatform]);

  if (!authState.checked) {
    return (
      <div className="auth-gate">
        <div style={{ color: 'var(--ink-muted)' }}>正在连接小茵阅览室…</div>
      </div>
    );
  }

  if (!authState.authenticated) {
    return <AuthGate initialized={authState.initialized} onAuthenticated={refreshAuth} />;
  }

  const isWideView = activeView !== 'stream';
  const streamHeading =
    searchHits !== null
      ? `检索「${activeSearch.query}」(${filteredSearchHits?.length ?? 0})`
      : authorFilter
      ? `作者：${authorFilter}`
      : onlyStarred
      ? '星标收藏'
      : selectedTag
      ? `#${selectedTag}`
      : selectedPlatform
      ? platformDisplayName(selectedPlatform)
      : '全部时间流';

  const hasExtraStreamFilters = Boolean(selectedRecordType || streamStartDate || streamEndDate || authorFilter);
  const searchFiltersActive = searchHits !== null && hasActiveSearchFilters(activeSearch);

  return (
    <div
      className={`app-shell ${sidebarCollapsed ? 'sidebar-collapsed' : ''} ${isWideView ? 'wide-view' : ''} ${
        activeView === 'stream' && focusReading ? 'focus-reading' : ''
      }`}
    >
      <p role="status" className="visually-hidden">
        {a11yAnnouncement}
      </p>

      <Sidebar
        collapsed={sidebarCollapsed}
        mobileOpen={mobileMenuOpen}
        onToggleCollapse={() => setSidebarCollapsed((c) => !c)}
        onCloseMobile={() => setMobileMenuOpen(false)}
        activeView={activeView}
        selectedPlatform={selectedPlatform}
        onlyStarred={onlyStarred}
        selectedTag={selectedTag}
        summary={summary}
        tags={tags}
        onLibrary={key=>showTab(key==='time'?'calendar':key==='shelf'?'reading':'storage')}
        onSelectStreamAll={() => {
          preservedJumpRecordIdRef.current = null;
          clearSearch();
          setActiveView('stream');
          setFocusReading(false);
          setSelectedPlatform(null);
          setSelectedRecordType(null);
          setOnlyStarred(false);
          setSelectedTag(null);
          setAuthorFilter('');
          setMobileShowDetail(false);
        }}
        onSelectStarred={() => {
          preservedJumpRecordIdRef.current = null;
          clearSearch();
          setActiveView('stream');
          setFocusReading(false);
          setSelectedPlatform(null);
          setSelectedRecordType(null);
          setOnlyStarred(true);
          setSelectedTag(null);
          setAuthorFilter('');
          setMobileShowDetail(false);
        }}
        onSelectPlatform={(p) => {
          preservedJumpRecordIdRef.current = null;
          clearSearch();
          setActiveView('stream');
          setFocusReading(false);
          setSelectedPlatform(p);
          setSelectedRecordType(null);
          setOnlyStarred(false);
          setSelectedTag(null);
          setMobileShowDetail(false);
        }}
        onSelectTag={(t) => {
          handleFilterByTag(t);
        }}
        onSelectGallery={() => {
          setFocusReading(false);
          setActiveView('gallery');
          setMobileShowDetail(false);
        }}
        onSelectControl={() => {
          setFocusReading(false);
          setActiveView('control');
          setMobileShowDetail(false);
        }}
        onLogout={handleLogout}
      />

      {activeView === 'stream' && (
        <>
          <section className={`stream-pane ${mobileShowDetail ? 'mobile-hidden' : ''}`} aria-label="归档内容流">
            <div className="stream-toolbar">
              <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 8 }}>
                <div style={{ display: 'flex', alignItems: 'center', gap: 6, minWidth: 0 }}>
                  <button
                    type="button"
                    className="btn-icon mobile-only"
                    onClick={() => setMobileMenuOpen(true)}
                    aria-label="打开导航"
                  >
                    <Menu size={18} />
                  </button>
                  <strong style={{ fontSize: 15, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
                    {streamHeading}
                  </strong>
                </div>
                <div style={{ display: 'flex', alignItems: 'center', gap: 2 }}>
                  <button
                    type="button"
                    className="btn-icon"
                    title={density === 'compact' ? '切换为标准卡片视图' : '切换为紧凑列表视图'}
                    aria-label={density === 'compact' ? '切换为标准卡片视图' : '切换为紧凑列表视图'}
                    aria-pressed={density === 'compact'}
                    onClick={() => {
                      const next: StreamDensity = density === 'compact' ? 'comfortable' : 'compact';
                      setDensity(next);
                      saveStreamDensity(next);
                    }}
                  >
                    {density === 'compact' ? <Rows3 size={16} /> : <LayoutList size={16} />}
                  </button>
                  <button
                    type="button"
                    className="btn-icon"
                    title={renderedDark ? '切换至浅色纸感' : '切换至深色护眼'}
                    aria-label="切换配色"
                    onClick={() => {
                      toggleComfortTheme();
                      setRenderedDark(getResolvedRenderedScheme() === 'dark');
                    }}
                  >
                    {renderedDark ? <Sun size={16} /> : <Moon size={16} />}
                  </button>
                </div>
              </div>

              {/* Inline quick search bar + advanced search modal trigger */}
              <form
                className="stream-quick-search"
                onSubmit={(e) => {
                  e.preventDefault();
                  const trimmed = quickSearchInput.trim();
                  if (!trimmed) {
                    clearSearch();
                    return;
                  }
                  if (searchHits !== null) {
                    executeSearch({
                      ...activeSearch,
                      query: trimmed,
                    });
                  } else {
                    executeSearch({
                      ...EMPTY_SEARCH,
                      query: trimmed,
                      platforms: selectedPlatform ? [selectedPlatform] : [],
                      author: authorFilter.trim(),
                      startDate: streamStartDate,
                      endDate: streamEndDate,
                      onlyWithImages,
                      onlyStarred,
                    });
                  }
                }}
              >
                <Search size={15} style={{ color: 'var(--ink-muted)', flexShrink: 0 }} />
                <input
                  ref={quickSearchInputRef}
                  onFocus={e => warmOnIntent(e.currentTarget, searchHits === null ? ALL_SEARCH_SOURCES : activeSearch.sources)}
                  type="search"
                  value={quickSearchInput}
                  onChange={(e) => setQuickSearchInput(e.target.value)}
                  placeholder="直搜正文 / 语义 / OCR / 搜图… (按 / 聚焦)"
                  aria-label="快速混合检索"
                />
                {quickSearchInput && (
                  <button
                    type="button"
                    className="btn-icon"
                    style={{ width: 24, height: 24 }}
                    onClick={clearSearch}
                    aria-label="清空搜索"
                  >
                    <X size={14} />
                  </button>
                )}
                <button
                  type="button"
                  className="btn-icon"
                  style={{
                    width: 26,
                    height: 26,
                    ...(searchFiltersActive ? { background: 'var(--accent-soft)', color: 'var(--accent)' } : {}),
                  }}
                  title={searchFiltersActive ? '高级检索筛选已生效（点击调整，Ctrl+K）' : '高级四路混合检索（Ctrl+K）'}
                  aria-label="打开高级检索面板"
                  aria-pressed={searchFiltersActive}
                  onClick={() => {
                    setActiveSearch((prev) => ({
                      ...(searchHits !== null ? prev : EMPTY_SEARCH),
                      query: quickSearchInput,
                    }));
                    setSearchModalOpen(true);
                  }}
                >
                  <SlidersHorizontal size={14} />
                </button>
              </form>

              <div className="stream-controls-row">
                {searchHits !== null ? (
                  <>
                    <button type="button" className="pill-btn active" onClick={clearSearch}>
                      退出检索 <X size={12} />
                    </button>
                    <select
                      className="sort-select-compact"
                      aria-label="检索结果排序"
                      value={activeSearch.sort}
                      onChange={(e) => {
                        const nextSort = e.target.value as SearchSortMode;
                        executeSearch({ ...activeSearch, sort: nextSort });
                        setA11yAnnouncement(`检索结果已按${SEARCH_SORT_LABELS[nextSort]}排列`);
                      }}
                    >
                      {Object.entries(SEARCH_SORT_LABELS).map(([k, label]) => (
                        <option key={k} value={k}>
                          {label}
                        </option>
                      ))}
                    </select>
                  </>
                ) : (
                  <>
                    <div className="filter-strip">
                      <button
                        type="button"
                        className={`pill-btn ${onlyPrimary ? 'active' : ''}`}
                        aria-pressed={onlyPrimary}
                        onClick={() => setOnlyPrimary((v) => !v)}
                      >
                        仅主帖
                      </button>
                      <button
                        type="button"
                        className={`pill-btn ${onlyWithImages ? 'active' : ''}`}
                        aria-pressed={onlyWithImages}
                        onClick={() => setOnlyWithImages((v) => !v)}
                      >
                        仅含图
                      </button>
                      <button
                        type="button"
                        className={`pill-btn ${showAdvFilters || hasExtraStreamFilters ? 'active' : ''}`}
                        aria-expanded={showAdvFilters}
                        onClick={() => setShowAdvFilters((v) => !v)}
                      >
                        筛选{hasExtraStreamFilters ? ' · 已选' : ''}
                      </button>
                    </div>
                    <select
                      className="sort-select-compact"
                      aria-label="内容流排序"
                      value={streamSort}
                      onChange={(e) => {
                        const next = e.target.value as RecordSortMode;
                        setStreamSort(next);
                        setA11yAnnouncement(`内容流已切换为${STREAM_SORT_LABELS[next]}`);
                      }}
                    >
                      {Object.entries(STREAM_SORT_LABELS).map(([k, label]) => (
                        <option key={k} value={k}>
                          {label}
                        </option>
                      ))}
                    </select>
                  </>
                )}
              </div>

              {/* Active quick filter chips */}
              {searchHits === null && (authorFilter || selectedRecordType || streamStartDate || streamEndDate) && (
                <div className="filter-strip">
                  {authorFilter && (
                    <button type="button" className="pill-btn active" onClick={() => setAuthorFilter('')}>
                      <User size={11} />
                      {authorFilter}
                      <X size={11} />
                    </button>
                  )}
                  {selectedRecordType && (
                    <button type="button" className="pill-btn active" onClick={() => setSelectedRecordType(null)}>
                      类型：{selectedRecordType.includes(':') ? typeDisplayName(selectedRecordType.split(':')[0], selectedRecordType.split(':')[1]) : selectedRecordType}
                      <X size={11} />
                    </button>
                  )}
                  {(streamStartDate || streamEndDate) && (
                    <button
                      type="button"
                      className="pill-btn active"
                      onClick={() => {
                        setStreamStartDate('');
                        setStreamEndDate('');
                      }}
                    >
                      日期：{streamStartDate || '最早'} ~ {streamEndDate || '今天'}
                      <X size={11} />
                    </button>
                  )}
                </div>
              )}

              {/* Collapsible secondary filters (date range, record type, author) */}
              {searchHits === null && showAdvFilters && (
                <div className="adv-filter-drawer">
                  <div className="filter-strip">
                    <span style={{ fontSize: 11, color: 'var(--ink-muted)' }}>时段：</span>
                    <button type="button" className="pill-btn" onClick={() => applyStreamQuickDays(7)}>
                      近7天
                    </button>
                    <button type="button" className="pill-btn" onClick={() => applyStreamQuickDays(30)}>
                      近30天
                    </button>
                    <button type="button" className="pill-btn" onClick={() => applyStreamQuickDays('year')}>
                      今年
                    </button>
                    <button type="button" className="pill-btn" onClick={() => applyStreamQuickDays('all')}>
                      全部
                    </button>
                  </div>
                  <div style={{ display: 'flex', gap: 6, alignItems: 'center', flexWrap: 'wrap' }}>
                    <input
                      type="date"
                      className="input"
                      aria-label="起始日期"
                      style={{ width: 'auto', flex: '1 1 115px', padding: '3px 7px', fontSize: 12 }}
                      value={streamStartDate}
                      onChange={(e) => setStreamStartDate(e.target.value)}
                    />
                    <span style={{ fontSize: 11, color: 'var(--ink-muted)' }}>至</span>
                    <input
                      type="date"
                      className="input"
                      aria-label="截止日期"
                      style={{ width: 'auto', flex: '1 1 115px', padding: '3px 7px', fontSize: 12 }}
                      value={streamEndDate}
                      onChange={(e) => setStreamEndDate(e.target.value)}
                    />
                  </div>
                  <input
                    type="text"
                    className="input"
                    style={{ padding: '4px 8px', fontSize: 12 }}
                    placeholder="按作者昵称筛选…"
                    value={authorFilter}
                    onChange={(e) => setAuthorFilter(e.target.value)}
                  />
                  {availableTypesForCurrentPlatform.length > 0 && (
                    <div className="filter-strip">
                      <span style={{ fontSize: 11, color: 'var(--ink-muted)' }}>类型：</span>
                      <button
                        type="button"
                        className={`pill-btn ${selectedRecordType === null ? 'active' : ''}`}
                        onClick={() => setSelectedRecordType(null)}
                      >
                        全部
                      </button>
                      {availableTypesForCurrentPlatform.slice(0, 8).map((t) => (
                        <button
                          key={t.key}
                          type="button"
                          className={`pill-btn ${selectedRecordType === t.key ? 'active' : ''}`}
                          onClick={() => setSelectedRecordType(selectedRecordType === t.key ? null : t.key)}
                        >
                          {selectedPlatform ? typeDisplayName(t.platform, t.recordType) : `${platformDisplayName(t.platform)}·${typeDisplayName(t.platform, t.recordType)}`}
                        </button>
                      ))}
                    </div>
                  )}
                </div>
              )}

              {/* Search telemetry & secondary route filter bar */}
              {searchHits !== null && searchMeta && (
                <div className="search-meta-bar">
                  <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 6, flexWrap: 'wrap' }}>
                    <span>
                      {searchMeta.used_vector_search
                        ? `混合语义 (${searchMeta.embedding_model || searchMeta.embedding_provider || 'vector'})`
                        : '精确关键词检索'}
                      {searchMeta.latency_ms ? ` · ${searchMeta.latency_ms} ms` : ''}
                    </span>
                    <span style={{ color: 'var(--ink-secondary)', fontVariantNumeric: 'tabular-nums' }}>
                      {searchMeta.matchedCount??searchHits.length} 条命中{grouped!=='single'?' · '+searchMeta.total+' 组':''}
                    </span>
                  </div>
                  <div className="lib-actions lib-search-modes">
                    {(['topic','thread','single'] as const).map(mode=>
                      <button key={mode} className={'pill-btn '+(grouped===mode?'active':'')} aria-pressed={grouped===mode}
                        onClick={()=>executeSearch(activeSearch,0,mode)}>
                        {{topic:'按问题 / 主题',thread:'按讨论',single:'逐条'}[mode]}
                      </button>)}
                    <SaveFolder key={JSON.stringify(activeSearch)} search={activeSearch}/>
                  </div>
                  {searchMeta.windowFull&&<small>当前按前 600 条候选展示，可缩小范围继续查找。</small>}
                  <div className="filter-strip">
                    {[
                      { id: 'ALL', label: '本页全部 ('+searchHits.length+')' },
                      { id: 'TEXT_EXACT', label: `正文 (${searchMeta.route_counts?.TEXT_EXACT ?? 0})` },
                      { id: 'TEXT_SEMANTIC', label: `语义 (${searchMeta.route_counts?.TEXT_SEMANTIC ?? 0})` },
                      { id: 'OCR_EXACT', label: `OCR (${searchMeta.route_counts?.OCR_EXACT ?? 0})` },
                      { id: 'IMAGE_VISUAL', label: `搜图 (${searchMeta.route_counts?.IMAGE_VISUAL ?? 0})` },
                    ].map((tab) => (
                      <button
                        key={tab.id}
                        type="button"
                        className={`pill-btn ${searchSourceFilter === tab.id ? 'active' : ''}`}
                        style={{ padding: '2px 8px', fontSize: 11 }}
                        onClick={() => setSearchSourceFilter(tab.id)}
                      >
                        {tab.label}
                      </button>
                    ))}
                  </div>
                  {searchFiltersActive && (
                    <div className="filter-strip" style={{ paddingTop: 2 }}>
                      <span style={{ fontSize: 11, color: 'var(--ink-secondary)' }}>生效筛选：</span>
                      {activeSearch.platforms.map((p) => (
                        <button
                          key={p}
                          type="button"
                          className="pill-btn active"
                          style={{ padding: '1px 7px', fontSize: 11 }}
                          onClick={() =>
                            executeSearch({
                              ...activeSearch,
                              platforms: activeSearch.platforms.filter((item) => item !== p),
                            })
                          }
                        >
                          {platformDisplayName(p)}
                          <X size={11} />
                        </button>
                      ))}
                      {activeSearch.author.trim() && (
                        <button
                          type="button"
                          className="pill-btn active"
                          style={{ padding: '1px 7px', fontSize: 11 }}
                          onClick={() => executeSearch({ ...activeSearch, author: '' })}
                        >
                          <User size={10} />
                          {activeSearch.author.trim()}
                          <X size={11} />
                        </button>
                      )}
                      {(activeSearch.startDate || activeSearch.endDate) && (
                        <button
                          type="button"
                          className="pill-btn active"
                          style={{ padding: '1px 7px', fontSize: 11 }}
                          onClick={() => executeSearch({ ...activeSearch, startDate: '', endDate: '' })}
                        >
                          日期：{activeSearch.startDate || '最早'} ~ {activeSearch.endDate || '今天'}
                          <X size={11} />
                        </button>
                      )}
                      {activeSearch.onlyPrimary && (
                        <button
                          type="button"
                          className="pill-btn active"
                          style={{ padding: '1px 7px', fontSize: 11 }}
                          onClick={() => executeSearch({ ...activeSearch, onlyPrimary: false })}
                        >
                          仅主帖
                          <X size={11} />
                        </button>
                      )}
                      {activeSearch.onlyWithImages && (
                        <button
                          type="button"
                          className="pill-btn active"
                          style={{ padding: '1px 7px', fontSize: 11 }}
                          onClick={() => executeSearch({ ...activeSearch, onlyWithImages: false })}
                        >
                          仅含图
                          <X size={11} />
                        </button>
                      )}
                      {activeSearch.onlyStarred && (
                        <button
                          type="button"
                          className="pill-btn active"
                          style={{ padding: '1px 7px', fontSize: 11 }}
                          onClick={() => executeSearch({ ...activeSearch, onlyStarred: false })}
                        >
                          仅星标
                          <X size={11} />
                        </button>
                      )}
                      {activeSearch.sources.length < ALL_SEARCH_SOURCES.length && (
                        <button
                          type="button"
                          className="pill-btn active"
                          style={{ padding: '1px 7px', fontSize: 11 }}
                          onClick={() => executeSearch({ ...activeSearch, sources: ALL_SEARCH_SOURCES })}
                        >
                          引擎：{activeSearch.sources.map((s) => SEARCH_SOURCE_LABELS[s] || s).join('/')}
                          <X size={11} />
                        </button>
                      )}
                      <button
                        type="button"
                        className="pill-btn"
                        style={{ padding: '1px 7px', fontSize: 11 }}
                        onClick={() =>
                          executeSearch({
                            ...EMPTY_SEARCH,
                            query: activeSearch.query,
                            sort: activeSearch.sort,
                          })
                        }
                      >
                        清除筛选
                      </button>
                    </div>
                  )}
                </div>
              )}
            </div>

            <div className="stream-pane-body">
              <div
                ref={streamListRef}
                className="stream-list"
                onScroll={(e) => {
                  const top = e.currentTarget.scrollTop;
                  setShowScrollTop(top > 360);
                }}
              >
                {(searchError || listError) && (
                  <div
                    style={{
                      padding: 12,
                      borderRadius: 'var(--radius-sm)',
                      background: 'var(--status-warn-soft)',
                      color: 'var(--status-warn)',
                      fontSize: 12.5,
                    }}
                  >
                    {searchError || listError}
                  </div>
                )}

                {filteredSearchHits !== null ? (
                  filteredSearchHits.length === 0 && !listLoading ? (
                    <div style={{ textAlign: 'center', color: 'var(--ink-muted)', padding: '44px 16px' }}>
                      未找到匹配记录，可尝试放宽筛选或切回全路混合检索。
                    </div>
                  ) : (
                    filteredSearchHits.map((hit, idx) => (
                      <div key={hit.record.id} className="lib-search-unit">
                      {hit.thread&&<div className="lib-search-root">
                        <button className="lib-inline" onClick={()=>hit.thread?.topicId
                          ? showDiscussion({platform:hit.record.platform,platformId:hit.record.platformId,terms:searchHighlightTerms})
                          : read({type:'thread',id:hit.record.id,terms:searchHighlightTerms})}>
                          {hit.thread.topicId?'主题':hit.thread.rooted?'讨论':'关联分支'} · {hit.thread.title}
                        </button>
                        <span className="lib-tag">{hit.thread.matches.length} 处</span>
                      </div>}
                      <RecordCard
                        key={hit.record.id}
                        record={hit.record}
                        searchHit={hit}
                        highlightTerms={searchHighlightTerms}
                        density={density}
                        deferred={idx >= 8}
                        selected={selectedRecordId === hit.record.id}
                        onSelect={() => {
                          preservedJumpRecordIdRef.current = null;
                          openRecord(hit.record.id);
                          setMobileShowDetail(true);
                        }}
                        onToggleStar={handleQuickToggleStar}
                        onOpenThumbLightbox={(slides, i) => {
                          setLightboxSlides(slides);
                          setLightboxIndex(i);
                          setLightboxOpen(true);
                        }}
                      />
                      <div className="lib-match-actions">
                        <button className="lib-inline" onClick={()=>read({type:'thread',id:hit.record.id,terms:searchHighlightTerms})}>定位至讨论</button>
                        {hit.thread&&hit.thread.matches.length>1&&<details><summary>展开全部命中（{hit.thread.matches.length}）</summary>
                          {hit.thread.matches.map(m=><button key={m.id} className="lib-path" onClick={()=>hit.thread?.topicId
                            ? showDiscussion({platform:hit.record.platform,platformId:m.platformId,terms:searchHighlightTerms,article:true})
                            : read({type:'thread',id:m.id,terms:searchHighlightTerms})}>
                            <b>{m.author||'匿名'}</b> · {m.text||'配图命中'}</button>)}</details>}
                      </div></div>
                    ))
                  )
                ) : records.length === 0 && !listLoading ? (
                  <div style={{ textAlign: 'center', color: 'var(--ink-muted)', padding: '48px 18px', lineHeight: 1.8 }}>
                    当前筛选条件下暂无归档记录。
                    <br />
                    {hasExtraStreamFilters
                      ? '可点击上方已选筛选标签清除条件后重试。'
                      : '可前往「控制中心 → 同步配对与安全」拖拽导入历史 Backup Zip，或配对手机自动增量同步。'}
                  </div>
                ) : (
                  <>
                    {records.map((rec, idx) => (
                      <RecordCard
                        key={rec.id}
                        record={rec}
                        density={density}
                        deferred={idx >= 8}
                        selected={selectedRecordId === rec.id}
                        onSelect={() => {
                          preservedJumpRecordIdRef.current = null;
                          openRecord(rec.id);
                          setMobileShowDetail(true);
                        }}
                        onToggleStar={handleQuickToggleStar}
                        onOpenThumbLightbox={(slides, i) => {
                          setLightboxSlides(slides);
                          setLightboxIndex(i);
                          setLightboxOpen(true);
                        }}
                      />
                    ))}
                    <div ref={loadMoreSentinelRef} style={{ height: 1 }} />
                    {records.length < recordsTotal && (
                      <button
                        type="button"
                        className="btn"
                        disabled={listLoading}
                        onClick={() => loadRecords(records.length, true)}
                        style={{ marginTop: 4 }}
                      >
                        {listLoading ? '加载中…' : `加载更多（${records.length} / ${recordsTotal}）`}
                      </button>
                    )}
                  </>
                )}
                {searchMeta&&searchHits&&<Pages page={resultPage} size={pageSize} total={searchMeta.total}
                   change={page=>executeSearch(activeSearch,page,grouped)}/>}
              </div>

              {showScrollTop && (
                <button
                  type="button"
                  className="scroll-top-fab"
                  onClick={() => streamListRef.current?.scrollTo({ top: 0, behavior: 'smooth' })}
                  aria-label="回到列表顶部"
                >
                  <ArrowUp size={13} />
                  回顶
                </button>
              )}
            </div>
          </section>

          <RecordDetailPane
            onDiscussion={showDiscussion}
            onRead={read}
            onSimilar={id=>showTab('pictures',id)}
            recordId={selectedRecordId}
            intent={opened?.id === selectedRecordId ? opened?.intent : undefined}
            passage={opened?.id === selectedRecordId ? opened?.passage : undefined}
            highlightTerms={searchHits !== null ? searchHighlightTerms : undefined}
            focusReading={focusReading}
            onToggleFocusReading={() => setFocusReading((v) => !v)}
            mobileHidden={!mobileShowDetail}
            onMobileBack={() => setMobileShowDetail(false)}
            onSelectRecordId={(id) => {
              preservedJumpRecordIdRef.current = null;
              openRecord(id);
              setMobileShowDetail(true);
            }}
            onFilterByAuthor={handleFilterByAuthor}
            onFilterByTag={handleFilterByTag}
            onRecordMutated={handleRecordMutated}
            onOpenLightbox={(slides, idx) => {
              setLightboxSlides(slides);
              setLightboxIndex(idx);
              setLightboxOpen(true);
            }}
          />
        </>
      )}

      {activeView === 'gallery' && (
        <GalleryView
          onReverse={()=>showTab('pictures')}
          summary={summary}
          onOpenMobileMenu={() => setMobileMenuOpen(true)}
          onJumpToRecord={jumpToRecord}
          onOpenLightbox={(slides, idx) => {
            setLightboxSlides(slides);
            setLightboxIndex(idx);
            setLightboxOpen(true);
          }}
        />
      )}

      {activeView === 'control' && (
        <ControlCenter
          onOpenMobileMenu={() => setMobileMenuOpen(true)}
          onDataImported={() => {
            loadMetadata();
            loadRecords(0, false);
          }}
        />
      )}

      {['time','shelf','manage'].includes(activeView)&&
        <LibraryDesk open={showDiscussion} jump={jumpToRecord} tab={libraryTab} change={showTab} platforms={summary?.platforms.map(p=>p.platform)||[]}
          similar={pictureSeed} onSimilar={id=>showTab('pictures',id)} read={read}
          search={query=>executeSearch(query)} menu={()=>setMobileMenuOpen(true)}/>}
      {reader&&<LibraryReader r={reader} close={()=>read(null)} open={jumpToRecord} onDiscussion={showDiscussion}/>}
      {discussion&&<DiscussionReader key={discussion.platform+':'+discussion.platformId}
        seed={discussion} close={closeDiscussion}/>}
      <CommandSearchModal
        open={searchModalOpen}
        initial={activeSearch}
        summary={summary}
        searchHistory={searchHistory}
        onRemoveHistory={(term) => setSearchHistory(removeSearchHistoryItem(term))}
        onClearHistory={() => setSearchHistory(clearSearchHistory())}
        onClose={() => setSearchModalOpen(false)}
        onSubmit={executeSearch}
      />

      <LightboxDialog
        onSimilar={id=>showTab('pictures',id)}
        slides={lightboxSlides}
        initialIndex={lightboxIndex}
        open={lightboxOpen}
        onClose={() => setLightboxOpen(false)}
        onJumpToRecord={jumpToRecord}
      />
    </div>
  );
};
