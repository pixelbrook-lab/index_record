import { useEffect, useState } from 'react';
import { ExternalLink, GitBranch } from 'lucide-react';
import { putActivity, type ArchiveScope } from '../api/activity';
import { useRead, type Page } from '../api/library';
import { formatTime, safeExternalHref } from '../utils/format';
import { Notice, Pages } from './LibraryReader';
import { OpenSource, TopicPin, type OpenRecord, type SourceRef } from './ResearchTopics';

type Filter = {platform: string; q: string; onRecord: OpenRecord};
const states = {
  none: '未标记', try: '待体验', deployed: '已部署', using: '长期使用', retired: '已弃用', alternative: '有替代品',
};
type State = keyof typeof states;
type Project = {
  repo: string; url: string; state: State; purpose: string; firstSeen: number; lastSeen: number;
  sourceCount: number; sources: SourceRef[];
};
const categories = {
  github: 'GitHub', code: '其他代码', docker: '容器', model: '模型', paper: '论文',
  file: '文件', cloud: '网盘', video: '视频', web: '其他网页',
};
type Asset = {url: string; host: string; category: keyof typeof categories; source: SourceRef};

function ProjectSources({ project, guard, platform, onRecord }: {
  project: Project; guard: ArchiveScope; platform: string; onRecord: OpenRecord;
}) {
  const [page, go] = useState(0);
  const query = new URLSearchParams({repo: project.repo, platform, page: String(page), size: '10'});
  const all = project.sources.length >= project.sourceCount;
  const {data, error} = useRead<Page<SourceRef>>(all ? null : '/projects/sources?' + query, 0, guard);
  if (!all && !data) return <Notice error={error}/>;
  return <div className="rs-refs">
    {(data?.items || project.sources).map(item => <div key={item.id}>
      <OpenSource item={item} onRecord={onRecord}/>
      <TopicPin item={item} guard={guard}/>
    </div>)}
    {data && <Pages page={page} total={data.total} size={data.size} change={go}/>}
  </div>;
}

function SelectState({value, select, label, filter=false, disabled=false}: {
  value: string; select: (s: string) => void; label: string; filter?: boolean; disabled?: boolean;
}) {
  return <select className="lib-input" aria-label={label} disabled={disabled} value={value} onChange={e => select(e.target.value)}>
    {filter && <option value="">全部状态</option>}
    {Object.entries(states).map(([key,name]) => <option key={key} value={key}>{name}</option>)}
  </select>;
}

export function ProjectShelf({q, platform, onRecord}: Filter) {
  const [page, go] = useState(0);
  const [state, select] = useState('');
  const [selected, show] = useState('');
  const [rev, refresh] = useState(0);
  const [busy, wait] = useState(false);
  const [failure, warn] = useState('');
  const params = new URLSearchParams({q, platform, state, page: String(page), size: '12'});
  const {data, error} = useRead<ArchiveScope & Page<Project>>('/projects?' + params, rev, undefined, true);
  useEffect(() => {
    if (data && !data.items.length && page) go(Math.max(0,Math.ceil(data.total/data.size)-1));
  }, [data, page]);
  async function setStatus(repo: string, next: string) {
    if (!data || busy) return;
    wait(true); warn('');
    try {
      await putActivity('/projects', {repo, state: next}, data);
      refresh(n => n+1);
    } catch (e) { warn(e instanceof Error ? e.message : '更新状态失败'); }
    finally { wait(false); }
  }
  return <section className="lib-stack">
    <div className="lib-row-head">
      <span>{data ? data.total + ' 个项目' : '项目库'} · 简介摘自收录内容，未联网核验项目状态</span>
      <SelectState filter label="筛选使用状态" value={state} disabled={busy} select={s => {go(0); select(s); show('');}}/>
    </div>
    {failure && <Notice error={failure}/>}
    {!data || !data.items.length ? <Notice error={error} empty={!!data}/> :
      <div className="rs-projects">
        {data.items.map(project => <article key={project.repo} className="lib-box rs-project">
          <div className="rs-project-head">
            <GitBranch size={17}/>
            <a href={safeExternalHref(project.url) || undefined} target="_blank" rel="noreferrer noopener">
              <span>{project.repo.split('/')[0]}/<wbr/>{project.repo.split('/')[1]}</span><ExternalLink size={13}/>
            </a>
            <SelectState value={project.state} label={'使用状态 ' + project.repo} disabled={busy}
              select={s => setStatus(project.repo,s)}/>
          </div>
          {project.purpose && <p className="rs-purpose">{project.purpose}</p>}
          <div className="lib-row-head">
            <span>来源收录于 {formatTime(project.firstSeen)}{project.lastSeen!==project.firstSeen && ' 至 ' + formatTime(project.lastSeen)}</span>
            <button type="button" className="lib-inline" aria-expanded={selected===project.repo}
                onClick={() => show(selected===project.repo ? '' : project.repo)}>
              {selected===project.repo ? '收起出处' : '查看 '+project.sourceCount+' 处引用'}
            </button>
          </div>
          {selected===project.repo && <ProjectSources project={project} guard={data} platform={platform} onRecord={onRecord}/>}
        </article>)}
      </div>}
    {data && <Pages page={page} total={data.total} size={data.size} change={go}/>}
  </section>;
}

export function ResourceLinks({q, platform, onRecord}: Filter) {
  const [page, go] = useState(0);
  const [category, choose] = useState('');
  const {data, error} = useRead<ArchiveScope & Page<Asset>>('/assets?' +
    new URLSearchParams({q, platform, category, page: String(page)}));
  return <div className="lib-stack">
    <div className="lib-actions" role="group" aria-label="资源类型">
      {Object.entries({'':'全部', ...categories}).map(([id, name]) =>
        <button key={id} className={'pill-btn ' + (id===category ? 'active' : '')} aria-pressed={id===category}
          onClick={() => {go(0); choose(id);}}>{name}</button>)}
    </div>
    <div className="lib-meta">{data?.total ?? '…'} 处引用 · 按域名或文件类型分类，不自动访问外部网站</div>
    {!data || !data.items.length ? <Notice error={error} empty={!!data}/> : <div className="lib-rows">
      {data.items.map(r => <article className="lib-row" key={r.source.id+':'+r.url}>
        <div className="lib-row-head">
          <strong>{r.host} · {categories[r.category]}</strong>
          <TopicPin item={r.source} guard={data}/>
        </div>
        <a className="lib-link" href={safeExternalHref(r.url) || undefined} target="_blank" rel="noreferrer noopener">
          {r.url} <ExternalLink size={13}/>
        </a>
        <OpenSource item={r.source} onRecord={onRecord}/>
      </article>)}
    </div>}
    {data && <Pages page={page} total={data.total} size={data.size} change={go}/>}
  </div>;
}
