import { useCallback, useEffect, useRef, useState, type FormEvent } from 'react';
import { BookOpenCheck, Check, Copy, RefreshCw, ShieldCheck } from 'lucide-react';
import { request } from '../api/client';
import { copyTextToClipboard, formatTime } from '../utils/format';
import '../styles/reader-keys.css';

const path = '/api/v1/admin/mcp/keys';
type Credential = {
  id: number;
  label: string;
  prefix: string;
  originals: boolean;
  sameArchive: boolean;
  createdAt: number;
  lastUsedAt: number | null;
  expiresAt: number | null;
  revokedAt: number | null;
};
type Issued = Pick<Credential, 'id' | 'originals' | 'expiresAt'> & { token: string };

function state(key: Credential) {
  if (key.revokedAt) return '已撤销';
  if (key.expiresAt && key.expiresAt <= Date.now()) return '已过期';
  if (!key.sameArchive) return '资料库已更换或回退';
  return '可用';
}

export function ReaderKeys() {
  const [keys, setKeys] = useState<Credential[]>();
  const [label, setLabel] = useState('');
  const [originals, setOriginals] = useState(false);
  const [days, setDays] = useState(90);
  const [issued, setIssued] = useState<Issued>();
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState('');
  const [confirm, setConfirm] = useState<number>();
  const [copied, setCopied] = useState(false);
  const pending = useRef(false);
  const version = useRef(0);
  const reload = useCallback(async () => {
    const id = ++version.current;
    try {
      const data = await request<{ keys: Credential[] }>(path);
      if (id === version.current) setKeys(data.keys);
    } catch {
      if (id === version.current) setNotice('凭证列表未更新，请确认已登录并刷新列表。');
    }
  }, []);
  useEffect(() => {
    void reload();
    return () => { version.current++; };
  }, [reload]);
  useEffect(() => {
    if (!issued) return;
    const timeout = window.setTimeout(() => setIssued(undefined), 120000);
    return () => window.clearTimeout(timeout);
  }, [issued]);

  async function change(action: () => Promise<void>) {
    if (pending.current) return;
    pending.current = true;
    setBusy(true);
    setNotice('');
    try {
      await action();
      await reload();
    } catch {
      setNotice('操作没有确认成功，请先刷新列表再试。');
    } finally {
      setBusy(false);
      pending.current = false;
    }
  }
  function create(e: FormEvent) {
    e.preventDefault();
    if (!label.trim() || issued) return;
    void change(async () => {
      const result = await request<Issued>(path, {
        method: 'POST', body: JSON.stringify({ label: label.trim(), originals, days }),
      });
      setIssued(result);
      setCopied(false);
      setLabel('');
      setOriginals(false);
      setConfirm(undefined);
    });
  }
  function revoke(key: Credential) {
    void change(async () => {
      await request(path + '/' + key.id, { method: 'DELETE' });
      if (issued?.id === key.id) setIssued(undefined);
      setConfirm(undefined);
      setNotice('已撤销「' + key.label + '」。其他客户端和手机同步不受影响。');
    });
  }

  return (
    <section className="card-panel reader-keys" aria-labelledby="reader-keys-title">
      <div className="reader-header">
        <h3 id="reader-keys-title"><BookOpenCheck size={19} />MCP 只读访问</h3>
        <button type="button" className="btn" disabled={busy} onClick={() => { setNotice(''); void reload(); }}>
          <RefreshCw size={14} /> 刷新列表
        </button>
      </div>
      <p>允许智能体在当前资料库查正文、OCR、讨论、历史和关注动态。查询不会标记已读，也不能改动归档。使用云端模型时，返回的内容可能交给模型处理。</p>
      <details>
        <summary>连接 MCPHub 或其他客户端</summary>
        <p>选择 Streamable HTTP，地址为服务根地址加 <code>/mcp</code>。同一 Docker 网络可使用 <code>http://index-record-nas:8787/mcp</code>。在请求头设置 <code>Authorization: Bearer &lt;只读凭证&gt;</code>。服务默认仅接受本机与容器服务名，其他域名需管理员配置。</p>
        <p>为每个客户端单独签发凭证。手机配对令牌不能用于此入口。分享给其他客户端时，建议在 MCPHub 单建私有分组并限制访问。</p>
      </details>
      {!issued ? (
        <form onSubmit={create}>
          <div className="reader-fields">
            <label>客户端名称
              <input className="input" maxLength={64} required disabled={busy} placeholder="例如，书房电脑" value={label} onChange={(e)=>setLabel(e.target.value)} />
            </label>
            <label>有效期
              <select className="input" value={days} disabled={busy} onChange={(e)=>setDays(Number(e.target.value))}>
                <option value={7}>7 天</option><option value={30}>30 天</option>
                <option value={90}>90 天</option><option value={365}>一年</option>
                <option value={0}>直至撤销</option>
              </select>
            </label>
            <button type="submit" className="btn btn-primary" disabled={busy || !label.trim()}><ShieldCheck size={16} /> 生成只读凭证</button>
          </div>
          <label className="reader-opt">
            <input type="checkbox" checked={originals} disabled={busy} onChange={e=>setOriginals(e.target.checked)} />
            同时允许读取归档原图（单张不超过 4 MiB）
          </label>
          {originals && <p className="reader-warning">开启后可以把图片本身传给智能体。仅搜索图片文字或相似图片时无需开启。</p>}
        </form>
      ) : (
        <div className="reader-once">
          <strong>仅显示这一次 · {issued.originals ? '含原图' : '原图已关闭'}</strong>
          <p>凭证将在两分钟后隐藏。离开当前页也会隐藏，请先妥善保存。</p>
          <code>{issued.token}</code>
          <div className="reader-ops">
            <button className="btn" type="button" onClick={async () => {
              if (await copyTextToClipboard(issued.token)) setCopied(true);
              else setNotice('复制受限，请选中上方凭证手动复制。');
            }}>{copied ? <Check size={14}/> : <Copy size={14}/>}{copied ? '已复制' : '复制凭证'}</button>
            <button type="button" className="btn" onClick={()=>setIssued(undefined)}>已保存，隐藏</button>
          </div>
        </div>
      )}
      {notice && <p role="status" className="reader-message">{notice}</p>}
      {!keys?.length && <p>{keys ? '尚未签发 MCP 凭证。' : '正在读取凭证列表…'}</p>}
      {keys?.map(k=>(
        <div key={k.id} className="reader-row">
          <div>
            <strong>{k.label}</strong> · <span>{state(k)}</span>
            <p>{k.originals ? '文字与原图' : '仅文字和 OCR'} · {k.prefix}… · {k.expiresAt ? formatTime(k.expiresAt) + ' 到期' : '直至撤销'}</p>
            <p>{k.lastUsedAt ? '上次使用 ' + formatTime(k.lastUsedAt) : '尚未使用'}</p>
          </div>
          {!k.revokedAt && (confirm === k.id ? <div className="reader-ops">
            <button className="btn" type="button" disabled={busy} onClick={()=>setConfirm(undefined)}>取消</button>
            <button className="btn reader-danger" type="button" disabled={busy} onClick={()=>revoke(k)}>确认撤销</button>
          </div> : <button className="btn" type="button" disabled={busy} onClick={()=>setConfirm(k.id)}>撤销</button>)}
        </div>
      ))}
    </section>
  );
}
