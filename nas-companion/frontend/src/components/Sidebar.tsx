import React, { useEffect, useState } from 'react';
import {
  Clock, CalendarDays, BookMarked, HardDrive,
  Images,
  LogOut,
  PanelLeftClose,
  PanelLeftOpen,
  SlidersHorizontal,
  Star,
  Tag,
} from 'lucide-react';
import type { PlatformsSummary } from '../api/client';
import {
  applyEmblemFavicon,
  cycleEmblemSkin,
  platformDisplayName,
  readEmblemSkin,
} from '../utils/format';

export type NavView = 'stream' | 'gallery' | 'control' | 'time' | 'shelf' | 'manage';

interface SidebarProps {
  collapsed: boolean;
  mobileOpen: boolean;
  onToggleCollapse: () => void;
  onCloseMobile: () => void;
  activeView: NavView;
  selectedPlatform: string | null;
  onlyStarred: boolean;
  selectedTag: string | null;
  summary: PlatformsSummary | null;
  tags: { name: string; count: number }[];
  onSelectStreamAll: () => void;
  onSelectStarred: () => void;
  onSelectPlatform: (platform: string) => void;
  onSelectTag: (tag: string) => void;
  onSelectGallery: () => void;
  onSelectControl: () => void;
  onLibrary: (name: "time"|"shelf"|"manage") => void;
  onLogout: () => void;
}

export const Sidebar: React.FC<SidebarProps> = ({
  collapsed,
  mobileOpen,
  onToggleCollapse,
  onCloseMobile,
  activeView,
  selectedPlatform,
  onlyStarred,
  selectedTag,
  summary,
  tags,
  onSelectStreamAll,
  onSelectStarred,
  onSelectPlatform,
  onSelectTag,
  onSelectGallery,
  onSelectControl,
  onLibrary,
  onLogout,
}) => {
  const [emblem, setEmblem] = useState(() => readEmblemSkin());

  useEffect(() => {
    applyEmblemFavicon(emblem);
  }, [emblem]);

  const wrapClick = (fn: () => void) => () => {
    fn();
    onCloseMobile();
  };

  return (
    <aside className={`sidebar ${mobileOpen ? 'mobile-open' : ''}`} aria-label="主导航">
      <div className="sidebar-header">
        {!collapsed && (
          <div className="brand-mark">
            <button
              type="button"
              className="brand-emblem-btn"
              title={`当前徽标：${emblem.label}（点击切换 6 套茵蒂克丝徽标）`}
              aria-label={`切换茵蒂克丝徽标，当前${emblem.label}`}
              onClick={() => setEmblem((cur) => cycleEmblemSkin(cur.id))}
            >
              <img src={emblem.src} alt={emblem.label} />
            </button>
            <div className="brand-title-col">
              <span>小茵阅览室</span>
              <span className="brand-subtitle">INDEX LIBRORUM</span>
            </div>
          </div>
        )}
        <button
          type="button"
          className="btn-icon"
          onClick={onToggleCollapse}
          title={collapsed ? '展开侧栏' : '折叠侧栏'}
          aria-label={collapsed ? '展开侧栏' : '折叠侧栏'}
        >
          {collapsed ? <PanelLeftOpen size={17} /> : <PanelLeftClose size={17} />}
        </button>
      </div>

      <div className="sidebar-scroll">
        <button
          type="button"
          className={`nav-item ${activeView === 'stream' && !selectedPlatform && !onlyStarred && !selectedTag ? 'active' : ''}`}
          onClick={wrapClick(onSelectStreamAll)}
          title="时间流"
        >
          <span className="nav-item-main">
            <Clock size={16} />
            {!collapsed && <span className="nav-item-label">全部时间流</span>}
          </span>
          {!collapsed && summary && <span className="nav-badge">{summary.total}</span>}
        </button>

        <button
          type="button"
          className={`nav-item ${activeView === 'stream' && onlyStarred ? 'active' : ''}`}
          onClick={wrapClick(onSelectStarred)}
          title="星标收藏"
        >
          <span className="nav-item-main">
            <Star size={16} />
            {!collapsed && <span className="nav-item-label">星标收藏</span>}
          </span>
          {!collapsed && summary && <span className="nav-badge">{summary.starred}</span>}
        </button>

        <button
          type="button"
          className={`nav-item ${activeView === 'gallery' ? 'active' : ''}`}
          onClick={wrapClick(onSelectGallery)}
          title="瀑布流画廊"
        >
          <span className="nav-item-main">
            <Images size={16} />
            {!collapsed && <span className="nav-item-label">图库画廊</span>}
          </span>
          {!collapsed && summary && <span className="nav-badge">{summary.withImages}</span>}
        </button>

        {([['time','时光机',CalendarDays],['shelf','资料库',BookMarked],['manage','数据管理',HardDrive]] as const).map(([name,label,Icon])=>
          <button type="button" key={name} className={'nav-item '+(activeView===name?'active':'')} title={label} aria-label={label}
                  onClick={wrapClick(()=>onLibrary(name))}>
            <span className="nav-item-main"><Icon size={16}/>{!collapsed&&<span className="nav-item-label">{label}</span>}</span>
          </button>)}
        {!collapsed && summary && summary.platforms.length > 0 && (
          <>
            <div className="nav-section-title">平台归档</div>
            {summary.platforms.map((p) => (
              <button
                key={p.platform}
                type="button"
                className={`nav-item ${activeView === 'stream' && selectedPlatform === p.platform ? 'active' : ''}`}
                onClick={wrapClick(() => onSelectPlatform(p.platform))}
              >
                <span className="nav-item-main">
                  <span
                    style={{
                      width: 7,
                      height: 7,
                      borderRadius: '50%',
                      background: 'var(--accent)',
                      opacity: selectedPlatform === p.platform ? 1 : 0.45,
                      flexShrink: 0,
                    }}
                  />
                  <span className="nav-item-label">{platformDisplayName(p.platform)}</span>
                </span>
                <span className="nav-badge">{p.count}</span>
              </button>
            ))}
          </>
        )}

        {!collapsed && tags.length > 0 && (
          <>
            <div className="nav-section-title">私密标签</div>
            {tags.map((t) => (
              <button
                key={t.name}
                type="button"
                className={`nav-item ${activeView === 'stream' && selectedTag === t.name ? 'active' : ''}`}
                onClick={wrapClick(() => onSelectTag(t.name))}
              >
                <span className="nav-item-main">
                  <Tag size={14} />
                  <span className="nav-item-label">{t.name}</span>
                </span>
                <span className="nav-badge">{t.count}</span>
              </button>
            ))}
          </>
        )}
      </div>

      <div className="sidebar-footer">
        <button
          type="button"
          className={`nav-item ${activeView === 'control' ? 'active' : ''}`}
          onClick={wrapClick(onSelectControl)}
          title="控制中心"
        >
          <span className="nav-item-main">
            <SlidersHorizontal size={16} />
            {!collapsed && <span className="nav-item-label">控制中心</span>}
          </span>
        </button>
        <button type="button" className="nav-item" onClick={onLogout} title="退出登录">
          <span className="nav-item-main">
            <LogOut size={16} />
            {!collapsed && <span className="nav-item-label">锁定退出</span>}
          </span>
        </button>
      </div>
    </aside>
  );
};
