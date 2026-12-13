import { useEffect, useState } from 'react'
import {
  ActivityIcon,
  EyeIcon,
  EyeOffIcon,
  InfoIcon,
  KeyIcon,
  LogOutIcon,
  MonitorIcon,
  SlidersIcon,
} from '../icons/Icons'
import { getTelemetrySettings, updateTelemetrySettings } from '../api'
import { useTheme } from '../context/ThemeContext'
import { useToast } from '../components/ToastProvider'

interface SettingsViewProps {
  token: string
  onTokenChange: (token: string) => void
  onRefresh: () => void
}

export function SettingsView({
  token,
  onTokenChange,
  onRefresh,
}: SettingsViewProps) {
  const notify = useToast()
  const {
    themes,
    theme,
    activeTheme,
    setTheme,
    modePreference,
    resolvedMode,
    setModePreference,
    toggleMode,
    highContrast,
    setHighContrast,
  } = useTheme()
  const [localToken, setLocalToken] = useState(token)
  const [revealed, setRevealed] = useState(false)
  const [globalTelemetry, setGlobalTelemetry] = useState(true)
  const [loadingTelemetry, setLoadingTelemetry] = useState(false)
  const [savingTelemetry, setSavingTelemetry] = useState(false)

  useEffect(() => {
    if (!token.trim()) return
    let active = true
    setLoadingTelemetry(true)
    void getTelemetrySettings(token)
      .then((res) => { if (active) setGlobalTelemetry(res.enabled) })
      .catch(() => { /* Keep default enabled state when older Center lacks endpoint. */ })
      .finally(() => { if (active) setLoadingTelemetry(false) })
    return () => { active = false }
  }, [token])

  const handleToggleGlobalTelemetry = async () => {
    if (!token.trim() || savingTelemetry) return
    const next = !globalTelemetry
    setSavingTelemetry(true)
    try {
      const updated = await updateTelemetrySettings(token, next)
      setGlobalTelemetry(updated.enabled)
      notify(updated.enabled ? '已全局开启集群实时遥测' : '已全局关闭集群实时遥测（所有在线 Agent 将立即停止采样）', 'success')
      onRefresh()
    } catch (err) {
      notify(err instanceof Error ? err.message : '更新全局遥测开关失败', 'error')
    } finally {
      setSavingTelemetry(false)
    }
  }

  const handleSaveToken = (event: React.FormEvent) => {
    event.preventDefault()
    onTokenChange(localToken.trim())
    notify('正在使用更新后的 Admin Token 连接 Center', 'info')
  }

  return (
    <div className="workspace view-enter">
      <div className="split-grid balanced" style={{ flex: '0 0 auto', alignItems: 'start' }}>
        {/* Left Column: Session Auth + Global Telemetry Switch */}
        <div className="stack-col">
          <section className="glass-pane" aria-label="Center 访问凭证">
          <header className="pane-header">
            <div className="pane-title-group">
              <KeyIcon size={15} style={{ color: 'var(--accent-primary)' }} />
              <h2 className="pane-title">Center 访问凭证 (Admin Token)</h2>
            </div>
            <span className="tag-badge">仅内存保存</span>
          </header>

          <form onSubmit={handleSaveToken} className="pane-body" style={{ display: 'flex', flexDirection: 'column', gap: 14 }}>
            <div className="form-group" style={{ marginBottom: 0 }}>
              <label className="form-label" htmlFor="settings-token">管理员认证密钥</label>
              <div style={{ display: 'flex', gap: 8 }}>
                <input
                  id="settings-token"
                  type={revealed ? 'text' : 'password'}
                  className="form-input font-mono"
                  placeholder="输入 Java Center 的 RCM_ADMIN_TOKEN"
                  value={localToken}
                  onChange={(event) => setLocalToken(event.target.value)}
                  autoComplete="current-password"
                />
                <button
                  type="button"
                  className="btn btn-secondary btn-sm"
                  onClick={() => setRevealed((v) => !v)}
                  aria-label={revealed ? '隐藏密钥' : '显示明文'}
                >
                  {revealed ? <EyeOffIcon size={14} /> : <EyeIcon size={14} />}
                  <span>{revealed ? '隐藏' : '明文'}</span>
                </button>
              </div>
            </div>

            <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
              <button
                type="button"
                className="btn btn-danger btn-sm"
                onClick={() => {
                  setLocalToken('')
                  onTokenChange('')
                  onRefresh()
                }}
              >
                <LogOutIcon size={13} />
                <span>退出并清空凭证</span>
              </button>
              <button type="submit" className="btn btn-primary btn-sm">
                保存并重连
              </button>
            </div>

            <div className="callout">
              <InfoIcon size={15} />
              <span>
                单台 Agent 的动态运行时参数（心跳间隔、并发槽位、单机遥测开关与代际回滚）已整合进「机器 → 任意节点气泡窗 → 运行时参数」页签。
              </span>
            </div>
          </form>
        </section>

          <section className="glass-pane" aria-label="全局遥测与监控策略">
            <header className="pane-header">
              <div className="pane-title-group">
                <ActivityIcon size={15} style={{ color: 'var(--accent-emerald)' }} />
                <h2 className="pane-title">全局遥测总开关</h2>
              </div>
              <span className={`tag-badge ${globalTelemetry ? 'accent' : ''}`}>
                {loadingTelemetry ? '读取中…' : globalTelemetry ? '全局开启' : '全局静默'}
              </span>
            </header>

            <div className="pane-body" style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
              <div className="setting-row" style={{ borderBottom: 0, padding: 0 }}>
                <div>
                  <div className="setting-row-title">集群实时遥测采集</div>
                  <div className="setting-row-desc">
                    涵盖宿主机 CPU / 内存 / 磁盘、Agent RSS / 堆 / GC / 线程、唤醒链路与 RTT 延迟。关闭后将通过 WebSocket 瞬间通知所有在线 Agent 停止采样，零重启生效。
                  </div>
                </div>
                <button
                  type="button"
                  role="switch"
                  aria-checked={globalTelemetry}
                  aria-label="切换全局遥测总开关"
                  className="glass-switch"
                  disabled={!token.trim() || savingTelemetry}
                  onClick={() => void handleToggleGlobalTelemetry()}
                >
                  <span className="glass-switch-thumb" />
                </button>
              </div>
            </div>
          </section>
        </div>

        {/* Right Column: Orthogonal Appearance (Visual Theme × Dark/Light × High Contrast) */}
        <section className="glass-pane" aria-label="外观与无障碍偏好">
          <header className="pane-header">
            <div className="pane-title-group">
              <SlidersIcon size={15} style={{ color: 'var(--accent-primary)' }} />
              <h2 className="pane-title">外观与无障碍</h2>
            </div>
            <span className="tag-badge accent">
              {activeTheme.name} · {resolvedMode === 'dark' ? '深色' : '浅色'}
            </span>
          </header>

          <div className="pane-body" style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
            {/* Independent Switch 1: Dark / Light Mode (matches High Contrast switch) */}
            <div className="setting-row" style={{ paddingTop: 0 }}>
              <div>
                <div className="setting-row-title">深色模式</div>
                <div className="setting-row-desc">
                  独立切换所有主题的深色 / 浅色外观{modePreference === 'system' ? '（当前跟随系统）' : ''}
                </div>
              </div>
              <div style={{ display: 'inline-flex', alignItems: 'center', gap: 8 }}>
                <button
                  type="button"
                  className={`semantic-preset-pill ${modePreference === 'system' ? 'active' : ''}`}
                  onClick={() => setModePreference(modePreference === 'system' ? resolvedMode : 'system')}
                  title="自动同步操作系统深浅模式"
                >
                  <MonitorIcon size={11} style={{ verticalAlign: '-1px', marginRight: 3 }} />
                  跟随系统
                </button>
                <button
                  type="button"
                  role="switch"
                  aria-checked={resolvedMode === 'dark'}
                  aria-label="切换深色模式"
                  className="glass-switch"
                  onClick={toggleMode}
                >
                  <span className="glass-switch-thumb" />
                </button>
              </div>
            </div>

            {/* Independent Switch 2: High Contrast / Reduced Transparency */}
            <div className="setting-row">
              <div>
                <div className="setting-row-title">高对比度 (降低透明度)</div>
                <div className="setting-row-desc">关闭透明模糊与光斑，切换为高对比不透明表面提升可读性</div>
              </div>
              <button
                type="button"
                role="switch"
                aria-checked={highContrast}
                aria-label="切换高对比度模式"
                className="glass-switch"
                onClick={() => setHighContrast(!highContrast)}
              >
                <span className="glass-switch-thumb" />
              </button>
            </div>

            {/* Independent Axis 3: Visual Style Theme Gallery (Liquid Glass is one of 4 themes!) */}
            <div style={{ paddingTop: 4 }}>
              <div className="setting-row-title">视觉主题</div>
              <div className="setting-row-desc">
                液态玻璃与其他 3 套不同材质风格的主题均原生支持深色与浅色模式
              </div>

              <div className="theme-gallery" role="radiogroup" aria-label="视觉主题选择">
                {themes.map((item) => {
                  const selected = theme === item.id
                  const swatch = item.preview[resolvedMode]
                  return (
                    <button
                      key={item.id}
                      type="button"
                      role="radio"
                      aria-checked={selected}
                      className={`theme-card ${selected ? 'active' : ''}`}
                      onClick={() => setTheme(item.id)}
                    >
                      <div
                        className="theme-swatch-preview"
                        style={{ background: swatch.backdrop, borderColor: swatch.border }}
                      >
                        <span
                          className="theme-swatch-glass"
                          style={{ background: swatch.surface, borderColor: swatch.border }}
                        />
                        <span className="theme-swatch-pill" style={{ background: swatch.accent }} />
                      </div>
                      <div className="theme-card-meta">
                        <span className="theme-card-name">{item.name}</span>
                        <span className="tag-badge" style={{ fontSize: 9.5, padding: '0 5px' }}>
                          {item.materialBadge}
                        </span>
                      </div>
                      <span className="theme-card-desc">{item.tagline}</span>
                    </button>
                  )
                })}
              </div>
            </div>

            <div className="setting-row" style={{ borderBottom: 0, paddingBottom: 0 }}>
              <div>
                <div className="setting-row-title">键盘效率快捷键</div>
                <div className="setting-row-desc">支持全键盘无障碍操作与 Spotlight 命令面板</div>
              </div>
              <div style={{ display: 'flex', gap: 6, flexWrap: 'wrap', justifyContent: 'flex-end' }}>
                <span className="kbd-chip">⌘K 命令面板</span>
                <span className="kbd-chip">/ 页内过滤</span>
                <span className="kbd-chip">Esc 关闭弹窗</span>
              </div>
            </div>
          </div>
        </section>
      </div>
    </div>
  )
}
