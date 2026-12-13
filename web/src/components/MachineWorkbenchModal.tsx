import { useEffect, useMemo, useState, type FormEvent } from 'react'
import {
  FileCodeIcon,
  InfoIcon,
  PlayIcon,
  RefreshCwIcon,
  SettingsIcon,
  SlidersIcon,
  TerminalIcon,
} from '../icons/Icons'
import { GlassDialog } from './GlassDialog'
import { StatusBadge } from './StatusBadge'
import { CopyButton } from './CopyButton'
import { EmptyState } from './EmptyState'
import { TelemetryCard } from './TelemetryMeters'
import { TelemetryTrendChart } from './TelemetryTrendChart'
import { TaskInspectorPanel, summarizeTaskCommand } from './TaskDetailModal'
import { useToast } from './ToastProvider'
import { FilesView } from '../views/FilesView'
import {
  createTask,
  getMachineConfig,
  rollbackMachineConfig,
  updateMachineConfig,
  updateMachineMetadata,
  type AgentConfig,
  type Machine,
  type Task,
} from '../api'
import {
  formatBytes,
  formatDateTime,
  formatTime,
  getTaskStatusLabel,
  getTaskTone,
  isTaskTerminal,
} from '../lib/format'

export type MachineWorkbenchTab = 'overview' | 'files' | 'tasks' | 'runtime'

const PRESET_TAGS = ['主力开发机', '个人电脑', '生产节点', '测试机', '办公机', '构建机']

function parseTagsInput(raw: string): string[] {
  const seen = new Set<string>()
  const result: string[] = []
  for (const part of raw.split(/[,，、;\n\r\s]+/)) {
    const trimmed = part.trim()
    if (!trimmed) continue
    const key = trimmed.toLocaleLowerCase()
    if (seen.has(key)) continue
    seen.add(key)
    result.push(trimmed)
  }
  return result
}

interface MachineWorkbenchModalProps {
  machine: Machine | null
  token: string
  tasks?: Task[] | null
  initialTab?: MachineWorkbenchTab
  onClose: () => void
  onMachineUpdated?: (machine: Machine) => void
  onRefresh?: () => void
}

/**
 * Unified 4-tab Liquid Glass Machine Workbench modal:
 * Overview & AI Semantic Card | Embedded File Manager | In-Place Task Dispatch & Live Output | Runtime Parameters.
 */
export function MachineWorkbenchModal({
  machine,
  token,
  tasks = [],
  initialTab = 'overview',
  onClose,
  onMachineUpdated,
  onRefresh,
}: MachineWorkbenchModalProps) {
  const notify = useToast()
  const [tab, setTab] = useState<MachineWorkbenchTab>(initialTab)

  // Overview tab: AI semantic card state
  const [tagsDraft, setTagsDraft] = useState('')
  const [descriptionDraft, setDescriptionDraft] = useState('')
  const [savingMetadata, setSavingMetadata] = useState(false)

  // Tasks tab: quick composer + local optimistic tasks + selected task
  const [taskKind, setTaskKind] = useState<'command' | 'desktop' | 'browser'>('command')
  const [taskCommand, setTaskCommand] = useState('')
  const [taskCwd, setTaskCwd] = useState('')
  const [taskTimeout, setTaskTimeout] = useState('120')
  const [desktopOperation, setDesktopOperation] = useState('screenshot')
  const [desktopText, setDesktopText] = useState('')
  const [desktopX, setDesktopX] = useState('')
  const [desktopY, setDesktopY] = useState('')
  const [desktopWindowTitle, setDesktopWindowTitle] = useState('')
  const [submittingTask, setSubmittingTask] = useState(false)
  const [createdTasks, setCreatedTasks] = useState<Task[]>([])
  const [selectedTaskId, setSelectedTaskId] = useState('')

  // Runtime tab: dynamic agent config state
  const [config, setConfig] = useState<AgentConfig | null>(null)
  const [loadingConfig, setLoadingConfig] = useState(false)
  const [savingConfig, setSavingConfig] = useState(false)
  const [pollIntervalMs, setPollIntervalMs] = useState(1000)
  const [maxConcurrency, setMaxConcurrency] = useState(4)
  const [telemetryEnabledDraft, setTelemetryEnabledDraft] = useState(true)
  const [telemetryIntervalDraft, setTelemetryIntervalDraft] = useState(30)
  const [configLoadedForId, setConfigLoadedForId] = useState('')

  useEffect(() => {
    if (!machine) return
    setTab(initialTab)
  }, [machine?.id, initialTab])

  useEffect(() => {
    if (!machine) {
      setTagsDraft('')
      setDescriptionDraft('')
      setCreatedTasks([])
      setSelectedTaskId('')
      setConfig(null)
      setConfigLoadedForId('')
      return
    }
    setTagsDraft((machine.tags ?? []).join(', '))
    setDescriptionDraft(machine.description ?? '')
  }, [machine?.id, machine?.tags?.join('|'), machine?.description])

  // Reset per-machine transient task/config state when switching to a different machine
  useEffect(() => {
    setCreatedTasks([])
    setSelectedTaskId('')
    setTaskCommand('')
    setTaskCwd(machine?.defaultCwd ?? '')
    setConfig(null)
    setConfigLoadedForId('')
  }, [machine?.id])

  const loadConfig = async (mId: string) => {
    if (!token.trim() || !mId) return
    setLoadingConfig(true)
    try {
      const cfg = await getMachineConfig(token, mId)
      setConfig(cfg)
      setPollIntervalMs(cfg.pollIntervalMs)
      setMaxConcurrency(cfg.maxConcurrency)
      setTelemetryEnabledDraft(cfg.telemetryEnabled)
      setTelemetryIntervalDraft(cfg.telemetryIntervalSeconds)
      setConfigLoadedForId(mId)
    } catch (err) {
      notify(err instanceof Error ? err.message : '获取运行时参数失败', 'error')
      setConfig(null)
    } finally {
      setLoadingConfig(false)
    }
  }

  useEffect(() => {
    if (machine && tab === 'runtime' && configLoadedForId !== machine.id && token.trim()) {
      void loadConfig(machine.id)
    }
  }, [machine?.id, tab, configLoadedForId, token])

  const machineTasks = useMemo(() => {
    if (!machine) return []
    const byId = new Map<string, Task>()
    for (const item of createdTasks) {
      if (item.machineId === machine.id) byId.set(item.id, item)
    }
    for (const item of tasks ?? []) {
      if (item.machineId === machine.id) byId.set(item.id, item)
    }
    return Array.from(byId.values()).sort((a, b) => (b.createdAt ?? '').localeCompare(a.createdAt ?? ''))
  }, [machine?.id, createdTasks, tasks])

  useEffect(() => {
    if (!machineTasks.length) {
      setSelectedTaskId('')
      return
    }
    if (!machineTasks.some((item) => item.id === selectedTaskId)) {
      setSelectedTaskId(machineTasks[0].id)
    }
  }, [machineTasks, selectedTaskId])

  const selectedTask = machineTasks.find((item) => item.id === selectedTaskId) ?? null

  const parsedTags = useMemo(() => parseTagsInput(tagsDraft), [tagsDraft])
  const trimmedDescription = descriptionDraft.trim()
  const metadataDirty = Boolean(
    machine
    && (parsedTags.join('\u0000') !== (machine.tags ?? []).join('\u0000')
      || trimmedDescription !== (machine.description ?? '').trim()),
  )
  const metadataInvalid = parsedTags.length > 12
    || parsedTags.some((tag) => tag.length > 32)
    || trimmedDescription.length > 512

  if (!machine) return null

  const busy = savingMetadata || submittingTask || savingConfig
  const canRunSelectedKind = machine.online && machine.capabilities.includes(taskKind)
  const filesReady = machine.online && machine.capabilities.includes('files')

  const togglePresetTag = (preset: string) => {
    const exists = parsedTags.some((tag) => tag.toLocaleLowerCase() === preset.toLocaleLowerCase())
    const next = exists
      ? parsedTags.filter((tag) => tag.toLocaleLowerCase() !== preset.toLocaleLowerCase())
      : [...parsedTags, preset]
    setTagsDraft(next.join(', '))
  }

  const handleSaveMetadata = async () => {
    if (savingMetadata || metadataInvalid) return
    setSavingMetadata(true)
    try {
      const updated = await updateMachineMetadata(token, machine.id, {
        tags: parsedTags,
        description: trimmedDescription,
      })
      onMachineUpdated?.(updated)
      notify(`已保存「${updated.name}」的 AI 语义名片`, 'success')
    } catch (error) {
      notify(error instanceof Error ? error.message : '保存机器标签与备注失败', 'error')
    } finally {
      setSavingMetadata(false)
    }
  }

  const handleDispatchTask = async (event: FormEvent) => {
    event.preventDefault()
    if (!canRunSelectedKind) {
      notify(`当前节点离线或未启用 ${taskKind} 能力`, 'warning')
      return
    }
    if (taskKind !== 'desktop' && !taskCommand.trim()) {
      notify('请输入要执行的命令或请求内容', 'warning')
      return
    }
    if (taskKind === 'desktop') {
      if (desktopOperation === 'key' && !desktopText.trim()) {
        notify('模拟按键操作需要填写键位名称', 'warning')
        return
      }
      if (desktopOperation === 'type' && !desktopText) {
        notify('文本输入操作需要填写输入文本', 'warning')
        return
      }
      if (desktopOperation === 'click' && (desktopX === '' || desktopY === '')) {
        notify('鼠标单击需要填写 X 和 Y 坐标', 'warning')
        return
      }
      if (desktopOperation === 'focus' && !desktopWindowTitle.trim()) {
        notify('激活置顶窗口需要填写窗口匹配标题', 'warning')
        return
      }
    }

    setSubmittingTask(true)
    try {
      const parseNum = (value: string) => (value !== '' && !Number.isNaN(Number(value)) ? Number(value) : undefined)
      const payload: Record<string, unknown> = {
        machine_id: machine.id,
        kind: taskKind,
        required_capability: taskKind,
        command: taskKind === 'browser' ? taskCommand.trim() || '{"operation":"snapshot"}' : taskCommand.trim(),
        cwd: taskCwd.trim() || undefined,
        env: {},
        timeout_seconds: Number(taskTimeout) || (taskKind === 'browser' ? 300 : 120),
        idempotency_key: `console-wb-${Date.now()}-${Math.random().toString(36).slice(2, 7)}`,
      }
      if (taskKind === 'desktop') {
        payload.desktop = {
          operation: desktopOperation,
          cwd: taskCwd.trim() || undefined,
          text: ['type', 'clipboard_write'].includes(desktopOperation) ? desktopText || undefined : undefined,
          key: desktopOperation === 'key' ? desktopText.trim() || undefined : undefined,
          x: parseNum(desktopX),
          y: parseNum(desktopY),
          window_title: desktopWindowTitle.trim() || undefined,
        }
      } else {
        payload.desktop = null
      }

      const created = await createTask(token, payload)
      setCreatedTasks((prev) => [created, ...prev.filter((item) => item.id !== created.id)])
      setSelectedTaskId(created.id)
      setTaskCommand('')
      notify(`已向「${machine.name}」下发任务 ${created.id}`, 'success')
      onRefresh?.()
    } catch (err) {
      notify(err instanceof Error ? err.message : '下发任务失败', 'error')
    } finally {
      setSubmittingTask(false)
    }
  }

  const handleSaveConfig = async (event: FormEvent) => {
    event.preventDefault()
    if (!token.trim()) return
    setSavingConfig(true)
    try {
      const updated = await updateMachineConfig(token, machine.id, {
        poll_interval_ms: Number(pollIntervalMs),
        max_concurrency: Number(maxConcurrency),
        expected_generation: config?.generation,
        telemetry_enabled: telemetryEnabledDraft,
        telemetry_interval_seconds: Number(telemetryIntervalDraft),
      })
      setConfig(updated)
      setTelemetryEnabledDraft(updated.telemetryEnabled)
      setTelemetryIntervalDraft(updated.telemetryIntervalSeconds)
      onMachineUpdated?.({ ...machine, telemetryEnabled: updated.telemetryEnabled })
      notify(`运行时参数已更新至代际 g${updated.generation}`, 'success')
      onRefresh?.()
    } catch (err) {
      notify(`更新失败: ${err instanceof Error ? err.message : String(err)}`, 'error')
    } finally {
      setSavingConfig(false)
    }
  }

  const handleRollbackConfig = async () => {
    if (!config || config.generation <= 1) {
      notify('当前已是初代配置，无法进一步回滚', 'warning')
      return
    }
    if (!window.confirm('确认将配置回滚到上一代吗？')) return
    setSavingConfig(true)
    try {
      const res = await rollbackMachineConfig(token, machine.id)
      setConfig(res)
      setPollIntervalMs(res.pollIntervalMs)
      setMaxConcurrency(res.maxConcurrency)
      setTelemetryEnabledDraft(res.telemetryEnabled)
      setTelemetryIntervalDraft(res.telemetryIntervalSeconds)
      onMachineUpdated?.({ ...machine, telemetryEnabled: res.telemetryEnabled })
      notify(`已成功回滚至代际 g${res.generation}`, 'success')
      onRefresh?.()
    } catch (err) {
      notify(`回滚失败: ${err instanceof Error ? err.message : String(err)}`, 'error')
    } finally {
      setSavingConfig(false)
    }
  }

  return (
    <GlassDialog
      open={Boolean(machine)}
      title={machine.name}
      subtitle={`${machine.os ?? 'unknown'} · ${machine.arch ?? 'unknown'} · Agent ${machine.version || '未知'} · Host ${machine.hostId}`}
      size="xl"
      fillBody
      busy={busy}
      onClose={onClose}
      headerExtra={
        <>
          <StatusBadge
            label={machine.online ? '在线' : '离线'}
            tone={machine.online ? 'online' : 'offline'}
            pulse={machine.online}
          />
          <CopyButton text={machine.id} label="ID" size="sm" />
        </>
      }
      tabs={
        <>
          <div className="segmented-group" role="tablist" aria-label="机器工作台页签">
            <button
              type="button"
              role="tab"
              aria-selected={tab === 'overview'}
              className={`segmented-btn ${tab === 'overview' ? 'active' : ''}`}
              onClick={() => setTab('overview')}
            >
              <InfoIcon size={12} />
              <span>概览与名片</span>
            </button>
            <button
              type="button"
              role="tab"
              aria-selected={tab === 'files'}
              className={`segmented-btn ${tab === 'files' ? 'active' : ''}`}
              onClick={() => setTab('files')}
            >
              <FileCodeIcon size={12} />
              <span>浏览文件</span>
              {!filesReady && <b style={{ color: 'var(--text-tertiary)' }}>{machine.online ? '待升级' : '离线'}</b>}
            </button>
            <button
              type="button"
              role="tab"
              aria-selected={tab === 'tasks'}
              className={`segmented-btn ${tab === 'tasks' ? 'active' : ''}`}
              onClick={() => setTab('tasks')}
            >
              <TerminalIcon size={12} />
              <span>下发任务</span>
              <b className="tabular">{machineTasks.length}</b>
            </button>
            <button
              type="button"
              role="tab"
              aria-selected={tab === 'runtime'}
              className={`segmented-btn ${tab === 'runtime' ? 'active' : ''}`}
              onClick={() => setTab('runtime')}
            >
              <SettingsIcon size={12} />
              <span>运行时参数</span>
              {(config || machine.runtime) && (
                <b className="font-mono">g{config?.generation ?? machine.runtime?.configGeneration ?? 0}</b>
              )}
            </button>
          </div>

          <span className="pane-subtitle tabular">
            心跳 {formatDateTime(machine.lastSeen)}
            {machine.createdAt ? ` · 注册 ${formatDateTime(machine.createdAt)}` : ''}
          </span>
        </>
      }
      footer={
        <div style={{ width: '100%', display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 10, flexWrap: 'wrap' }}>
          <span
            className="pane-subtitle"
            style={{ color: metadataDirty ? 'var(--accent-amber)' : undefined }}
          >
            {metadataDirty
              ? '语义名片有未保存的更改'
              : '在气泡窗内切换页签即可完成浏览文件、下发任务与参数调整，无需跳转页面'}
          </span>
          <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
            <CopyButton text={machine.id} label="复制 Machine ID" size="sm" />
            <button
              type="button"
              className="btn btn-secondary btn-sm"
              disabled={busy}
              onClick={onClose}
            >
              关闭
            </button>
          </div>
        </div>
      }
    >
      {/* TAB 1: Overview & AI Semantic Card */}
      {tab === 'overview' && (
        <div className="workbench-scroll">
          {/* AI Semantic Card */}
          <div className="semantic-card" aria-label="AI 语义名片">
            <div className="semantic-card-head">
              <span className="semantic-card-title">AI 语义名片</span>
              <span className="tag-badge semantic">MCP 选机可检索</span>
            </div>

            <div className="semantic-preset-row" aria-label="快捷角色标签">
              {PRESET_TAGS.map((preset) => {
                const active = parsedTags.some((tag) => tag.toLocaleLowerCase() === preset.toLocaleLowerCase())
                return (
                  <button
                    key={preset}
                    type="button"
                    className={`semantic-preset-pill ${active ? 'active' : ''}`}
                    onClick={() => togglePresetTag(preset)}
                  >
                    {active ? `✓ ${preset}` : `+ ${preset}`}
                  </button>
                )
              })}
            </div>

            <div className="form-row" style={{ gap: 8 }}>
              <div className="form-field" style={{ gap: 3 }}>
                <label htmlFor="machine-tags-input" className="kv-label">语义标签（逗号或空格分隔）</label>
                <input
                  id="machine-tags-input"
                  aria-label="机器语义标签"
                  className="form-input"
                  style={{ fontSize: '12px', padding: '6px 10px', minHeight: 34 }}
                  placeholder="如：个人电脑, 主力开发机, GPU"
                  value={tagsDraft}
                  onChange={(event) => setTagsDraft(event.target.value)}
                />
              </div>

              <div className="form-field" style={{ gap: 3 }}>
                <label htmlFor="machine-desc-input" className="kv-label">用途备注（帮助 AI 自动选机与定位常用路径）</label>
                <textarea
                  id="machine-desc-input"
                  aria-label="机器用途备注"
                  className="form-textarea"
                  rows={2}
                  style={{ fontSize: '12px', padding: '6px 10px', resize: 'vertical', minHeight: 48 }}
                  placeholder="例：主力 Windows 开发机，桌面存有月度报表，装有 Java 25 与 Docker"
                  value={descriptionDraft}
                  onChange={(event) => setDescriptionDraft(event.target.value)}
                />
              </div>
            </div>

            <div className="semantic-card-footer">
              <span
                className="pane-subtitle tabular"
                style={{ color: metadataInvalid ? 'var(--accent-rose)' : undefined }}
              >
                {parsedTags.length}/12 标签 · {trimmedDescription.length}/512 字
              </span>
              <button
                type="button"
                className="btn btn-primary btn-xs"
                disabled={!metadataDirty || metadataInvalid || savingMetadata}
                onClick={() => void handleSaveMetadata()}
              >
                {savingMetadata ? '保存中…' : '保存语义名片'}
              </button>
            </div>
          </div>

          {/* Live Host & Agent Telemetry Watermarks */}
          <TelemetryCard
            telemetry={machine.telemetry}
            online={machine.online}
            telemetryEnabled={machine.telemetryEnabled}
            onConfigureTelemetry={() => setTab('runtime')}
          />

          {/* 24h Downsampled Telemetry Trend Sparkline */}
          <TelemetryTrendChart
            machineId={machine.id}
            token={token}
            liveTelemetry={machine.telemetry}
            telemetryEnabled={machine.telemetryEnabled}
          />

          {/* Balanced 2-Column Identity & Runtime Quotas */}
          <div className="machine-modal-grid">
            <div className="machine-modal-section" aria-label="节点标识与能力">
              <span className="machine-modal-section-title">节点标识与已启用能力</span>
              <div className="kv-grid">
                <div className="kv-cell" style={{ gridColumn: '1 / -1' }}>
                  <div className="kv-label" style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
                    <span>Machine ID</span>
                    <CopyButton text={machine.id} label="复制" size="sm" />
                  </div>
                  <div className="kv-value font-mono" style={{ fontSize: '11.5px', marginTop: 2 }}>
                    {machine.id}
                  </div>
                </div>
                <div className="kv-cell">
                  <div className="kv-label">Host ID</div>
                  <div className="kv-value font-mono" style={{ fontSize: '11.5px' }}>{machine.hostId}</div>
                </div>
                <div className="kv-cell">
                  <div className="kv-label">主机名</div>
                  <div className="kv-value font-mono" style={{ fontSize: '11.5px' }}>{machine.hostname || '—'}</div>
                </div>
                <div className="kv-cell">
                  <div className="kv-label">Agent 版本</div>
                  <div className="kv-value font-mono">{machine.version || '—'}</div>
                </div>
                <div className="kv-cell">
                  <div className="kv-label">系统 / 架构</div>
                  <div className="kv-value">{machine.os ?? '—'} · {machine.arch ?? '—'}</div>
                </div>
                {machine.defaultCwd && (
                  <div className="kv-cell" style={{ gridColumn: '1 / -1' }}>
                    <div className="kv-label">默认工作目录</div>
                    <div className="kv-value font-mono" style={{ fontSize: '11.5px' }}>{machine.defaultCwd}</div>
                  </div>
                )}
              </div>

              <div style={{ marginTop: 2 }}>
                <div className="kv-label" style={{ marginBottom: 5 }}>已启用能力</div>
                <div style={{ display: 'flex', flexWrap: 'wrap', gap: 5 }}>
                  {machine.capabilities.length > 0 ? (
                    machine.capabilities.map((cap) => (
                      <span key={cap} className="tag-badge accent">{cap}</span>
                    ))
                  ) : (
                    <span className="pane-subtitle">暂无声明能力</span>
                  )}
                </div>
              </div>
            </div>

            <div className="machine-modal-section" aria-label="运行时资源与隔离配额">
              <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 8 }}>
                <span className="machine-modal-section-title">运行时资源与隔离配额</span>
                <button
                  type="button"
                  className="btn btn-ghost btn-xs"
                  onClick={() => setTab('runtime')}
                >
                  <SlidersIcon size={11} />
                  <span>调整参数</span>
                </button>
              </div>
              {machine.runtime ? (
                <div className="kv-grid">
                  <div className="kv-cell">
                    <div className="kv-label">配置代际 / 并发</div>
                    <div className="kv-value font-mono">
                      g{machine.runtime.configGeneration} · {machine.runtime.maxConcurrency} 并发
                    </div>
                  </div>
                  <div className="kv-cell">
                    <div className="kv-label">浏览器 Worker / 超时</div>
                    <div className="kv-value tabular">
                      {machine.runtime.maxBrowserWorkers} · {machine.runtime.maxTaskDurationSeconds > 0
                        ? `${machine.runtime.maxTaskDurationSeconds}s`
                        : '无上限'}
                    </div>
                  </div>
                  <div className="kv-cell">
                    <div className="kv-label">子进程预算（单/总）</div>
                    <div className="kv-value tabular">
                      {machine.runtime.maxChildProcesses} / {machine.runtime.maxTotalChildProcesses}
                    </div>
                  </div>
                  <div className="kv-cell">
                    <div className="kv-label">输出上限（单/聚合）</div>
                    <div className="kv-value tabular" style={{ fontSize: '11.5px' }}>
                      {formatBytes(machine.runtime.maxOutputBytes)} / {formatBytes(machine.runtime.maxAggregateOutputBytes)}
                    </div>
                  </div>
                  <div className="kv-cell">
                    <div className="kv-label">资源隔离</div>
                    <div className="kv-value font-mono" style={{ fontSize: '11.5px' }}>{machine.runtime.resourceEnforcement}</div>
                  </div>
                  <div className="kv-cell">
                    <div className="kv-label">内存 / CPU 配额</div>
                    <div className="kv-value tabular" style={{ fontSize: '11.5px' }}>
                      {machine.runtime.maxRssBytes > 0 ? formatBytes(machine.runtime.maxRssBytes) : '不限'}
                      {' · '}
                      {machine.runtime.maxCpuSeconds > 0 ? `${machine.runtime.maxCpuSeconds}s` : '不限'}
                    </div>
                  </div>
                  <div className="kv-cell" style={{ gridColumn: '1 / -1' }}>
                    <div className="kv-label">桌面 / 浏览器会话状态</div>
                    <div className="kv-value" style={{ fontSize: '11.5px' }}>
                      {machine.runtime.desktopSessionAvailable ? '桌面就绪' : '桌面关闭'}
                      {' · '}
                      {machine.runtime.browserSessionAvailable ? '浏览器就绪' : '浏览器关闭'}
                    </div>
                  </div>
                </div>
              ) : (
                <p className="pane-subtitle" style={{ margin: 0 }}>
                  当前 Agent 尚未上报运行时配额描述，等待下一次心跳同步。
                </p>
              )}
            </div>
          </div>
        </div>
      )}

      {/* TAB 2: Embedded File Manager */}
      {tab === 'files' && (
        <FilesView
          key={machine.id}
          token={token}
          machines={[machine]}
          initialMachineId={machine.id}
          lockedMachineId={machine.id}
          embedded
        />
      )}

      {/* TAB 3: In-Place Task Dispatch & Live Output */}
      {tab === 'tasks' && (
        <div className="workbench-task-pane" aria-label="机器任务执行工作台">
          {/* Compact Inline Quick Task Composer */}
          <form className="workbench-quick-composer" onSubmit={handleDispatchTask}>
            <div className="workbench-quick-row">
              <select
                className="form-select"
                aria-label="快捷任务类型"
                value={taskKind}
                onChange={(event) => {
                  setTaskKind(event.target.value as 'command' | 'desktop' | 'browser')
                  setTaskCommand('')
                }}
                style={{ width: 152, minHeight: 30, padding: '3px 26px 3px 10px', fontSize: 12 }}
              >
                <option value="command">Command · 命令行</option>
                <option value="desktop">Desktop · 桌面控制</option>
                <option value="browser">Browser · 浏览器</option>
              </select>

              <input
                type="text"
                className="form-input font-mono"
                aria-label="工作目录"
                placeholder={`工作目录（默认 ${machine.defaultCwd || 'Agent 默认'}）`}
                value={taskCwd}
                onChange={(event) => setTaskCwd(event.target.value)}
                style={{ flex: '1 1 200px', minHeight: 30, padding: '4px 10px', fontSize: 12 }}
              />

              <input
                type="number"
                className="form-input tabular"
                aria-label="超时秒数"
                min={1}
                value={taskTimeout}
                onChange={(event) => setTaskTimeout(event.target.value)}
                title="超时时限（秒）"
                style={{ width: 84, minHeight: 30, padding: '4px 8px', fontSize: 12 }}
              />

              <button
                type="submit"
                className="btn btn-primary btn-sm"
                disabled={submittingTask || !canRunSelectedKind}
              >
                <PlayIcon size={12} />
                <span>{submittingTask ? '提交中…' : '立即入队执行'}</span>
              </button>
            </div>

            {taskKind === 'desktop' ? (
              <div className="workbench-quick-row">
                <select
                  className="form-select"
                  aria-label="桌面操作类型"
                  value={desktopOperation}
                  onChange={(event) => setDesktopOperation(event.target.value)}
                  style={{ width: 210, minHeight: 30, padding: '3px 26px 3px 10px', fontSize: 12 }}
                >
                  <option value="screenshot">screenshot · 屏幕截屏</option>
                  <option value="screens">screens · 枚举显示器</option>
                  <option value="windows">windows · 枚举顶层窗口</option>
                  <option value="clipboard_read">clipboard_read · 读取剪贴板</option>
                  <option value="click">click · 鼠标单击</option>
                  <option value="key">key · 模拟按键</option>
                  <option value="type">type · 键盘文本输入</option>
                  <option value="focus">focus · 激活置顶窗口</option>
                </select>
                {['key', 'type'].includes(desktopOperation) && (
                  <input
                    type="text"
                    className="form-input font-mono"
                    placeholder={desktopOperation === 'key' ? '按键如 Return 或 Control_L+c' : '输入文本内容'}
                    value={desktopText}
                    onChange={(event) => setDesktopText(event.target.value)}
                    style={{ flex: 1, minHeight: 30, padding: '4px 10px', fontSize: 12 }}
                  />
                )}
                {desktopOperation === 'click' && (
                  <>
                    <input type="number" className="form-input" placeholder="X" value={desktopX} onChange={(e) => setDesktopX(e.target.value)} style={{ width: 84, minHeight: 30, padding: '4px 8px', fontSize: 12 }} />
                    <input type="number" className="form-input" placeholder="Y" value={desktopY} onChange={(e) => setDesktopY(e.target.value)} style={{ width: 84, minHeight: 30, padding: '4px 8px', fontSize: 12 }} />
                  </>
                )}
                {desktopOperation === 'focus' && (
                  <input
                    type="text"
                    className="form-input"
                    placeholder="窗口匹配标题，如 Chrome"
                    value={desktopWindowTitle}
                    onChange={(event) => setDesktopWindowTitle(event.target.value)}
                    style={{ flex: 1, minHeight: 30, padding: '4px 10px', fontSize: 12 }}
                  />
                )}
              </div>
            ) : (
              <div className="workbench-quick-row">
                <input
                  type="text"
                  className="form-input font-mono"
                  aria-label="快捷执行命令"
                  placeholder={taskKind === 'browser' ? '输入 Browser 请求 JSON，如 {"operation":"snapshot"}' : '输入 Shell 命令后按回车立即下发，如 git status --short 或 hostname'}
                  value={taskCommand}
                  onChange={(event) => setTaskCommand(event.target.value)}
                  disabled={!canRunSelectedKind}
                  style={{ flex: 1, minHeight: 32, padding: '5px 10px', fontSize: 12 }}
                />
              </div>
            )}

            {!canRunSelectedKind && (
              <span className="pane-subtitle" style={{ color: 'var(--accent-amber)' }}>
                {machine.online
                  ? `该机器当前未启用「${taskKind}」能力，请切换任务类型或检查 Agent 启动配置。`
                  : '该机器当前处于离线状态，上线后可立即下发新任务；下方仍可查看历史执行记录。'}
              </span>
            )}
          </form>

          {/* Machine Task History + Live Terminal Inspector */}
          <div className="workbench-task-split">
            <div className="workbench-subpane">
              <div className="workbench-subpane-head">
                <span>本机最近任务</span>
                <span className="tag-badge tabular">{machineTasks.length}</span>
              </div>
              <div className="pane-scroll">
                {machineTasks.length > 0 ? (
                  <div className="feed-list">
                    {machineTasks.map((item) => {
                      const active = item.id === selectedTask?.id
                      const summary = summarizeTaskCommand(item)
                      return (
                        <button
                          key={item.id}
                          type="button"
                          className={`feed-item ${active ? 'active' : ''}`}
                          aria-current={active ? 'true' : undefined}
                          onClick={() => setSelectedTaskId(item.id)}
                        >
                          <div className="feed-item-top">
                            <span className="tag-badge accent">{item.kind}</span>
                            <StatusBadge
                              label={getTaskStatusLabel(item.status)}
                              tone={getTaskTone(item.status)}
                              pulse={!isTaskTerminal(item.status)}
                            />
                          </div>
                          <div className="feed-item-sub font-mono" title={summary}>{summary}</div>
                          <div className="feed-item-meta tabular">
                            <span className="font-mono">{item.id.slice(0, 12)}</span>
                            <span>{formatTime(item.createdAt)}</span>
                          </div>
                        </button>
                      )
                    })}
                  </div>
                ) : (
                  <EmptyState
                    title="暂无本机任务记录"
                    description="在上方输入命令即可直接下发并实时追踪终端输出"
                  />
                )}
              </div>
            </div>

            <div className="workbench-subpane" style={{ padding: 10 }}>
              {selectedTask ? (
                <TaskInspectorPanel
                  key={selectedTask.id}
                  task={selectedTask}
                  machineName={machine.name}
                  token={token}
                  onRefresh={() => onRefresh?.()}
                  showInlineTabs
                />
              ) : (
                <EmptyState
                  title="选择一条本机任务"
                  description="提交新任务或在左侧点击任意记录，这里会直接展示实时终端输出与工件"
                />
              )}
            </div>
          </div>
        </div>
      )}

      {/* TAB 4: Runtime Parameters & Dynamic Config */}
      {tab === 'runtime' && (
        <div className="workbench-scroll" aria-label="机器运行时参数">
          <div className="machine-modal-grid">
            {/* Left: Dynamic Configuration Form */}
            <div className="machine-modal-section">
              <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 8 }}>
                <span className="machine-modal-section-title">动态调优参数（实时推送至 Agent）</span>
                <div style={{ display: 'flex', alignItems: 'center', gap: 6 }}>
                  {config && <span className="tag-badge accent font-mono">代际 g{config.generation}</span>}
                  <button
                    type="button"
                    className="btn btn-secondary btn-xs"
                    disabled={loadingConfig || savingConfig}
                    onClick={() => void loadConfig(machine.id)}
                  >
                    <RefreshCwIcon size={11} />
                    <span>{loadingConfig ? '读取中…' : '刷新'}</span>
                  </button>
                </div>
              </div>

              {loadingConfig && !config ? (
                <EmptyState title="正在读取 Agent 配置…" description="从 Center 获取该节点最新代际参数" />
              ) : (
                <form onSubmit={handleSaveConfig} style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
                  <div className="form-group" style={{ marginBottom: 0 }}>
                    <label className="form-label" htmlFor="wb-poll-interval">
                      轮询心跳间隔 (ms)
                    </label>
                    <input
                      id="wb-poll-interval"
                      type="number"
                      className="form-input tabular"
                      min={250}
                      max={60000}
                      step={50}
                      value={pollIntervalMs}
                      onChange={(event) => setPollIntervalMs(Number(event.target.value))}
                      required
                    />
                    <span className="pane-subtitle" style={{ marginTop: 3, display: 'block' }}>
                      建议 500–5000 ms，越小任务响应越快，越大越省网络心跳开销。
                    </span>
                  </div>

                  <div className="form-group" style={{ marginBottom: 0 }}>
                    <label className="form-label" htmlFor="wb-max-concurrency">
                      最大并发任务槽位
                    </label>
                    <input
                      id="wb-max-concurrency"
                      type="number"
                      className="form-input tabular"
                      min={1}
                      max={64}
                      value={maxConcurrency}
                      onChange={(event) => setMaxConcurrency(Number(event.target.value))}
                      required
                    />
                    <span className="pane-subtitle" style={{ marginTop: 3, display: 'block' }}>
                      控制该节点同时执行的命令/文件任务并发数，提交后采用乐观锁代际校验安全下发。
                    </span>
                  </div>

                  <div className="setting-row" style={{ padding: '8px 0', borderTop: '1px solid var(--glass-border-subtle)' }}>
                    <div>
                      <div className="setting-row-title">实时遥测上报</div>
                      <div className="setting-row-desc">
                        关闭后该节点立刻停止采集 CPU/内存/Agent RSS 与运行时指标（零额外系统调用）
                      </div>
                    </div>
                    <button
                      type="button"
                      role="switch"
                      aria-checked={telemetryEnabledDraft}
                      aria-label="切换单机遥测上报"
                      className="glass-switch"
                      onClick={() => setTelemetryEnabledDraft((value) => !value)}
                    >
                      <span className="glass-switch-thumb" />
                    </button>
                  </div>

                  <div className="form-group" style={{ marginBottom: 0 }}>
                    <label className="form-label" htmlFor="wb-telemetry-interval">
                      遥测采样间隔 (秒)
                    </label>
                    <input
                      id="wb-telemetry-interval"
                      type="number"
                      className="form-input tabular"
                      min={15}
                      max={300}
                      step={5}
                      disabled={!telemetryEnabledDraft}
                      value={telemetryIntervalDraft}
                      onChange={(event) => setTelemetryIntervalDraft(Number(event.target.value))}
                      required
                    />
                    <span className="pane-subtitle" style={{ marginTop: 3, display: 'block' }}>
                      范围 15–300 秒（默认 30 秒），调大可进一步降低采样频率。
                    </span>
                  </div>

                  <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 8, marginTop: 4, flexWrap: 'wrap' }}>
                    <button
                      type="button"
                      className="btn btn-secondary btn-sm"
                      disabled={savingConfig || !config || config.generation <= 1}
                      onClick={() => void handleRollbackConfig()}
                    >
                      回滚上一代
                    </button>
                    <button
                      type="submit"
                      className="btn btn-primary btn-sm"
                      disabled={savingConfig || loadingConfig}
                    >
                      {savingConfig ? '应用中…' : '保存并下发参数'}
                    </button>
                  </div>
                </form>
              )}
            </div>

            {/* Right: Agent-Reported Resource & Isolation Profile */}
            <div className="machine-modal-section">
              <span className="machine-modal-section-title">Agent 实时上报的资源与安全配额</span>
              {machine.runtime ? (
                <div className="kv-grid">
                  <div className="kv-cell">
                    <div className="kv-label">生效配置代际</div>
                    <div className="kv-value font-mono">g{machine.runtime.configGeneration}</div>
                  </div>
                  <div className="kv-cell">
                    <div className="kv-label">上报并发槽位</div>
                    <div className="kv-value tabular">{machine.runtime.maxConcurrency}</div>
                  </div>
                  <div className="kv-cell">
                    <div className="kv-label">浏览器 Worker 上限</div>
                    <div className="kv-value tabular">{machine.runtime.maxBrowserWorkers}</div>
                  </div>
                  <div className="kv-cell">
                    <div className="kv-label">单任务超时硬限制</div>
                    <div className="kv-value tabular">
                      {machine.runtime.maxTaskDurationSeconds > 0 ? `${machine.runtime.maxTaskDurationSeconds}s` : '无上限'}
                    </div>
                  </div>
                  <div className="kv-cell">
                    <div className="kv-label">子进程上限（单任务 / 全局）</div>
                    <div className="kv-value tabular">
                      {machine.runtime.maxChildProcesses} / {machine.runtime.maxTotalChildProcesses}
                    </div>
                  </div>
                  <div className="kv-cell">
                    <div className="kv-label">输出保护（单任务 / 聚合）</div>
                    <div className="kv-value tabular" style={{ fontSize: 11.5 }}>
                      {formatBytes(machine.runtime.maxOutputBytes)} / {formatBytes(machine.runtime.maxAggregateOutputBytes)}
                    </div>
                  </div>
                  <div className="kv-cell">
                    <div className="kv-label">进程隔离策略</div>
                    <div className="kv-value font-mono" style={{ fontSize: 11.5 }}>{machine.runtime.resourceEnforcement}</div>
                  </div>
                  <div className="kv-cell">
                    <div className="kv-label">内存 RSS / CPU 上限</div>
                    <div className="kv-value tabular" style={{ fontSize: 11.5 }}>
                      {machine.runtime.maxRssBytes > 0 ? formatBytes(machine.runtime.maxRssBytes) : '不限'}
                      {' · '}
                      {machine.runtime.maxCpuSeconds > 0 ? `${machine.runtime.maxCpuSeconds}s` : '不限'}
                    </div>
                  </div>
                  <div className="kv-cell" style={{ gridColumn: '1 / -1' }}>
                    <div className="kv-label">交互会话可用性</div>
                    <div className="kv-value" style={{ fontSize: 11.5 }}>
                      桌面控制：{machine.runtime.desktopSessionAvailable ? '已就绪' : '未启用'}
                      {' · '}
                      浏览器控制：{machine.runtime.browserSessionAvailable ? '已就绪' : '未启用'}
                    </div>
                  </div>
                </div>
              ) : (
                <EmptyState
                  title="尚未收到运行时描述"
                  description="节点上线完成心跳后会自动同步本机资源配额与隔离状态"
                />
              )}
            </div>
          </div>
        </div>
      )}
    </GlassDialog>
  )
}
