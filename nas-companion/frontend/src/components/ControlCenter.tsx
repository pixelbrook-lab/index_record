import React, { useEffect, useRef, useState } from 'react';
import QRCode from 'qrcode';
import { BackupInbox } from './BackupInbox';
import {
  Activity,
  Check,
  Copy,
  Cpu,
  Download,
  HardDrive,
  KeyRound,
  Menu,
  Pause,
  Play,
  RefreshCw,
  RotateCcw,
  Shield,
  Trash2,
  Upload,
} from 'lucide-react';
import { api, type ApiTokenRow, type HealthReport, type LastSyncInfo } from '../api/client';
import {
  applyThemeChoice,
  copyTextToClipboard,
  formatBytes,
  formatTime,
  platformDisplayName,
  readStoredTheme,
  type ThemeChoice,
} from '../utils/format';

type ControlTab = 'models' | 'health' | 'sync';

interface ControlCenterProps {
  onOpenMobileMenu: () => void;
  onDataImported: () => void;
}

function formatProtocolSegment(lastSync: LastSyncInfo | null | undefined): string {
  const raw = lastSync?.protocol_version;
  if (raw === undefined || raw === null || String(raw).trim() === '') return '';
  const num = Number(raw);
  if (!Number.isFinite(num) || num <= 0) return '';
  return `协议 v${num}，`;
}

function snapshotReceipt(batch: LastSyncInfo): string {
  const added = Number(batch.snapshots_inserted || 0);
  if (batch.snapshots_received == null) return '新增 ' + added + ' 份快照，旧版未记录收到的份数';
  if (batch.snapshots_received === 0) return '这批没有携带快照，快照可分批送达';
  return '收到 ' + batch.snapshots_received + ' 份快照，新增 ' + added +
    ' 份，已有 ' + Number(batch.snapshots_skipped || 0) + ' 份，拒收 ' + Number(batch.snapshots_rejected || 0) + ' 份';
}

export const ControlCenter: React.FC<ControlCenterProps> = ({ onOpenMobileMenu, onDataImported }) => {
  const [tab, setTab] = useState<ControlTab>('models');
  const [settings, setSettings] = useState<Record<string, any> | null>(null);
  const [health, setHealth] = useState<HealthReport | null>(null);
  const [tokens, setTokens] = useState<ApiTokenRow[]>([]);
  const [notice, setNotice] = useState<{ kind: 'ok' | 'err'; text: string } | null>(null);
  const [refreshing, setRefreshing] = useState(false);

  // Model & proxy form draft states
  const [embApiKeyInput, setEmbApiKeyInput] = useState('');
  const [visApiKeyInput, setVisApiKeyInput] = useState('');
  const [proxyDomainsText, setProxyDomainsText] = useState('');
  const [modelsDirty, setModelsDirty] = useState(false);
  const [proxyDirty, setProxyDirty] = useState(false);
  const [testingTarget, setTestingTarget] = useState<'embedding' | 'vision' | null>(null);
  const [testResult, setTestResult] = useState<{ ok: boolean; message: string } | null>(null);
  const [savingModels, setSavingModels] = useState(false);
  const [savingProxy, setSavingProxy] = useState(false);
  const [rebuildingScope, setRebuildingScope] = useState<'fts' | 'vector_shadow' | 'all' | null>(null);

  // Token & pairing states
  const [newTokenName, setNewTokenName] = useState('');
  const [revokingTokenId, setRevokingTokenId] = useState<number | null>(null);
  const [createdToken, setCreatedToken] = useState<{
    name: string;
    token: string;
    qrDataUrl: string;
    pairUri: string;
  } | null>(null);
  const [lanHint, setLanHint] = useState(() => window.location.origin);
  const [wanHint, setWanHint] = useState('');
  const [copiedPair, setCopiedPair] = useState(false);

  // Zip import & password change
  const [importing, setImporting] = useState(false);
  const [dragOver, setDragOver] = useState(false);
  const [curPass, setCurPass] = useState('');
  const [newPass, setNewPass] = useState('');
  const [themeChoice, setThemeChoice] = useState<ThemeChoice>(() => readStoredTheme());

  // Refs for timers, dirty tracking, server snapshot, and async race protection
  const noticeTimerRef = useRef<number | null>(null);
  const copiedPairTimerRef = useRef<number | null>(null);
  const qrSeqRef = useRef(0);
  const rebuildingRef = useRef(false);
  const serverSettingsRef = useRef<Record<string, any> | null>(null);
  const modelsDirtyRef = useRef(false);
  const proxyDirtyRef = useRef(false);
  modelsDirtyRef.current = modelsDirty;
  proxyDirtyRef.current = proxyDirty;

  useEffect(() => {
    return () => {
      if (noticeTimerRef.current !== null) {
        window.clearTimeout(noticeTimerRef.current);
      }
      if (copiedPairTimerRef.current !== null) {
        window.clearTimeout(copiedPairTimerRef.current);
      }
    };
  }, []);

  const flash = (kind: 'ok' | 'err', text: string) => {
    if (noticeTimerRef.current !== null) {
      window.clearTimeout(noticeTimerRef.current);
    }
    setNotice({ kind, text });
    noticeTimerRef.current = window.setTimeout(() => {
      setNotice(null);
      noticeTimerRef.current = null;
    }, 5000);
  };

  const updateModelsDraft = (updater: (prev: Record<string, any>) => Record<string, any>) => {
    setSettings((prev) => (prev ? updater(prev) : prev));
    modelsDirtyRef.current = true;
    setModelsDirty(true);
  };

  const updateProxyDraft = (httpProxy: string) => {
    setSettings((prev) => (prev ? { ...prev, proxy: { ...prev.proxy, http_proxy: httpProxy } } : prev));
    proxyDirtyRef.current = true;
    setProxyDirty(true);
  };

  const updateProxyDomainsDraft = (text: string) => {
    setProxyDomainsText(text);
    proxyDirtyRef.current = true;
    setProxyDirty(true);
  };

  const loadSettings = async (options?: { force?: boolean }) => {
    const res = await api.adminSettings();
    const fresh = res.settings;
    serverSettingsRef.current = fresh;

    if (options?.force) {
      setSettings(fresh);
      setProxyDomainsText((fresh?.proxy?.domains || []).join(', '));
      setEmbApiKeyInput('');
      setVisApiKeyInput('');
      modelsDirtyRef.current = false;
      proxyDirtyRef.current = false;
      setModelsDirty(false);
      setProxyDirty(false);
      return;
    }

    setSettings((prev) => {
      if (!prev) return fresh;
      return {
        ...fresh,
        embedding: modelsDirtyRef.current ? prev.embedding : fresh.embedding,
        vision: modelsDirtyRef.current ? prev.vision : fresh.vision,
        workers: modelsDirtyRef.current ? prev.workers : fresh.workers,
        proxy: proxyDirtyRef.current ? prev.proxy : fresh.proxy,
      };
    });
    if (!proxyDirtyRef.current) {
      setProxyDomainsText((fresh?.proxy?.domains || []).join(', '));
    }
  };

  const loadHealth = async () => {
    const res = await api.health();
    setHealth(res);
  };

  const loadTokens = async () => {
    const res = await api.listTokens();
    setTokens(res.tokens);
  };

  const handleRefreshAll = async () => {
    if (refreshing) return;
    setRefreshing(true);
    try {
      const results = await Promise.allSettled([loadHealth(), loadSettings(), loadTokens()]);
      const failed = results.filter((r): r is PromiseRejectedResult => r.status === 'rejected');
      if (failed.length > 0) {
        const firstErr = failed[0].reason;
        const msg = firstErr instanceof Error ? firstErr.message : '部分状态请求失败';
        flash('err', `刷新失败：${msg}`);
      } else if (modelsDirtyRef.current || proxyDirtyRef.current) {
        flash('ok', '后台状态已刷新（已保留尚未保存的表单草稿）');
      } else {
        flash('ok', '后台状态与配置已刷新');
      }
    } finally {
      setRefreshing(false);
    }
  };

  const handleDiscardModelsDraft = () => {
    const base = serverSettingsRef.current;
    modelsDirtyRef.current = false;
    setModelsDirty(false);
    setEmbApiKeyInput('');
    setVisApiKeyInput('');
    if (base) {
      setSettings((prev) =>
        prev
          ? {
              ...prev,
              embedding: base.embedding,
              vision: base.vision,
              workers: base.workers,
            }
          : base
      );
    }
    loadSettings().catch(() => {});
    flash('ok', '已放弃未保存的模型与并发草稿，恢复为服务端配置');
  };

  const handleDiscardProxyDraft = () => {
    const base = serverSettingsRef.current;
    proxyDirtyRef.current = false;
    setProxyDirty(false);
    if (base) {
      setSettings((prev) => (prev ? { ...prev, proxy: base.proxy } : base));
      setProxyDomainsText((base?.proxy?.domains || []).join(', '));
    }
    loadSettings().catch(() => {});
    flash('ok', '已放弃未保存的代理草稿，恢复为服务端配置');
  };

  useEffect(() => {
    loadSettings().catch(() => {});
    loadHealth().catch(() => {});
    loadTokens().catch(() => {});
  }, []);

  useEffect(() => {
    if (tab !== 'health') return;
    const timer = setInterval(() => {
      loadHealth().catch(() => {});
    }, 5000);
    return () => clearInterval(timer);
  }, [tab]);

  const buildPairUri = (token: string, lan: string, wan: string) => {
    const params = new URLSearchParams();
    if (lan.trim()) params.set('lan', lan.trim());
    if (wan.trim()) params.set('wan', wan.trim());
    params.set('token', token);
    return `indexrecord-nas://pair?${params.toString()}`;
  };

  const handleSaveModelSettings = async (e?: React.FormEvent) => {
    e?.preventDefault();
    if (!settings || savingModels) return;
    setSavingModels(true);
    try {
      const patch = {
        embedding: {
          ...settings.embedding,
          api_key: embApiKeyInput.trim() ? embApiKeyInput.trim() : null,
        },
        vision: {
          ...settings.vision,
          api_key: visApiKeyInput.trim() ? visApiKeyInput.trim() : null,
        },
        workers: settings.workers,
      };
      const res = await api.updateAdminSettings(patch);
      serverSettingsRef.current = res.settings;
      modelsDirtyRef.current = false;
      setModelsDirty(false);
      setSettings((prev) => ({
        ...res.settings,
        proxy: proxyDirtyRef.current && prev ? prev.proxy : res.settings.proxy,
      }));
      if (!proxyDirtyRef.current) {
        setProxyDomainsText((res.settings?.proxy?.domains || []).join(', '));
      }
      setEmbApiKeyInput('');
      setVisApiKeyInput('');

      const notes: string[] = [];
      if (res.shadowRebuildStarted) {
        notes.push('检测到文本向量模型变更，已自动拉起后台影子重建（旧索引继续服务）');
      }
      if (res.visionChanged) {
        const requeued = Number(res.visionRequeued || 0);
        notes.push(
          requeued > 0
            ? `视觉模型已变更，已自动重排 ${requeued} 张归档图重建视觉向量`
            : '视觉模型配置已变更并生效'
        );
      }
      flash('ok', notes.length > 0 ? `模型与并发配置已保存：${notes.join('；')}` : '模型与并发配置已安全保存');
      loadHealth().catch(() => {});
    } catch (err) {
      flash('err', err instanceof Error ? err.message : '保存模型与并发配置失败');
    } finally {
      setSavingModels(false);
    }
  };

  const handleSaveProxySettings = async () => {
    if (!settings || savingProxy) return;
    setSavingProxy(true);
    try {
      const patch = {
        proxy: {
          ...settings.proxy,
          domains: proxyDomainsText
            .split(/[,，\n]+/)
            .map((s) => s.trim())
            .filter(Boolean),
        },
      };
      const res = await api.updateAdminSettings(patch);
      serverSettingsRef.current = res.settings;
      proxyDirtyRef.current = false;
      setProxyDirty(false);
      setSettings((prev) => {
        if (!prev) return res.settings;
        return {
          ...res.settings,
          embedding: modelsDirtyRef.current ? prev.embedding : res.settings.embedding,
          vision: modelsDirtyRef.current ? prev.vision : res.settings.vision,
          workers: modelsDirtyRef.current ? prev.workers : res.settings.workers,
          proxy: res.settings.proxy,
        };
      });
      setProxyDomainsText((res.settings?.proxy?.domains || []).join(', '));
      flash('ok', '抓图代理配置已安全保存');
      loadHealth().catch(() => {});
    } catch (err) {
      flash('err', err instanceof Error ? err.message : '保存代理配置失败');
    } finally {
      setSavingProxy(false);
    }
  };

  const handleTestModel = async (target: 'embedding' | 'vision') => {
    if (!settings) return;
    setTestingTarget(target);
    setTestResult(null);
    try {
      const cfg = target === 'embedding' ? settings.embedding : settings.vision;
      const keyInput = target === 'embedding' ? embApiKeyInput : visApiKeyInput;
      const res = await api.testModel({
        target,
        provider: cfg.provider,
        base_url: cfg.base_url,
        api_key: keyInput.trim() || undefined,
        model: cfg.model,
        dimensions: Number(cfg.dimensions || 0),
        timeout_seconds: Number(cfg.timeout_seconds || 20),
      });
      setTestResult({ ok: res.ok, message: res.message });
      if (res.ok && res.dimensions > 0 && Number(cfg.dimensions || 0) !== res.dimensions) {
        updateModelsDraft((prev) => ({
          ...prev,
          [target]: { ...prev[target], dimensions: res.dimensions },
        }));
      }
    } catch (err) {
      setTestResult({ ok: false, message: err instanceof Error ? err.message : '测试异常' });
    } finally {
      setTestingTarget(null);
    }
  };

  const handleRebuild = async (scope: 'fts' | 'vector_shadow' | 'all') => {
    if (rebuildingRef.current) return;
    rebuildingRef.current = true;
    setRebuildingScope(scope);
    try {
      const res = await api.rebuildIndex(scope);
      flash(
        'ok',
        res.vector_shadow?.message ||
          (res.fts
            ? `FTS5 精确索引重建完成（${res.fts.records_indexed ?? 0} 条记录，${res.fts.ocr_indexed ?? 0} 条 OCR）`
            : `索引重建完成 (${scope})`)
      );
      loadHealth().catch(() => {});
    } catch (err) {
      flash('err', err instanceof Error ? err.message : '重建触发失败');
    } finally {
      rebuildingRef.current = false;
      setRebuildingScope(null);
    }
  };

  const handleQueueAction = async (action: 'pause' | 'resume' | 'retry-failed', queue: 'all' | 'media' | 'ocr' | 'vector') => {
    try {
      await api.queueAction(action, queue);
      flash('ok', `已执行队列操作：${action} (${queue})`);
      loadHealth().catch(() => {});
    } catch (err) {
      flash('err', err instanceof Error ? err.message : '队列操作失败');
    }
  };

  const handleCreateToken = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!newTokenName.trim()) return;
    try {
      const res = await api.createToken(newTokenName.trim());
      const seq = ++qrSeqRef.current;
      const pairUri = buildPairUri(res.token, lanHint, wanHint);
      const qrDataUrl = await QRCode.toDataURL(pairUri, { width: 220, margin: 1 });
      if (seq !== qrSeqRef.current) return;
      setCreatedToken({ name: res.name, token: res.token, qrDataUrl, pairUri });
      setNewTokenName('');
      loadTokens().catch(() => {});
      flash('ok', '同步令牌已签发（明文仅本次显示，请立即保存或扫码配对）');
    } catch (err) {
      flash('err', err instanceof Error ? err.message : '令牌创建失败');
    }
  };

  const handleRevokeToken = async (tokenRow: ApiTokenRow) => {
    if (revokingTokenId !== null) return;
    setRevokingTokenId(tokenRow.id);
    try {
      await api.revokeToken(tokenRow.id);
      await loadTokens().catch(() => {});
      flash('ok', `已吊销令牌 ${tokenRow.name}`);
    } catch (err) {
      flash('err', err instanceof Error ? err.message : `吊销令牌 ${tokenRow.name} 失败`);
    } finally {
      setRevokingTokenId(null);
    }
  };

  const handleRegenerateQr = async (lan: string, wan: string) => {
    setLanHint(lan);
    setWanHint(wan);
    if (!createdToken) return;
    const targetToken = createdToken.token;
    const seq = ++qrSeqRef.current;
    try {
      const pairUri = buildPairUri(targetToken, lan, wan);
      const qrDataUrl = await QRCode.toDataURL(pairUri, { width: 220, margin: 1 });
      if (seq !== qrSeqRef.current) return;
      setCreatedToken((prev) => (prev && prev.token === targetToken ? { ...prev, pairUri, qrDataUrl } : prev));
    } catch (err) {
      if (seq === qrSeqRef.current) {
        flash('err', err instanceof Error ? err.message : '配对二维码生成失败');
      }
    }
  };

  const handleZipUpload = async (file: File | undefined) => {
    if (!file) return;
    setImporting(true);
    try {
      const res = await api.importZip(file);
      flash(
        'ok',
        `导入完成：新增 ${res.records_inserted} 条、合并 ${res.records_merged} 条、快照 ${res.snapshots_inserted} 份`
      );
      onDataImported();
      loadHealth().catch(() => {});
    } catch (err) {
      flash('err', err instanceof Error ? err.message : '导入失败');
    } finally {
      setImporting(false);
    }
  };

  const handleBackupNow = async () => {
    try {
      const res = await api.backupNow();
      flash('ok', `在线热备成功：${res.filename} (${formatBytes(res.size)})`);
      loadHealth().catch(() => {});
    } catch (err) {
      flash('err', err instanceof Error ? err.message : '热备失败');
    }
  };

  const handleChangePassword = async (e: React.FormEvent) => {
    e.preventDefault();
    try {
      await api.changePassword(curPass, newPass);
      setCurPass('');
      setNewPass('');
      flash('ok', '管理员口令已更新，所有旧会话已失效');
    } catch (err) {
      flash('err', err instanceof Error ? err.message : '修改口令失败');
    }
  };

  const handleThemeChange = (choice: ThemeChoice) => {
    setThemeChoice(choice);
    applyThemeChoice(choice);
  };

  return (
    <section style={{ display: 'flex', flexDirection: 'column', height: '100%', overflow: 'hidden' }}>
      <header className="detail-topbar">
        <div style={{ display: 'flex', alignItems: 'center', gap: 10 }}>
          <button type="button" className="btn-icon mobile-only" onClick={onOpenMobileMenu} aria-label="打开菜单">
            <Menu size={18} />
          </button>
          <h2 style={{ margin: 0, fontSize: 16, fontWeight: 650 }}>NAS 控制中心</h2>
        </div>
        <button type="button" className="btn" disabled={refreshing} onClick={handleRefreshAll}>
          <RefreshCw size={14} />
          {refreshing ? '刷新中…' : '刷新状态'}
        </button>
      </header>

      <div className="control-wrap">
        <div className="control-inner">
          <div className="tabs-bar" role="tablist">
            <button
              type="button"
              role="tab"
              aria-selected={tab === 'models'}
              className={`pill-btn ${tab === 'models' ? 'active' : ''}`}
              onClick={() => setTab('models')}
            >
              <Cpu size={14} />
              模型与并发配置
            </button>
            <button
              type="button"
              role="tab"
              aria-selected={tab === 'health'}
              className={`pill-btn ${tab === 'health' ? 'active' : ''}`}
              onClick={() => setTab('health')}
            >
              <Activity size={14} />
              健康监控与队列
            </button>
            <button
              type="button"
              role="tab"
              aria-selected={tab === 'sync'}
              className={`pill-btn ${tab === 'sync' ? 'active' : ''}`}
              onClick={() => setTab('sync')}
            >
              <Shield size={14} />
              同步配对与安全
            </button>
          </div>

          {notice && (
            <div
              role="status"
              style={{
                marginBottom: 16,
                padding: '10px 14px',
                borderRadius: 'var(--radius-md)',
                background: notice.kind === 'ok' ? 'var(--status-ok-soft)' : 'var(--status-err-soft)',
                color: notice.kind === 'ok' ? 'var(--status-ok)' : 'var(--status-err)',
                fontSize: 13,
                fontWeight: 550,
              }}
            >
              {notice.text}
            </div>
          )}

          {/* TAB 1: MODELS & WORKERS */}
          {tab === 'models' && settings && (
            <form onSubmit={handleSaveModelSettings}>
              <div className="card-panel">
                <h3>文本语义向量模型 (Embedding)</h3>
                <div className="form-grid">
                  <div className="field">
                    <label>服务提供方</label>
                    <select
                      className="select"
                      value={settings.embedding.provider}
                      onChange={(e) =>
                        updateModelsDraft((prev) => ({
                          ...prev,
                          embedding: { ...prev.embedding, provider: e.target.value },
                        }))
                      }
                    >
                      <option value="disabled">禁用（仅使用 FTS5 精确与 OCR）</option>
                      <option value="ollama">Ollama（局域网/宿主机）</option>
                      <option value="openai_compatible">OpenAI 兼容接口 (/v1/embeddings)</option>
                      <option value="local_onnx">容器内置 ONNX (FastEmbed)</option>
                    </select>
                  </div>

                  <div className="field">
                    <label>接口 Base URL</label>
                    <input
                      className="input"
                      value={settings.embedding.base_url}
                      disabled={settings.embedding.provider === 'disabled' || settings.embedding.provider === 'local_onnx'}
                      onChange={(e) =>
                        updateModelsDraft((prev) => ({
                          ...prev,
                          embedding: { ...prev.embedding, base_url: e.target.value },
                        }))
                      }
                      placeholder="http://host.docker.internal:11434"
                    />
                  </div>

                  <div className="field">
                    <label>模型名称</label>
                    <input
                      className="input"
                      value={settings.embedding.model}
                      disabled={settings.embedding.provider === 'disabled'}
                      onChange={(e) =>
                        updateModelsDraft((prev) => ({
                          ...prev,
                          embedding: { ...prev.embedding, model: e.target.value },
                        }))
                      }
                      placeholder="bge-m3 / text-embedding-3-small"
                    />
                  </div>

                  <div className="field">
                    <label>API Key {settings.embedding.api_key_configured ? '（已配置，留空保持不变）' : '（可选）'}</label>
                    <input
                      type="password"
                      className="input"
                      value={embApiKeyInput}
                      disabled={settings.embedding.provider !== 'openai_compatible' && settings.embedding.provider !== 'ollama'}
                      onChange={(e) => {
                        setEmbApiKeyInput(e.target.value);
                        modelsDirtyRef.current = true;
                        setModelsDirty(true);
                      }}
                      placeholder={settings.embedding.api_key_configured ? '••••••••' : '如需鉴权请填写'}
                    />
                  </div>

                  <div className="field">
                    <label>向量维度（0 表示实测自动识别）</label>
                    <input
                      type="number"
                      className="input"
                      min={0}
                      max={8192}
                      value={settings.embedding.dimensions}
                      onChange={(e) =>
                        updateModelsDraft((prev) => ({
                          ...prev,
                          embedding: { ...prev.embedding, dimensions: Number(e.target.value) },
                        }))
                      }
                    />
                  </div>

                  <div className="field">
                    <label>长文分块长度（字符，与手机端默认 500 对齐）</label>
                    <input
                      type="number"
                      className="input"
                      min={100}
                      max={4000}
                      value={settings.embedding.chunk_size}
                      onChange={(e) =>
                        updateModelsDraft((prev) => ({
                          ...prev,
                          embedding: { ...prev.embedding, chunk_size: Number(e.target.value) },
                        }))
                      }
                    />
                  </div>
                </div>

                <div style={{ display: 'flex', flexWrap: 'wrap', gap: 10, alignItems: 'center', marginTop: 14 }}>
                  <button
                    type="button"
                    className="btn"
                    disabled={testingTarget !== null}
                    onClick={() => handleTestModel('embedding')}
                  >
                    {testingTarget === 'embedding' ? '正在实测连接…' : '测试连接 & 实测维度/耗时'}
                  </button>
                  <button
                    type="button"
                    className="btn"
                    disabled={rebuildingScope !== null || Boolean(health?.queues.vector.active_index.shadow_rebuild.active)}
                    onClick={() => handleRebuild('vector_shadow')}
                  >
                    {rebuildingScope === 'vector_shadow'
                      ? '正在触发影子重建…'
                      : health?.queues.vector.active_index.shadow_rebuild.active
                      ? '影子重建进行中…'
                      : '后台影子重建向量索引'}
                  </button>
                  <button
                    type="button"
                    className="btn"
                    disabled={rebuildingScope !== null}
                    onClick={() => handleRebuild('fts')}
                  >
                    {rebuildingScope === 'fts' ? '正在重建 FTS5 索引…' : '重建 FTS5 精确索引'}
                  </button>
                </div>

                {testResult && (
                  <div
                    style={{
                      marginTop: 12,
                      padding: '8px 12px',
                      borderRadius: 'var(--radius-sm)',
                      fontSize: 12.5,
                      background: testResult.ok ? 'var(--status-ok-soft)' : 'var(--status-err-soft)',
                      color: testResult.ok ? 'var(--status-ok)' : 'var(--status-err)',
                    }}
                  >
                    {testResult.message}
                  </div>
                )}
              </div>

              <div className="card-panel">
                <h3>多模态视觉向量模型（以文搜图 · 性能与占用平衡）</h3>
                <div className="filter-strip" style={{ marginBottom: 12 }}>
                  <button
                    type="button"
                    className="pill-btn"
                    onClick={() =>
                      updateModelsDraft((prev) => ({
                        ...prev,
                        vision: {
                          ...prev.vision,
                          provider: 'local_onnx',
                          model: 'google/siglip2-base-patch16-224-int8',
                          dimensions: 768,
                        },
                      }))
                    }
                  >
                    一键预设：SigLIP2 INT8 多语言（推荐 · 中文最强 · 768维 · 仅360MB极省内存）
                  </button>
                  <button
                    type="button"
                    className="pill-btn"
                    onClick={() =>
                      updateModelsDraft((prev) => ({
                        ...prev,
                        vision: {
                          ...prev.vision,
                          provider: 'local_onnx',
                          model: 'Qdrant/clip-ViT-B-32',
                          dimensions: 512,
                        },
                      }))
                    }
                  >
                    一键预设：CLIP-B/32 极轻版（仅 0.59 GB · 512维 · 偏英文）
                  </button>
                </div>
                <div className="form-grid">
                  <div className="field">
                    <label>视觉模型提供方</label>
                    <select
                      className="select"
                      value={settings.vision.provider}
                      onChange={(e) =>
                        updateModelsDraft((prev) => ({
                          ...prev,
                          vision: { ...prev.vision, provider: e.target.value },
                        }))
                      }
                    >
                      <option value="disabled">禁用</option>
                      <option value="local_onnx">容器内置 ONNX 双塔（推荐 · 零显存挤占 · 空闲自动卸载）</option>
                      <option value="ollama">Ollama 多模态接口</option>
                      <option value="openai_compatible">OpenAI 兼容多模态 Embedding</option>
                    </select>
                  </div>
                  <div className="field">
                    <label>接口 Base URL</label>
                    <input
                      className="input"
                      value={settings.vision.base_url}
                      disabled={settings.vision.provider === 'disabled' || settings.vision.provider === 'local_onnx'}
                      onChange={(e) =>
                        updateModelsDraft((prev) => ({
                          ...prev,
                          vision: { ...prev.vision, base_url: e.target.value },
                        }))
                      }
                    />
                  </div>
                  <div className="field">
                    <label>视觉模型名</label>
                    <input
                      className="input"
                      value={settings.vision.model}
                      disabled={settings.vision.provider === 'disabled'}
                      onChange={(e) =>
                        updateModelsDraft((prev) => ({
                          ...prev,
                          vision: { ...prev.vision, model: e.target.value },
                        }))
                      }
                      placeholder="google/siglip2-base-patch16-224-int8"
                    />
                  </div>
                  <div className="field">
                    <label>API Key {settings.vision.api_key_configured ? '（已配置）' : '（可选）'}</label>
                    <input
                      type="password"
                      className="input"
                      value={visApiKeyInput}
                      disabled={settings.vision.provider === 'disabled' || settings.vision.provider === 'local_onnx'}
                      onChange={(e) => {
                        setVisApiKeyInput(e.target.value);
                        modelsDirtyRef.current = true;
                        setModelsDirty(true);
                      }}
                      placeholder={settings.vision.api_key_configured ? '••••••••' : ''}
                    />
                  </div>
                </div>
                <div style={{ marginTop: 12, display: 'flex', flexWrap: 'wrap', gap: 10, alignItems: 'center' }}>
                  <button
                    type="button"
                    className="btn"
                    disabled={testingTarget !== null || settings.vision.provider === 'disabled'}
                    onClick={() => handleTestModel('vision')}
                  >
                    {testingTarget === 'vision' ? '正在测试视觉模型…' : '测试视觉模型连通性'}
                  </button>
                  <span style={{ fontSize: 12, color: 'var(--ink-muted)' }}>
                    SigLIP2 INT8 图像塔约 90 MB（双塔合计约 360 MB 且互斥按需加载），与独立文本向量服务互不抢显存，空闲 3 分钟（180 秒）自动卸载释放内存。
                  </span>
                </div>
              </div>

              <div className="card-panel">
                <h3>后台并发与闲时资源策略（保护 NAS 影音与其他容器）</h3>
                <div className="form-grid">
                  <div className="field">
                    <label>原图防盗链抓图并发 (默认 4)</label>
                    <input
                      type="number"
                      className="input"
                      min={1}
                      max={16}
                      value={settings.workers.media_concurrency}
                      onChange={(e) =>
                        updateModelsDraft((prev) => ({
                          ...prev,
                          workers: { ...prev.workers, media_concurrency: Number(e.target.value) },
                        }))
                      }
                    />
                  </div>
                  <div className="field">
                    <label>RapidOCR 识图并发 (默认 1)</label>
                    <input
                      type="number"
                      className="input"
                      min={1}
                      max={8}
                      value={settings.workers.ocr_concurrency}
                      onChange={(e) =>
                        updateModelsDraft((prev) => ({
                          ...prev,
                          workers: { ...prev.workers, ocr_concurrency: Number(e.target.value) },
                        }))
                      }
                    />
                  </div>
                  <div className="field">
                    <label>向量推理并发 (默认 2)</label>
                    <input
                      type="number"
                      className="input"
                      min={1}
                      max={8}
                      value={settings.workers.vector_concurrency}
                      onChange={(e) =>
                        updateModelsDraft((prev) => ({
                          ...prev,
                          workers: { ...prev.workers, vector_concurrency: Number(e.target.value) },
                        }))
                      }
                    />
                  </div>
                </div>

                <div style={{ display: 'flex', flexWrap: 'wrap', gap: 18, marginTop: 14 }}>
                  <label style={{ display: 'inline-flex', alignItems: 'center', gap: 7, fontSize: 13 }}>
                    <input
                      type="checkbox"
                      checked={Boolean(settings.workers.media_archive_enabled)}
                      onChange={(e) =>
                        updateModelsDraft((prev) => ({
                          ...prev,
                          workers: { ...prev.workers, media_archive_enabled: e.target.checked },
                        }))
                      }
                    />
                    自动归档原图并生成 WebP 缩略图
                  </label>
                  <label style={{ display: 'inline-flex', alignItems: 'center', gap: 7, fontSize: 13 }}>
                    <input
                      type="checkbox"
                      checked={Boolean(settings.workers.ocr_enabled)}
                      onChange={(e) =>
                        updateModelsDraft((prev) => ({
                          ...prev,
                          workers: { ...prev.workers, ocr_enabled: e.target.checked },
                        }))
                      }
                    />
                    启用 RapidOCR 识图建索引
                  </label>
                  <label style={{ display: 'inline-flex', alignItems: 'center', gap: 7, fontSize: 13 }}>
                    <input
                      type="checkbox"
                      checked={Boolean(settings.workers.night_boost_enabled)}
                      onChange={(e) =>
                        updateModelsDraft((prev) => ({
                          ...prev,
                          workers: { ...prev.workers, night_boost_enabled: e.target.checked },
                        }))
                      }
                    />
                    夜间闲时全速（01:00 - 06:00 并发翻倍）
                  </label>
                </div>

                <div style={{ marginTop: 18, display: 'flex', flexWrap: 'wrap', gap: 10, alignItems: 'center' }}>
                  <button type="submit" className="btn btn-primary" disabled={savingModels}>
                    {savingModels ? '正在保存…' : '保存模型与并发配置'}
                  </button>
                  {modelsDirty && (
                    <>
                      <button type="button" className="btn" disabled={savingModels} onClick={handleDiscardModelsDraft}>
                        放弃未保存修改
                      </button>
                      <span style={{ fontSize: 12, color: 'var(--status-warn)' }}>存在未保存草稿</span>
                    </>
                  )}
                </div>
              </div>
            </form>
          )}

          {/* TAB 2: HEALTH & QUEUES */}
          {tab === 'health' && health && (
            <>
              <div className="health-grid">
                {health.checks.map((c) => (
                  <div key={c.id} className="health-tile">
                    <div style={{ display: 'flex', alignItems: 'center', gap: 8, fontWeight: 650 }}>
                      <span className={`status-dot ${c.status}`} />
                      <span>{c.label}</span>
                    </div>
                    <div style={{ fontSize: 12.5, color: 'var(--ink-secondary)' }}>{c.detail}</div>
                  </div>
                ))}
              </div>

              <div className="card-panel">
                <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', flexWrap: 'wrap', gap: 8, marginBottom: 14 }}>
                  <h3 style={{ margin: 0 }}>四大后台处理队列</h3>
                  <div style={{ display: 'flex', gap: 6, flexWrap: 'wrap' }}>
                    <button type="button" className="btn" onClick={() => handleQueueAction('pause', 'all')}>
                      <Pause size={13} /> 全部暂停
                    </button>
                    <button type="button" className="btn" onClick={() => handleQueueAction('resume', 'all')}>
                      <Play size={13} /> 全部恢复
                    </button>
                    <button type="button" className="btn" onClick={() => handleQueueAction('retry-failed', 'all')}>
                      <RotateCcw size={13} /> 仅重试失败项
                    </button>
                  </div>
                </div>

                <div style={{ marginBottom: 14, padding: '10px 12px', borderRadius: 'var(--radius-sm)', background: 'var(--bg-canvas)' }}>
                  <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', fontSize: 13 }}>
                    <strong>数据入库与同步队列（单写者 WAL 事务 ACK）</strong>
                    <span style={{ fontSize: 12, color: 'var(--ink-secondary)' }}>
                      累计 {health.queues.ingest.records} 条记录 · {health.queues.ingest.snapshots} 份快照
                    </span>
                  </div>
                  <div style={{ fontSize: 11.5, color: 'var(--ink-muted)', marginTop: 4 }}>
                    {health.queues.ingest.last_sync
                      ? `最近入库：${String(health.queues.ingest.last_sync.device_name || '设备')} · ${formatTime(Number(health.queues.ingest.last_sync.created_at || 0))} · ${formatProtocolSegment(health.queues.ingest.last_sync)}新增 ${Number(health.queues.ingest.last_sync.records_inserted || 0)} / 合并 ${Number(health.queues.ingest.last_sync.records_merged || 0)} / 快照 ${Number(health.queues.ingest.last_sync.snapshots_inserted || 0)}`
                      : '尚无同步写入记录'}
                  </div>
                </div>

                {(() => {
                  const visDone = Number(health.queues.vector.vision?.done ?? 0);
                  const visPending = Number(health.queues.vector.vision?.pending ?? 0);
                  const visFailed = Number(health.queues.vector.vision?.failed ?? 0);
                  const visCount = Number(health.queues.vector.active_index.vision?.count ?? 0);
                  const visDim = Number(health.queues.vector.active_index.vision?.dimensions ?? 0);
                  const visDisabled = settings?.vision?.provider === 'disabled';
                  const visStatusSuffix = health.queues.paused.vector
                    ? '（已暂停）'
                    : visDisabled
                    ? '（已禁用）'
                    : visPending > 0
                    ? '（索引中）'
                    : '（已就绪）';
                  const queueRows: {
                    id: string;
                    controlKey: 'media' | 'ocr' | 'vector';
                    label: string;
                    statusSuffix?: string;
                    done: number;
                    total: number;
                    meta: string;
                  }[] = [
                    {
                      id: 'media',
                      controlKey: 'media',
                      label: '原图防盗链归档',
                      done: health.queues.media.done,
                      total: Math.max(1, health.queues.media.total - health.queues.media.gone),
                      meta: `完成 ${health.queues.media.done} · 待处理 ${health.queues.media.pending} · 失败 ${health.queues.media.failed} · 404失效 ${health.queues.media.gone}`,
                    },
                    {
                      id: 'ocr',
                      controlKey: 'ocr',
                      label: 'RapidOCR 识图',
                      done: health.queues.ocr.done,
                      total: Math.max(1, health.queues.ocr.done + health.queues.ocr.pending + health.queues.ocr.failed),
                      meta: `完成 ${health.queues.ocr.done} · 待处理 ${health.queues.ocr.pending} · 失败 ${health.queues.ocr.failed}`,
                    },
                    {
                      id: 'vector_text',
                      controlKey: 'vector',
                      label: '文本语义向量化',
                      done: health.queues.vector.done,
                      total: Math.max(1, health.queues.vector.done + health.queues.vector.pending + health.queues.vector.failed),
                      meta: `完成 ${health.queues.vector.done} · 待处理 ${health.queues.vector.pending} · 失败 ${health.queues.vector.failed} · 向量块 ${health.queues.vector.active_index.text.count}`,
                    },
                    {
                      id: 'vector_vision',
                      controlKey: 'vector',
                      label: '视觉以文搜图索引',
                      statusSuffix: visStatusSuffix,
                      done: visDone,
                      total: Math.max(1, visDone + visPending + visFailed),
                      meta: `完成 ${visDone} · 待处理 ${visPending}${visFailed > 0 ? ` · 失败 ${visFailed}` : ''} · 视觉向量 ${visCount}${visDim > 0 ? ` (${visDim}维)` : ''}`,
                    },
                  ];
                  return queueRows.map((q) => {
                    const pct = Math.min(100, Math.round((q.done / q.total) * 100));
                    const paused = health.queues.paused[q.controlKey];
                    const suffix = q.statusSuffix ?? (paused ? '（已暂停）' : '');
                    return (
                      <div key={q.id} style={{ marginBottom: 14 }}>
                        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 8, flexWrap: 'wrap', marginBottom: 5, fontSize: 13 }}>
                          <strong>
                            {q.label} {suffix}
                          </strong>
                          <div style={{ display: 'inline-flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
                            <span style={{ fontSize: 12, color: 'var(--ink-secondary)' }}>{q.meta}</span>
                            <button
                              type="button"
                              className="pill-btn"
                              onClick={() => handleQueueAction(paused ? 'resume' : 'pause', q.controlKey)}
                            >
                              {paused ? '恢复' : '暂停'}
                            </button>
                            <button
                              type="button"
                              className="pill-btn"
                              onClick={() => handleQueueAction('retry-failed', q.controlKey)}
                            >
                              重试失败
                            </button>
                          </div>
                        </div>
                        <div className="progress-track">
                          <div className="progress-fill" style={{ width: `${pct}%` }} />
                        </div>
                      </div>
                    );
                  });
                })()}

                {health.queues.vector.active_index.shadow_rebuild.active && (
                  <div style={{ padding: '10px 12px', borderRadius: 'var(--radius-sm)', background: 'var(--status-warn-soft)', color: 'var(--status-warn)', fontSize: 12.5 }}>
                    影子向量索引后台重建进行中：{health.queues.vector.active_index.shadow_rebuild.processed} /{' '}
                    {health.queues.vector.active_index.shadow_rebuild.total}（重建完成前旧索引持续提供服务）
                  </div>
                )}

                {!health.queues.vector.active_index.shadow_rebuild.active &&
                  health.queues.vector.active_index.shadow_rebuild.last_error && (
                    <div style={{ marginTop: 10, padding: '10px 12px', borderRadius: 'var(--radius-sm)', background: 'var(--status-err-soft)', color: 'var(--status-err)', fontSize: 12.5 }}>
                      上次影子向量重建异常：{health.queues.vector.active_index.shadow_rebuild.last_error}
                    </div>
                  )}

                {health.circuit_breakers.length > 0 && (
                  <div style={{ marginTop: 10, padding: '10px 12px', borderRadius: 'var(--radius-sm)', background: 'var(--status-warn-soft)', color: 'var(--status-warn)', fontSize: 12.5 }}>
                    域名限流熔断中：{health.circuit_breakers.map((b) => `${b.host} (${b.reason}，剩余 ${b.remaining_seconds}s)`).join('；')}
                  </div>
                )}
              </div>

              <div className="card-panel">
                <h3 style={{ display: 'flex', alignItems: 'center', gap: 7 }}>
                  <HardDrive size={16} />
                  存储空间拆分（数据卷合计 {formatBytes(health.storage.total_data_bytes)}）
                </h3>
                <div className="form-grid" style={{ marginBottom: 14 }}>
                  {[
                    ['主权威库 (archive.sqlite)', health.storage.breakdown.archive_db],
                    ['FTS5 派生检索库', health.storage.breakdown.fts_db],
                    ['向量索引文件', health.storage.breakdown.vectors],
                    ['归档原图库', health.storage.breakdown.media_orig],
                    ['WebP 缩略图库', health.storage.breakdown.media_thumb],
                    ['每日热备滚动存档', health.storage.breakdown.backups],
                  ].map(([label, sz]) => (
                    <div key={String(label)} style={{ padding: '10px 12px', borderRadius: 'var(--radius-sm)', background: 'var(--bg-canvas)' }}>
                      <div style={{ fontSize: 12, color: 'var(--ink-secondary)' }}>{label}</div>
                      <div style={{ fontSize: 15, fontWeight: 650, marginTop: 2 }}>{formatBytes(Number(sz))}</div>
                    </div>
                  ))}
                </div>
                {health.storage.by_platform.length > 0 && (
                  <div style={{ fontSize: 12.5, color: 'var(--ink-secondary)' }}>
                    <strong>按平台记录数：</strong>
                    {health.storage.by_platform
                      .map((p) => `${platformDisplayName(p.platform)} ${p.count} (${formatBytes(p.text_bytes)})`)
                      .join(' · ')}
                  </div>
                )}
              </div>

              <div className="card-panel">
                <h3>结构化运行日志（近 100 条）</h3>
                {health.alerts.length === 0 ? (
                  <div style={{ fontSize: 12.5, color: 'var(--ink-muted)' }}>暂无告警记录，系统运行平稳。</div>
                ) : (
                  <div style={{ maxHeight: 260, overflowY: 'auto', fontFamily: 'var(--font-mono)', fontSize: 12 }}>
                    {health.alerts.map((a, idx) => (
                      <div
                        key={idx}
                        style={{
                          padding: '5px 0',
                          borderBottom: '1px solid var(--border-subtle)',
                          color:
                            a.level === 'error'
                              ? 'var(--status-err)'
                              : a.level === 'warn'
                              ? 'var(--status-warn)'
                              : 'var(--ink-secondary)',
                        }}
                      >
                        [{formatTime(a.timestamp)}] [{a.component}] {a.message}
                      </div>
                    ))}
                  </div>
                )}
              </div>
            </>
          )}

          {/* TAB 3: SYNC, PAIRING, PROXY & SECURITY */}
          {tab === 'sync' && (
            <>
              <div className="card-panel">
                <h3 style={{ display: 'flex', alignItems: 'center', gap: 7 }}>
                  <KeyRound size={16} />
                  手机端 Bearer Token 签发与离线扫码配对
                </h3>
                <form onSubmit={handleCreateToken} style={{ display: 'flex', flexWrap: 'wrap', gap: 10, marginBottom: 14 }}>
                  <input
                    className="input"
                    style={{ maxWidth: 260 }}
                    placeholder="设备名称（如 Xiaomi 15）"
                    value={newTokenName}
                    onChange={(e) => setNewTokenName(e.target.value)}
                    required
                  />
                  <button type="submit" className="btn btn-primary">
                    生成新同步令牌
                  </button>
                </form>

                {createdToken && (
                  <div
                    style={{
                      padding: 16,
                      borderRadius: 'var(--radius-md)',
                      border: '1px solid var(--accent)',
                      background: 'var(--bg-canvas)',
                      marginBottom: 16,
                    }}
                  >
                    <div style={{ fontWeight: 650, color: 'var(--accent)', marginBottom: 8 }}>
                      已生成令牌「{createdToken.name}」— 明文仅展示这一次！
                    </div>
                    <div style={{ display: 'flex', flexWrap: 'wrap', gap: 18, alignItems: 'flex-start' }}>
                      <img
                        src={createdToken.qrDataUrl}
                        alt="手机配对二维码"
                        style={{ width: 170, height: 170, borderRadius: 8, background: '#fff', padding: 6 }}
                      />
                      <div style={{ flex: 1, minWidth: 240, display: 'flex', flexDirection: 'column', gap: 8 }}>
                        <div className="field">
                          <label>局域网直连地址（填入二维码）</label>
                          <input
                            className="input"
                            value={lanHint}
                            onChange={(e) => handleRegenerateQr(e.target.value, wanHint)}
                            placeholder="http://192.168.x.x:8787"
                          />
                        </div>
                        <div className="field">
                          <label>外网 HTTPS 域名（可选，填入二维码）</label>
                          <input
                            className="input"
                            value={wanHint}
                            onChange={(e) => handleRegenerateQr(lanHint, e.target.value)}
                            placeholder="https://nas.example.com"
                          />
                        </div>
                        <div style={{ fontFamily: 'var(--font-mono)', fontSize: 12, wordBreak: 'break-all', padding: 8, background: 'var(--bg-surface)', borderRadius: 6 }}>
                          {createdToken.token}
                        </div>
                        <div style={{ display: 'flex', gap: 8 }}>
                          <button
                            type="button"
                            className="btn btn-primary"
                            onClick={async () => {
                              const ok = await copyTextToClipboard(createdToken.pairUri);
                              if (ok) {
                                if (copiedPairTimerRef.current !== null) {
                                  window.clearTimeout(copiedPairTimerRef.current);
                                }
                                setCopiedPair(true);
                                copiedPairTimerRef.current = window.setTimeout(() => {
                                  setCopiedPair(false);
                                  copiedPairTimerRef.current = null;
                                }, 1800);
                              } else {
                                flash('err', '浏览器阻止了自动复制，请长按上方令牌手动复制');
                              }
                            }}
                          >
                            {copiedPair ? <Check size={14} /> : <Copy size={14} />}
                            {copiedPair ? '已复制配对链接' : '复制一键配对链接（手机粘贴导入）'}
                          </button>
                        </div>
                      </div>
                    </div>
                  </div>
                )}

                {tokens.length === 0 ? (
                  <div style={{ fontSize: 12.5, color: 'var(--ink-muted)' }}>尚未签发手机同步令牌。</div>
                ) : (
                  <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
                    {tokens.map((t) => (
                      <div
                        key={t.id}
                        style={{
                          display: 'flex',
                          justifyContent: 'space-between',
                          alignItems: 'center',
                          padding: '9px 12px',
                          borderRadius: 'var(--radius-sm)',
                          background: 'var(--bg-canvas)',
                          opacity: t.revoked_at ? 0.55 : 1,
                        }}
                      >
                        <div>
                          <strong>{t.name}</strong>{' '}
                          <span style={{ fontFamily: 'var(--font-mono)', fontSize: 12, color: 'var(--ink-muted)' }}>
                            {t.token_prefix}
                          </span>
                          <div style={{ fontSize: 11.5, color: 'var(--ink-muted)' }}>
                            创建于 {formatTime(t.created_at)}
                            {t.last_used_at ? ` · 最近活跃 ${formatTime(t.last_used_at)}` : ' · 尚未使用'}
                            {t.revoked_at ? ` · 已于 ${formatTime(t.revoked_at)} 吊销` : ''}
                          </div>
                        </div>
                        {!t.revoked_at && (
                          <button
                            type="button"
                            className="btn btn-danger"
                            disabled={revokingTokenId === t.id}
                            onClick={() => handleRevokeToken(t)}
                          >
                            <Trash2 size={13} />
                            {revokingTokenId === t.id ? '吊销中…' : '吊销'}
                          </button>
                        )}
                      </div>
                    ))}
                  </div>
                )}

                {health?.queues.ingest.archive_id && (
                  <p style={{ color: 'var(--ink-secondary)', fontSize: 13 }}>
                    资料库标识 · <code>{health.queues.ingest.archive_id.slice(0, 8)}</code>
                  </p>
                )}
                {health?.queues.ingest.last_sync && (
                  <div
                    style={{
                      marginTop: 14,
                      padding: '10px 12px',
                      borderRadius: 'var(--radius-sm)',
                      background: 'var(--bg-canvas)',
                      fontSize: 12,
                      color: 'var(--ink-secondary)',
                    }}
                  >
                    <strong>最近一批同步</strong>
                    <div>{String(health.queues.ingest.last_sync.device_name || '未知设备')} · {formatTime(Number(health.queues.ingest.last_sync.created_at || 0))}</div>
                    <div>{formatProtocolSegment(health.queues.ingest.last_sync)}收到 {Number(health.queues.ingest.last_sync.records_received || 0)} 条记录，新增 {Number(health.queues.ingest.last_sync.records_inserted || 0)} 条，合并 {Number(health.queues.ingest.last_sync.records_merged || 0)} 条</div>
                    <div>{snapshotReceipt(health.queues.ingest.last_sync)}</div>
                  </div>
                )}
              </div>

              <BackupInbox />
              <div className="card-panel">
                <h3>历史备份导入与全量归档导出</h3>
                <div
                  onDragOver={(e) => {
                    e.preventDefault();
                    setDragOver(true);
                  }}
                  onDragLeave={() => setDragOver(false)}
                  onDrop={(e) => {
                    e.preventDefault();
                    setDragOver(false);
                    handleZipUpload(e.dataTransfer.files?.[0]);
                  }}
                  style={{
                    border: `2px dashed ${dragOver ? 'var(--accent)' : 'var(--border-strong)'}`,
                    borderRadius: 'var(--radius-md)',
                    padding: '22px 16px',
                    textAlign: 'center',
                    background: 'var(--bg-canvas)',
                    marginBottom: 14,
                  }}
                >
                  <Upload size={22} style={{ color: 'var(--accent)', marginBottom: 6 }} />
                  <div style={{ fontSize: 13.5, fontWeight: 550 }}>
                    {importing ? '正在流式导入 Zip 备份（防穿越/炸弹校验中）…' : '拖拽小茵记录 Backup Zip 到此处，或点击选择文件'}
                  </div>
                  <div style={{ fontSize: 12, color: 'var(--ink-muted)', marginTop: 4 }}>
                    兼容 BackupArchiveFormat v1，自动按 (platform, platformId) 幂等去重合并
                  </div>
                  <label className="btn" style={{ marginTop: 12, display: 'inline-flex' }}>
                    选择备份 Zip 文件
                    <input
                      type="file"
                      accept=".zip,application/zip"
                      hidden
                      disabled={importing}
                      onChange={(e) => {
                        const file = e.target.files?.[0];
                        e.target.value = '';
                        handleZipUpload(file);
                      }}
                    />
                  </label>
                </div>

                <div style={{ display: 'flex', flexWrap: 'wrap', gap: 10 }}>
                  <a className="btn" href="/api/v1/export/archive" download>
                    <Download size={14} /> 导出全量归档 (Backup Zip)
                  </a>
                  <a className="btn" href="/api/v1/export/markdown" download>
                    <Download size={14} /> 导出纯净 Markdown 包
                  </a>
                  <button type="button" className="btn" onClick={handleBackupNow}>
                    立即执行 SQLite 在线热备
                  </button>
                </div>
              </div>

              {settings && (
                <div className="card-panel">
                  <h3>境外平台抓图代理（按域名白名单走局域网代理）</h3>
                  <div className="form-grid">
                    <div className="field">
                      <label>代理地址（HTTP/SOCKS，留空直连）</label>
                      <input
                        className="input"
                        value={settings.proxy.http_proxy}
                        onChange={(e) => updateProxyDraft(e.target.value)}
                        placeholder="http://192.168.x.x:7890"
                      />
                    </div>
                    <div className="field">
                      <label>白名单域名（逗号或换行分隔）</label>
                      <input
                        className="input"
                        value={proxyDomainsText}
                        onChange={(e) => updateProxyDomainsDraft(e.target.value)}
                        placeholder="x.com, twimg.com, reddit.com, redd.it"
                      />
                    </div>
                  </div>
                  <div style={{ marginTop: 12, display: 'flex', flexWrap: 'wrap', gap: 10, alignItems: 'center' }}>
                    <button
                      type="button"
                      className="btn btn-primary"
                      disabled={savingProxy}
                      onClick={handleSaveProxySettings}
                    >
                      {savingProxy ? '正在保存…' : '保存代理配置'}
                    </button>
                    {proxyDirty && (
                      <>
                        <button type="button" className="btn" disabled={savingProxy} onClick={handleDiscardProxyDraft}>
                          放弃未保存修改
                        </button>
                        <span style={{ fontSize: 12, color: 'var(--status-warn)' }}>存在未保存草稿</span>
                      </>
                    )}
                  </div>
                </div>
              )}

              <div className="card-panel">
                <h3>外观主题与管理员口令</h3>
                <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8, marginBottom: 18 }}>
                  {(
                    [
                      ['system', '跟随系统'],
                      ['light', '浅色纸感'],
                      ['dark', '深色护眼'],
                    ] as const
                  ).map(([val, label]) => (
                    <button
                      key={val}
                      type="button"
                      className={`pill-btn ${themeChoice === val ? 'active' : ''}`}
                      onClick={() => handleThemeChange(val)}
                    >
                      {label}
                    </button>
                  ))}
                </div>

                <form onSubmit={handleChangePassword} style={{ display: 'flex', flexWrap: 'wrap', gap: 10 }}>
                  <input
                    type="password"
                    className="input"
                    style={{ maxWidth: 220 }}
                    placeholder="当前口令"
                    value={curPass}
                    onChange={(e) => setCurPass(e.target.value)}
                    required
                  />
                  <input
                    type="password"
                    className="input"
                    style={{ maxWidth: 220 }}
                    placeholder="新口令（至少 8 位）"
                    value={newPass}
                    onChange={(e) => setNewPass(e.target.value)}
                    minLength={8}
                    required
                  />
                  <button type="submit" className="btn">
                    更新管理员口令
                  </button>
                </form>
              </div>
            </>
          )}
        </div>
      </div>
    </section>
  );
};
