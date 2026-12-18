import React, { useState } from 'react';
import { Lock, ShieldCheck } from 'lucide-react';
import { api } from '../api/client';
import { readEmblemSkin } from '../utils/format';

interface AuthGateProps {
  initialized: boolean;
  onAuthenticated: () => void;
}

export const AuthGate: React.FC<AuthGateProps> = ({ initialized, onAuthenticated }) => {
  const [password, setPassword] = useState('');
  const [confirmPassword, setConfirmPassword] = useState('');
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState('');

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    setError('');
    if (!initialized) {
      if (password.length < 8) {
        setError('管理员口令至少需要 8 位字符');
        return;
      }
      if (password !== confirmPassword) {
        setError('两次输入的口令不一致');
        return;
      }
    }
    setLoading(true);
    try {
      if (initialized) {
        await api.login(password);
      } else {
        await api.setup(password);
      }
      setPassword('');
      setConfirmPassword('');
      onAuthenticated();
    } catch (err) {
      setError(err instanceof Error ? err.message : '认证失败');
    } finally {
      setLoading(false);
    }
  };

  const emblem = readEmblemSkin();

  return (
    <main className="auth-gate">
      <div className="auth-card">
        <div className="auth-exlibris-badge">EX LIBRIS · INDEX LIBRORUM</div>
        <div style={{ display: 'flex', alignItems: 'center', gap: 12, marginBottom: 10 }}>
          <div
            style={{
              width: 46,
              height: 46,
              borderRadius: '50%',
              padding: 2,
              border: '1.5px solid var(--gold-line)',
              background: 'var(--bg-canvas)',
              flexShrink: 0,
            }}
          >
            <img
              src={emblem.src}
              alt="小茵徽标"
              style={{ width: '100%', height: '100%', borderRadius: '50%', objectFit: 'cover', display: 'block' }}
            />
          </div>
          <div>
            <h1 style={{ margin: 0, fontSize: 18, fontWeight: 700, fontFamily: 'var(--font-serif)' }}>
              小茵阅览室 · 私人藏书馆
            </h1>
            <div style={{ fontSize: 12, color: 'var(--ink-secondary)', marginTop: 2 }}>
              {initialized ? '请输入管理员口令解封十万三千册归档' : '首次启动：请设置管理员保护口令'}
            </div>
          </div>
        </div>

        <form onSubmit={handleSubmit} style={{ display: 'flex', flexDirection: 'column', gap: 14, marginTop: 20 }}>
          <div className="field">
            <label htmlFor="auth-password">管理员口令</label>
            <input
              id="auth-password"
              type="password"
              className="input"
              autoFocus
              autoComplete={initialized ? 'current-password' : 'new-password'}
              value={password}
              onChange={(e) => setPassword(e.target.value)}
              placeholder={initialized ? '输入管理员口令' : '至少 8 位高强度口令'}
              required
            />
          </div>

          {!initialized && (
            <div className="field">
              <label htmlFor="auth-confirm">确认口令</label>
              <input
                id="auth-confirm"
                type="password"
                className="input"
                autoComplete="new-password"
                value={confirmPassword}
                onChange={(e) => setConfirmPassword(e.target.value)}
                placeholder="再次输入口令"
                required
              />
            </div>
          )}

          {error && (
            <div
              role="alert"
              style={{
                fontSize: 12.5,
                color: 'var(--status-err)',
                background: 'var(--status-err-soft)',
                padding: '8px 10px',
                borderRadius: 'var(--radius-sm)',
              }}
            >
              {error}
            </div>
          )}

          <button type="submit" className="btn btn-primary" disabled={loading} style={{ width: '100%', padding: '9px 14px' }}>
            {initialized ? <Lock size={15} /> : <ShieldCheck size={15} />}
            {loading ? '正在验证…' : initialized ? '解锁阅览室' : '完成初始化并进入'}
          </button>
        </form>

        <div style={{ marginTop: 16, fontSize: 11.5, color: 'var(--ink-muted)', lineHeight: 1.6 }}>
          采用 Argon2id 哈希与 HttpOnly 会话隔离，连续输错 5 次自动触发指数退避锁定。
        </div>
      </div>
    </main>
  );
};
