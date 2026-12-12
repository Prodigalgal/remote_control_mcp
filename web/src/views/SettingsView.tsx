import { useEffect, useState } from 'react'
import {
  EyeIcon,
  EyeOffIcon,
  KeyIcon,
  LogOutIcon,
  MonitorIcon,
  MoonIcon,
  SettingsIcon,
  SlidersIcon,
  SunIcon,
} from '../icons/Icons'
import { useTheme, type ThemePreference } from '../context/ThemeContext'
import { useToast } from '../components/ToastProvider'
import {
  getMachineConfig,
  rollbackMachineConfig,
  updateMachineConfig,
  type AgentConfig,
  type Machine,
} from '../api'

interface SettingsViewProps {
  token: string
  machines: Machine[]
  initialMachineId?: string
  onTokenChange: (token: string) => void
  onRefresh: () => void
}

export function SettingsView({
  token,
  machines,
  initialMachineId = '',
  onTokenChange,
  onRefresh,
}: SettingsViewProps) {
  const notify = useToast()
  const { preference, setPreference, reducedTransparency, setReducedTransparency } = useTheme()
  const [localToken, setLocalToken] = useState(token)
  const [revealed, setRevealed] = useState(false)
  const [selectedMachineId, setSelectedMachineId] = useState(initialMachineId || machines[0]?.id || '')
  const [machineConfig, setMachineConfig] = useState<AgentConfig | null>(null)
  const [loadingConfig, setLoadingConfig] = useState(false)
  const [savingConfig, setSavingConfig] = useState(false)
  const [pollIntervalMs, setPollIntervalMs] = useState(1000)
  const [maxConcurrency, setMaxConcurrency] = useState(4)

  useEffect(() => {
    if (initialMachineId && machines.some((m) => m.id === initialMachineId)) {
      setSelectedMachineId(initialMachineId)
    } else if (machines.length > 0 && (!selectedMachineId || !machines.some((m) => m.id === selectedMachineId))) {
      setSelectedMachineId(machines[0].id)
    }
  }, [machines, selectedMachineId, initialMachineId])

  const loadConfig = async (mId = selectedMachineId) => {
    if (!token.trim() || !mId) return
    setLoadingConfig(true)
    try {
      const cfg = await getMachineConfig(token, mId)
      setMachineConfig(cfg)
      setPollIntervalMs(cfg.pollIntervalMs)
      setMaxConcurrency(cfg.maxConcurrency)
    } catch (err) {
      notify(err instanceof Error ? err.message : '获取机器配置失败', 'error')
      setMachineConfig(null)
    } finally {
      setLoadingConfig(false)
    }
  }

  useEffect(() => {
    if (selectedMachineId && token.trim()) {
      void loadConfig(selectedMachineId)
    }
  }, [selectedMachineId, token])

  const handleSaveToken = (event: React.FormEvent) => {
    event.preventDefault()
    onTokenChange(localToken.trim())
    notify('正在使用更新后的 Admin Token 连接 Center', 'info')
  }

  const handleUpdateConfig = async (event: React.FormEvent) => {
    event.preventDefault()
    if (!token.trim() || !selectedMachineId) return
    setSavingConfig(true)
    try {
      const updated = await updateMachineConfig(token, selectedMachineId, {
        poll_interval_ms: Number(pollIntervalMs),
        max_concurrency: Number(maxConcurrency),
        expected_generation: machineConfig?.generation,
      })
      setMachineConfig(updated)
      notify(`配置已更新至代际 g${updated.generation}`, 'success')
      onRefresh()
    } catch (err) {
      notify(`更新失败: ${err instanceof Error ? err.message : String(err)}`, 'error')
    } finally {
      setSavingConfig(false)
    }
  }

  const handleRollback = async () => {
    if (!machineConfig || machineConfig.generation <= 1) {
      notify('当前已是初代配置，无法进一步回滚', 'warning')
      return
    }
    if (!window.confirm('确认将配置回滚到上一代配置吗？')) return
    try {
      const res = await rollbackMachineConfig(token, selectedMachineId)
      setMachineConfig(res)
      setPollIntervalMs(res.pollIntervalMs)
      setMaxConcurrency(res.maxConcurrency)
      notify(`已成功回滚至代际 g${res.generation}`, 'success')
      onRefresh()
    } catch (err) {
      notify(`回滚失败: ${err instanceof Error ? err.message : String(err)}`, 'error')
    }
  }

  const selectedMachine = machines.find((m) => m.id === selectedMachineId) ?? null
  const themeOptions: Array<{ id: ThemePreference; label: string; icon: React.ReactNode }> = [
    { id: 'dark', label: '深色琉璃', icon: <MoonIcon size={12} /> },
    { id: 'light', label: '浅色凝霜', icon: <SunIcon size={12} /> },
    { id: 'system', label: '跟随系统', icon: <MonitorIcon size={12} /> },
  ]

  return (
    <div className="workspace view-enter">
      <div className="split-grid balanced">
        {/* Left Column: Session Auth + Appearance & Accessibility */}
        <div className="stack-col">
          <section className="glass-pane" style={{ flex: '0 0 auto' }} aria-label="Center 访问凭证">
            <header className="pane-header">
              <div className="pane-title-group">
                <KeyIcon size={15} style={{ color: 'var(--accent-primary)' }} />
                <h2 className="pane-title">Center 访问凭证 (Admin Token)</h2>
              </div>
              <span className="tag-badge">仅内存保存</span>
            </header>

            <form onSubmit={handleSaveToken} className="pane-body">
              <div className="form-group">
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

              <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginTop: 12 }}>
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
            </form>
          </section>

          <section className="glass-pane" style={{ flex: 1 }} aria-label="外观与无障碍偏好">
            <header className="pane-header">
              <div className="pane-title-group">
                <SlidersIcon size={15} style={{ color: 'var(--accent-cyan)' }} />
                <h2 className="pane-title">外观与无障碍 (Liquid Glass & AX)</h2>
              </div>
            </header>

            <div className="pane-scroll pane-body">
              <div className="setting-row">
                <div>
                  <div className="setting-row-title">液态玻璃主题</div>
                  <div className="setting-row-desc">在深色琉璃与浅色凝霜之间即时切换光学材质</div>
                </div>
                <div className="segmented-group" role="radiogroup" aria-label="主题模式">
                  {themeOptions.map((opt) => (
                    <button
                      key={opt.id}
                      type="button"
                      role="radio"
                      aria-checked={preference === opt.id}
                      className={`segmented-btn ${preference === opt.id ? 'active' : ''}`}
                      onClick={() => setPreference(opt.id)}
                    >
                      {opt.icon}
                      <span>{opt.label}</span>
                    </button>
                  ))}
                </div>
              </div>

              <div className="setting-row">
                <div>
                  <div className="setting-row-title">降低透明度 (高对比模式)</div>
                  <div className="setting-row-desc">将半透明液态玻璃切换为不透明高对比面板，提升可读性</div>
                </div>
                <button
                  type="button"
                  role="switch"
                  aria-checked={reducedTransparency}
                  aria-label="切换降低透明度模式"
                  className="glass-switch"
                  onClick={() => setReducedTransparency(!reducedTransparency)}
                >
                  <span className="glass-switch-thumb" />
                </button>
              </div>

              <div className="setting-row">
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

        {/* Right Column: Agent Dynamic Runtime Tuning */}
        <section className="glass-pane" aria-label="Agent 动态运行时参数">
          <header className="pane-header">
            <div className="pane-title-group">
              <SettingsIcon size={15} style={{ color: 'var(--accent-purple)' }} />
              <h2 className="pane-title">Agent 动态运行时参数</h2>
            </div>
            {machineConfig && (
              <span className="tag-badge accent font-mono">代际 g{machineConfig.generation}</span>
            )}
          </header>

          <div className="pane-scroll pane-body" style={{ display: 'flex', flexDirection: 'column', gap: 14 }}>
            <div className="form-group" style={{ marginBottom: 0 }}>
              <label className="form-label" htmlFor="settings-machine">目标机器节点</label>
              <select
                id="settings-machine"
                className="form-select"
                value={selectedMachineId}
                onChange={(event) => setSelectedMachineId(event.target.value)}
              >
                {machines.length === 0 && <option value="">暂无已注册机器</option>}
                {machines.map((m) => (
                  <option key={m.id} value={m.id}>
                    {m.name} ({m.hostId}) {m.online ? '· 在线' : '· 离线'}
                  </option>
                ))}
              </select>
            </div>

            {selectedMachine?.runtime && (
              <div className="kv-grid">
                <div className="kv-cell">
                  <div className="kv-label">当前上报代际</div>
                  <div className="kv-value font-mono">g{selectedMachine.runtime.configGeneration}</div>
                </div>
                <div className="kv-cell">
                  <div className="kv-label">子进程总上限</div>
                  <div className="kv-value tabular">{selectedMachine.runtime.maxTotalChildProcesses}</div>
                </div>
                <div className="kv-cell">
                  <div className="kv-label">资源隔离机制</div>
                  <div className="kv-value font-mono">{selectedMachine.runtime.resourceEnforcement}</div>
                </div>
                <div className="kv-cell">
                  <div className="kv-label">单任务超时上限</div>
                  <div className="kv-value tabular">{selectedMachine.runtime.maxTaskDurationSeconds} s</div>
                </div>
              </div>
            )}

            {machineConfig ? (
              <form onSubmit={handleUpdateConfig} className="glass-subcard">
                <div className="form-row">
                  <div className="form-group">
                    <label className="form-label" htmlFor="cfg-poll">轮询间隔 (ms)</label>
                    <input
                      id="cfg-poll"
                      type="number"
                      className="form-input tabular"
                      value={pollIntervalMs}
                      onChange={(event) => setPollIntervalMs(Number(event.target.value))}
                      min={200}
                      max={60000}
                    />
                  </div>
                  <div className="form-group">
                    <label className="form-label" htmlFor="cfg-conc">最大并行任务数</label>
                    <input
                      id="cfg-conc"
                      type="number"
                      className="form-input tabular"
                      value={maxConcurrency}
                      onChange={(event) => setMaxConcurrency(Number(event.target.value))}
                      min={1}
                      max={64}
                    />
                  </div>
                </div>

                <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginTop: 12 }}>
                  <button
                    type="button"
                    className="btn btn-secondary btn-sm"
                    onClick={() => void handleRollback()}
                    disabled={machineConfig.generation <= 1}
                  >
                    回滚至上一代
                  </button>
                  <button type="submit" className="btn btn-primary btn-sm" disabled={savingConfig}>
                    {savingConfig ? '应用中…' : '更新配置'}
                  </button>
                </div>
              </form>
            ) : (
              <div className="glass-subcard" style={{ textAlign: 'center', color: 'var(--text-tertiary)', padding: 24 }}>
                {loadingConfig ? '正在加载节点配置参数…' : '选择已注册机器后即可查看与动态调整运行时参数'}
              </div>
            )}
          </div>
        </section>
      </div>
    </div>
  )
}
