import { useEffect, useState } from 'react'
import { EyeIcon, EyeOffIcon, KeyIcon, MoonIcon, SunIcon } from '../icons/Icons'
import { useTheme } from '../context/ThemeContext'

interface AuthGateProps {
  initialToken: string
  loading: boolean
  onSubmit: (token: string) => void
}

/** Public Liquid Glass shell; business data stays locked until Center auth succeeds. */
export function AuthGate({ initialToken, loading, onSubmit }: AuthGateProps) {
  const { resolvedTheme, toggleTheme } = useTheme()
  const [draft, setDraft] = useState(initialToken)
  const [revealed, setRevealed] = useState(false)

  useEffect(() => {
    setDraft(initialToken)
  }, [initialToken])

  const submit = (event: React.FormEvent) => {
    event.preventDefault()
    const token = draft.trim()
    if (token) onSubmit(token)
  }

  return (
    <main className="auth-shell">
      <section className="auth-card view-enter" aria-labelledby="auth-title">
        <div className="auth-top-row">
          <div className="auth-brand-mark" aria-hidden="true">RC</div>
          <button
            type="button"
            className="icon-btn"
            onClick={toggleTheme}
            title={resolvedTheme === 'dark' ? '切换浅色凝霜液态玻璃' : '切换深色琉璃液态玻璃'}
            aria-label={resolvedTheme === 'dark' ? '切换浅色凝霜主题' : '切换深色琉璃主题'}
          >
            {resolvedTheme === 'dark' ? <SunIcon size={15} /> : <MoonIcon size={15} />}
          </button>
        </div>

        <div className="auth-kicker">REMOTE CONTROL MCP</div>
        <h1 id="auth-title">登录 Control Center</h1>
        <p className="auth-description">
          受保护的分布式终端控制平面。输入 Center Admin Token 验证后即可实时接管节点、任务、文件与审计流。
        </p>

        <form className="auth-form" onSubmit={submit}>
          <label className="auth-label" htmlFor="admin-token">
            <span>Admin Token</span>
            <span className="auth-label-hint">仅保存在当前标签页内存</span>
          </label>
          <div className="auth-input-wrap">
            <KeyIcon size={16} />
            <input
              id="admin-token"
              name="admin-token"
              type={revealed ? 'text' : 'password'}
              value={draft}
              onChange={(event) => setDraft(event.target.value)}
              placeholder="粘贴 Center Admin Token"
              autoComplete="current-password"
              autoFocus
              required
            />
            <button
              type="button"
              className="search-clear-btn"
              onClick={() => setRevealed((v) => !v)}
              aria-label={revealed ? '隐藏 Token' : '显示 Token'}
              title={revealed ? '隐藏' : '显示'}
            >
              {revealed ? <EyeOffIcon size={14} /> : <EyeIcon size={14} />}
            </button>
          </div>
          <button type="submit" className="auth-submit" disabled={loading || !draft.trim()}>
            {loading ? '正在验证…' : '登录并连接 Center'}
          </button>
        </form>

        <div className="auth-footer">
          <span className="auth-status-dot" aria-hidden="true" />
          <span>未认证 · 业务数据已锁定</span>
        </div>
      </section>
    </main>
  )
}
