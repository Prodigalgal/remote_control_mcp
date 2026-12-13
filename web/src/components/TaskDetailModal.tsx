import { useEffect, useMemo, useState } from 'react'
import { AlertCircleIcon, DownloadIcon, FileCodeIcon, ServerIcon, TerminalIcon } from '../icons/Icons'
import { StatusBadge } from './StatusBadge'
import { CopyButton } from './CopyButton'
import { TerminalOutput } from './TerminalOutput'
import { EmptyState } from './EmptyState'
import { GlassDialog } from './GlassDialog'
import { useToast } from './ToastProvider'
import { cancelTask, readTaskArtifact, type Task } from '../api'
import { useTaskOutput } from '../useTaskOutput'
import { commandForDisplay } from '../commandDisplay'
import {
  formatBytes,
  formatDateTime,
  getTaskStatusLabel,
  getTaskTone,
  isTaskTerminal,
} from '../lib/format'

export type TaskInspectorTab = 'output' | 'command' | 'artifact'

function formatMillisDelta(startIso?: string, endIso?: string): string | null {
  if (!startIso || !endIso) return null
  const start = Date.parse(startIso)
  const end = Date.parse(endIso)
  if (!Number.isFinite(start) || !Number.isFinite(end)) return null
  const ms = Math.max(0, end - start)
  if (ms < 1000) return `${ms} ms`
  if (ms < 60_000) return `${(ms / 1000).toFixed(2)} s`
  const mins = Math.floor(ms / 60_000)
  const secs = Math.round((ms % 60_000) / 1000)
  return `${mins}m ${secs}s`
}

function tryParseObject(raw?: string): Record<string, unknown> | null {
  if (!raw) return null
  const trimmed = raw.trim()
  if (!trimmed.startsWith('{')) return null
  try {
    const parsed = JSON.parse(trimmed)
    return parsed && typeof parsed === 'object' && !Array.isArray(parsed)
      ? parsed as Record<string, unknown>
      : null
  } catch {
    return null
  }
}

export function summarizeTaskCommand(task: Task): string {
  if (task.kind === 'desktop' && task.desktop) {
    const d = task.desktop
    const op = String(d.operation ?? 'desktop')
    if (d.ref) return `${op} ref=${String(d.ref)}${d.text ? ` "${String(d.text).slice(0, 32)}"` : ''}`
    if (d.x != null && d.y != null) {
      const space = d.coord_space ? ` [${String(d.coord_space)}]` : ''
      const tail = d.x2 != null && d.y2 != null ? ` → (${String(d.x2)}, ${String(d.y2)})` : ''
      return `${op} (${String(d.x)}, ${String(d.y)})${tail}${space}`
    }
    if (d.executable) return `${op}: ${String(d.executable)}`
    if (d.key) return `${op}: ${String(d.key)}`
    if (d.text) return `${op}: "${String(d.text).slice(0, 48)}"`
    if (d.window_title) return `${op}: ${String(d.window_title)}`
    if (op === 'screenshot') {
      const w = d.max_width != null ? `${String(d.max_width)}px` : '1280px'
      const fmt = d.format ? String(d.format) : 'jpeg'
      return `screenshot (${w} ${fmt})`
    }
    return op
  }
  if (task.kind === 'file_transfer' && task.fileTransfer) {
    const ft = task.fileTransfer
    const dir = String(ft.direction ?? 'transfer')
    const src = ft.source_path ? String(ft.source_path) : ''
    const dst = ft.destination_path ? String(ft.destination_path) : ''
    const name = ft.file_name ? String(ft.file_name) : ''
    if (src) return `${dir}: ${src}`
    if (dst) return `${dir}: ${name ? `${name} → ` : ''}${dst}`
    return `${dir}: ${name || String(ft.transfer_id ?? 'file_transfer')}`
  }
  if (task.kind === 'files' && task.command) {
    const request = tryParseObject(task.command)
    if (request) {
      const op = String(request.operation ?? 'files')
      const target = String(request.path || '磁盘与根目录')
      const dest = request.destination_path ? ` → ${String(request.destination_path)}` : ''
      const extra = op === 'grep' && request.pattern
        ? ` /${String(request.pattern)}/`
        : op === 'read' && (request.start_line != null || request.end_line != null)
          ? ` [L${String(request.start_line ?? 1)}..${String(request.end_line ?? 'EOF')}]`
          : ''
      return `${op}: ${target}${dest}${extra}`
    }
  }
  if (task.kind === 'browser' && task.command) {
    const request = tryParseObject(task.command)
    if (request) {
      const action = String(request.action ?? request.operation ?? 'browser')
      if (request.url) return `${action}: ${String(request.url)}`
      if (request.ref) return `${action} ref=${String(request.ref)}`
      if (request.selector) return `${action} ${String(request.selector)}`
      return action
    }
  }
  return commandForDisplay(task.command || task.kind)
}

interface TaskInspectorPanelProps {
  task: Task
  machineName: string
  token: string
  onRefresh: () => void
  tab?: TaskInspectorTab
  onTabChange?: (next: TaskInspectorTab) => void
  showInlineTabs?: boolean
  onInspectMachine?: (machineId: string) => void
}

/** Reusable real-time task output, structured input payload, timing breakdown, and artifact inspector. */
export function TaskInspectorPanel({
  task: listedTask,
  machineName,
  token,
  onRefresh,
  tab: controlledTab,
  onTabChange,
  showInlineTabs = true,
  onInspectMachine,
}: TaskInspectorPanelProps) {
  const notify = useToast()
  const [internalTab, setInternalTab] = useState<TaskInspectorTab>('output')
  const tab = controlledTab ?? internalTab
  const setTab = (next: TaskInspectorTab) => {
    if (onTabChange) onTabChange(next)
    else setInternalTab(next)
  }

  const [canceling, setCanceling] = useState(false)
  const [showOriginalCommand, setShowOriginalCommand] = useState(false)
  const [outputEncoding, setOutputEncoding] = useState('auto')
  const logs = useTaskOutput(token, listedTask, true, outputEncoding)
  const task = logs.task

  const [artifactUrl, setArtifactUrl] = useState('')
  const [artifactMime, setArtifactMime] = useState(task.artifactMime ?? '')
  const [artifactSha256, setArtifactSha256] = useState(task.artifactSha256 ?? '')
  const [artifactBytes, setArtifactBytes] = useState(task.artifactBytes)
  const [artifactText, setArtifactText] = useState<string | null>(null)
  const [loadingArtifact, setLoadingArtifact] = useState(false)
  const [artifactAttempted, setArtifactAttempted] = useState(false)

  useEffect(() => () => {
    if (artifactUrl) URL.revokeObjectURL(artifactUrl)
  }, [artifactUrl])

  const parsedCommandJson = useMemo(() => tryParseObject(task.command), [task.command])

  const rawPayloadText = useMemo(() => {
    if (task.kind === 'desktop' && task.desktop) return JSON.stringify(task.desktop)
    if (task.kind === 'file_transfer' && task.fileTransfer) return JSON.stringify(task.fileTransfer)
    return task.command || task.kind
  }, [task.command, task.desktop, task.fileTransfer, task.kind])

  const readableCommand = useMemo(() => {
    if (task.kind === 'desktop' && task.desktop) {
      return JSON.stringify(task.desktop, null, 2)
    }
    if (task.kind === 'file_transfer' && task.fileTransfer) {
      return JSON.stringify(task.fileTransfer, null, 2)
    }
    if (parsedCommandJson && (task.kind === 'files' || task.kind === 'browser')) {
      return JSON.stringify(parsedCommandJson, null, 2)
    }
    return commandForDisplay(task.command || task.kind)
  }, [task.command, task.desktop, task.fileTransfer, task.kind, parsedCommandJson])

  const hasEscapes = readableCommand !== rawPayloadText
  const terminal = isTaskTerminal(task.status)
  const hasArtifact = task.artifactBytes > 0 || Boolean(task.artifactSha256) || Boolean(task.artifactMime)
  const progressPercent = task.progressPercent == null ? null : Math.max(0, Math.min(100, task.progressPercent))
  const pidValue = task.progressUnit === 'pid' && task.progressCurrent != null ? task.progressCurrent : null

  const queueWait = formatMillisDelta(task.createdAt, task.dispatchedAt)
  const startupWait = formatMillisDelta(task.dispatchedAt, task.startedAt)
  const execDuration = formatMillisDelta(task.startedAt, task.finishedAt)
  const totalDuration = formatMillisDelta(task.createdAt, task.finishedAt)

  const shellSession = task.env?.['__RCM_SHELL_SESSION']
  const closeSession = task.env?.['__RCM_SHELL_SESSION_CLOSE'] === 'true'
  const userEnvEntries = useMemo(() => {
    if (!task.env) return []
    return Object.entries(task.env).filter(([key]) => !key.startsWith('__RCM_'))
  }, [task.env])

  const isFileEdit = task.kind === 'files' && parsedCommandJson?.operation === 'edit'
    && typeof parsedCommandJson.old_text === 'string'

  const loadArtifact = async () => {
    setLoadingArtifact(true)
    setArtifactAttempted(true)
    try {
      const res = await readTaskArtifact(token, task.id)
      const nextUrl = URL.createObjectURL(res.blob)
      const nextMime = res.mimeType || task.artifactMime || 'application/octet-stream'
      setArtifactMime(nextMime)
      setArtifactSha256(res.sha256 || task.artifactSha256 || '')
      setArtifactBytes(res.blob.size)
      setArtifactText(null)
      if (nextMime.toLowerCase().startsWith('text/') && res.blob.size <= 512 * 1024) {
        setArtifactText(await res.blob.text())
      }
      setArtifactUrl((prev) => {
        if (prev) URL.revokeObjectURL(prev)
        return nextUrl
      })
    } catch (err) {
      notify(err instanceof Error ? err.message : '读取工件失败', 'error')
    } finally {
      setLoadingArtifact(false)
    }
  }

  useEffect(() => {
    if (tab === 'artifact' && hasArtifact && !artifactUrl && !loadingArtifact && !artifactAttempted) {
      void loadArtifact()
    }
  }, [tab, hasArtifact, artifactUrl, loadingArtifact, artifactAttempted])

  const handleCancel = async () => {
    if (!window.confirm('确认中断并取消该任务吗？')) return
    setCanceling(true)
    try {
      await cancelTask(token, task.id)
      notify('已提交任务取消请求', 'success')
      onRefresh()
    } catch (err) {
      notify(err instanceof Error ? err.message : '取消任务失败', 'error')
    } finally {
      setCanceling(false)
    }
  }

  return (
    <div style={{ flex: 1, minHeight: 0, display: 'flex', flexDirection: 'column', gap: 10, overflow: 'hidden' }}>
      {showInlineTabs && (
        <div
          style={{
            flex: '0 0 auto',
            display: 'flex',
            alignItems: 'center',
            justifyContent: 'space-between',
            gap: 8,
            flexWrap: 'wrap',
          }}
        >
          <div style={{ display: 'flex', alignItems: 'center', gap: 6, minWidth: 0 }}>
            <TerminalIcon size={14} style={{ color: 'var(--accent-primary)', flexShrink: 0 }} />
            <span className="font-mono" style={{ fontWeight: 700, fontSize: 12, color: 'var(--text-primary)' }}>
              {task.id.slice(0, 18)}
            </span>
            <CopyButton text={task.id} label="" size="sm" />
            <StatusBadge label={getTaskStatusLabel(task.status)} tone={getTaskTone(task.status)} pulse={!terminal} />
          </div>

          <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap' }}>
            <div className="segmented-group" role="tablist" aria-label="任务详情视图">
              <button
                type="button"
                role="tab"
                aria-selected={tab === 'output'}
                className={`segmented-btn ${tab === 'output' ? 'active' : ''}`}
                onClick={() => setTab('output')}
              >
                实时输出
              </button>
              <button
                type="button"
                role="tab"
                aria-selected={tab === 'command'}
                className={`segmented-btn ${tab === 'command' ? 'active' : ''}`}
                onClick={() => setTab('command')}
              >
                输入与参数
              </button>
              {hasArtifact && (
                <button
                  type="button"
                  role="tab"
                  aria-selected={tab === 'artifact'}
                  className={`segmented-btn ${tab === 'artifact' ? 'active' : ''}`}
                  onClick={() => setTab('artifact')}
                >
                  工件
                </button>
              )}
            </div>
            {!terminal && (
              <button type="button" className="btn btn-danger btn-xs" onClick={handleCancel} disabled={canceling}>
                {canceling ? '取消中…' : '取消'}
              </button>
            )}
          </div>
        </div>
      )}

      {/* Compact Meta Strip */}
      <div className="workbench-meta-strip">
        <span>
          节点：
          {onInspectMachine ? (
            <button
              type="button"
              className="btn btn-ghost btn-xs"
              style={{ padding: '0 4px', minHeight: 20, verticalAlign: 'baseline' }}
              onClick={() => onInspectMachine(task.machineId)}
            >
              <ServerIcon size={11} />
              <strong style={{ color: 'var(--accent-primary)' }}>{machineName}</strong>
            </button>
          ) : (
            <strong style={{ color: 'var(--text-primary)' }}>{machineName}</strong>
          )}
        </span>
        <span>类型：<strong style={{ color: 'var(--text-primary)' }}>{task.kind}</strong></span>
        <span className="tabular">投递：第 {task.attempt} 次</span>
        <span className="tabular">输出：{formatBytes(task.outputBytes)}</span>
        {task.exitCode != null && (
          <span className="tabular">
            退出码：<strong style={{ color: task.exitCode === 0 ? 'var(--accent-emerald)' : 'var(--accent-rose)' }}>{task.exitCode}</strong>
          </span>
        )}
        {pidValue != null && (
          <span className="font-mono tabular">
            PID：<strong style={{ color: 'var(--accent-cyan)' }}>{pidValue}</strong>
          </span>
        )}
        {totalDuration && (
          <span className="tabular">
            总耗时：<strong style={{ color: 'var(--text-primary)' }}>{totalDuration}</strong>
            {queueWait ? ` (唤醒 ${queueWait})` : ''}
          </span>
        )}
        {task.cwd && <span className="font-mono" style={{ fontSize: '11px' }}>目录：{task.cwd}</span>}
        {task.progressPhase && (
          <span style={{ color: 'var(--accent-primary)' }}>
            {task.progressPhase}
            {task.progressMessage ? ` · ${task.progressMessage}` : ''}
            {progressPercent != null ? ` (${progressPercent}%)` : ''}
          </span>
        )}
      </div>

      {/* Tab Body */}
      <div style={{ flex: 1, minHeight: 0, display: 'flex', flexDirection: 'column', gap: 10, overflow: 'hidden' }}>
        {tab === 'output' && (
          <>
            {task.error && (
              <div className="callout warning" style={{ flex: '0 0 auto' }}>
                <AlertCircleIcon size={15} />
                <span>错误信息：{task.error}</span>
              </div>
            )}
            <TerminalOutput
              title={task.kind === 'command' ? '命令输出 (UTF-8)' : `${task.kind} 任务输出`}
              content={logs.output}
              error={logs.error}
              loading={logs.loading}
              live={logs.live}
              receivedAt={logs.receivedAt}
              onRefresh={logs.refresh}
              onLoadMore={logs.loadMore}
              onLoadAll={logs.loadAll}
              hasMore={logs.more && !logs.live}
              encoding={outputEncoding}
              onEncodingChange={setOutputEncoding}
              detectedEncoding={logs.detectedEncoding}
              loadedBytes={logs.loadedBytes}
              totalBytes={task.outputBytes}
              decodingError={logs.decodingError}
              downloadName={`${task.id}-output.log`}
              preferStructuredJson={task.kind !== 'command'}
            />
            {logs.cropped && (
              <div className="pane-subtitle">日志较长，当前显示最新部分。任务完成后可点击「刷新」从头读取或「加载全部」。</div>
            )}
            {task.outputTruncated && (
              <div className="callout warning">
                <AlertCircleIcon size={15} />
                <span>输出已被 Agent 有界截断，超出大小保护限制。</span>
              </div>
            )}
          </>
        )}

        {tab === 'command' && (
          <div className="workbench-scroll" aria-label="指令输入与执行参数">
            {/* Timing & Latency Breakdown */}
            <div className="task-timing-strip" aria-label="任务执行耗时分析">
              <div className="telemetry-mini-cell">
                <span className="kv-label">排队 / 唤醒延迟</span>
                <strong className="tabular font-mono">{queueWait ?? '—'}</strong>
                <span className="telemetry-tile-meta tabular">创建 {formatDateTime(task.createdAt)}</span>
              </div>
              <div className="telemetry-mini-cell">
                <span className="kv-label">Agent 启动耗时</span>
                <strong className="tabular font-mono">{startupWait ?? '—'}</strong>
                <span className="telemetry-tile-meta tabular">派发 {formatDateTime(task.dispatchedAt)}</span>
              </div>
              <div className="telemetry-mini-cell">
                <span className="kv-label">实际执行耗时</span>
                <strong className="tabular font-mono">{execDuration ?? (terminal ? '—' : '运行中…')}</strong>
                <span className="telemetry-tile-meta tabular">开始 {formatDateTime(task.startedAt)}</span>
              </div>
              <div className="telemetry-mini-cell">
                <span className="kv-label">端到端总耗时</span>
                <strong className="tabular font-mono">{totalDuration ?? '—'}</strong>
                <span className="telemetry-tile-meta tabular">完成 {formatDateTime(task.finishedAt)}</span>
              </div>
            </div>

            {/* Structured Input Metadata */}
            <div className="machine-modal-section" style={{ gap: 8 }}>
              <span className="machine-modal-section-title">执行上下文与输入参数</span>
              <div className="kv-grid">
                <div className="kv-cell">
                  <div className="kv-label">工作目录 (CWD)</div>
                  <div className="kv-value font-mono" style={{ fontSize: 11.5 }}>{task.cwd || '默认目录'}</div>
                </div>
                <div className="kv-cell">
                  <div className="kv-label">超时配置 / 能力要求</div>
                  <div className="kv-value tabular" style={{ fontSize: 11.5 }}>
                    {task.timeoutSeconds > 0 ? `${task.timeoutSeconds}s` : '持久/默认'}
                    {task.requiredCapability ? ` · ${task.requiredCapability}` : ''}
                  </div>
                </div>
                {(task.laneMode || task.risk) && (
                  <div className="kv-cell">
                    <div className="kv-label">调度通道 / 风险等级</div>
                    <div className="kv-value font-mono" style={{ fontSize: 11.5 }}>
                      {task.laneMode || 'default'} · {task.risk || 'low'}
                    </div>
                  </div>
                )}
                {(shellSession || pidValue != null) && (
                  <div className="kv-cell">
                    <div className="kv-label">Shell 会话 / 进程 PID</div>
                    <div className="kv-value font-mono" style={{ fontSize: 11.5 }}>
                      {shellSession ? `${shellSession}${closeSession ? ' (执行后关闭)' : ''}` : '无会话'}
                      {pidValue != null ? ` · PID ${pidValue}` : ''}
                    </div>
                  </div>
                )}
              </div>

              {userEnvEntries.length > 0 && (
                <div style={{ marginTop: 2 }}>
                  <div className="kv-label" style={{ marginBottom: 4 }}>注入环境变量（敏感字段已脱敏）</div>
                  <div className="task-env-table">
                    {userEnvEntries.map(([key, value]) => (
                      <div key={key} className="task-env-row font-mono">
                        <span className="task-env-key">{key}</span>
                        <span className="task-env-val">{value}</span>
                      </div>
                    ))}
                  </div>
                </div>
              )}
            </div>

            {/* Surgical Edit Preview when files_write(edit) */}
            {isFileEdit && parsedCommandJson && (
              <div className="machine-modal-section" aria-label="局部编辑内容对比">
                <span className="machine-modal-section-title">
                  局部替换预览 · {String(parsedCommandJson.path ?? '')}
                  {parsedCommandJson.replace_all ? ' (全部替换)' : ' (唯一匹配)'}
                </span>
                <div className="task-diff-grid">
                  <div>
                    <div className="kv-label" style={{ color: 'var(--accent-rose)', marginBottom: 4 }}>原文本 (old_text)</div>
                    <pre className="code-surface" style={{ margin: 0, maxHeight: 180 }}>{String(parsedCommandJson.old_text ?? '')}</pre>
                  </div>
                  <div>
                    <div className="kv-label" style={{ color: 'var(--accent-emerald)', marginBottom: 4 }}>替换为 (new_text)</div>
                    <pre className="code-surface" style={{ margin: 0, maxHeight: 180 }}>{String(parsedCommandJson.new_text ?? '')}</pre>
                  </div>
                </div>
              </div>
            )}

            {/* Complete Request / Command Payload */}
            <div className="command-view-toolbar">
              <strong style={{ fontSize: 12.5 }}>
                {task.kind === 'command' ? '完整执行命令' : `${task.kind} 完整输入载荷`} · {hasEscapes && !showOriginalCommand ? '可读显示' : '原文'}
              </strong>
              <div>
                {hasEscapes && (
                  <button
                    type="button"
                    className="btn btn-secondary btn-xs"
                    aria-pressed={showOriginalCommand}
                    onClick={() => setShowOriginalCommand((value) => !value)}
                  >
                    {showOriginalCommand ? '显示可读文本' : '显示原文'}
                  </button>
                )}
                <CopyButton
                  text={rawPayloadText}
                  label={task.kind === 'command' ? '复制原始命令' : '复制原始请求'}
                  size="sm"
                />
              </div>
            </div>
            {hasEscapes && !showOriginalCommand && (
              <p className="command-view-hint">可读显示仅用于查看；复制将保留原始请求或转义命令。</p>
            )}
            <pre className="code-surface" data-command-view={showOriginalCommand ? 'original' : 'readable'}>
              {showOriginalCommand ? rawPayloadText : readableCommand}
            </pre>
            {task.error && (
              <div className="callout warning">
                <AlertCircleIcon size={15} />
                <span>错误信息：{task.error}</span>
              </div>
            )}
          </div>
        )}

        {tab === 'artifact' && (
          <div className="workbench-scroll">
            {!hasArtifact ? (
              <EmptyState
                title="该任务未生成工件"
                description="桌面截屏、浏览器快照或文件打包等任务生成的二进制工件会显示在这里"
              />
            ) : loadingArtifact ? (
              <EmptyState title="正在读取工件…" description="正在从 Center 对象存储拉取任务工件" />
            ) : artifactUrl ? (
              <>
                <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', flexWrap: 'wrap', gap: 8 }}>
                  <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
                    <FileCodeIcon size={15} style={{ color: 'var(--accent-primary)' }} />
                    <span className="tag-badge">{artifactMime}</span>
                    <span className="font-mono tabular">{formatBytes(artifactBytes)}</span>
                  </div>
                  <div style={{ display: 'flex', gap: 6 }}>
                    <button type="button" className="btn btn-secondary btn-xs" onClick={() => void loadArtifact()}>
                      重新读取
                    </button>
                    <a href={artifactUrl} download={`${task.id}-artifact`} className="btn btn-primary btn-xs">
                      <DownloadIcon size={12} />
                      <span>下载工件</span>
                    </a>
                  </div>
                </div>
                {artifactSha256 && (
                  <div className="pane-subtitle font-mono">SHA-256: {artifactSha256}</div>
                )}
                <div className="code-surface" style={{ padding: 10 }}>
                  {artifactMime.toLowerCase().startsWith('image/') && (
                    <img
                      src={artifactUrl}
                      alt={`任务 ${task.id} 工件`}
                      style={{ maxWidth: '100%', maxHeight: '46vh', display: 'block', margin: '0 auto', borderRadius: 8 }}
                    />
                  )}
                  {artifactMime.toLowerCase() === 'application/pdf' && (
                    <iframe
                      src={artifactUrl}
                      title={`任务 ${task.id} PDF`}
                      style={{ width: '100%', height: '48vh', border: 0, borderRadius: 8 }}
                    />
                  )}
                  {artifactMime.toLowerCase().startsWith('audio/') && (
                    <audio controls src={artifactUrl} style={{ width: '100%' }} />
                  )}
                  {artifactMime.toLowerCase().startsWith('video/') && (
                    <video controls src={artifactUrl} style={{ maxWidth: '100%', maxHeight: '44vh', display: 'block', margin: '0 auto' }} />
                  )}
                  {artifactText !== null && (
                    <pre style={{ margin: 0, whiteSpace: 'pre-wrap' }}>{artifactText || '(空文本文件)'}</pre>
                  )}
                </div>
              </>
            ) : (
              <EmptyState
                title="尚未加载工件预览"
                description="点击下方按钮从 Center 安全加载该任务生成的工件"
                action={{ label: '读取工件', onClick: () => void loadArtifact() }}
              />
            )}
          </div>
        )}
      </div>
    </div>
  )
}

interface TaskDetailModalProps {
  task: Task | null
  machineName: string
  token: string
  onClose: () => void
  onRefresh: () => void
  onInspectMachine?: (machineId: string) => void
}

/** In-place Liquid Glass modal for inspecting a task with live output, structured inputs, and artifact tabs. */
export function TaskDetailModal({
  task,
  machineName,
  token,
  onClose,
  onRefresh,
  onInspectMachine,
}: TaskDetailModalProps) {
  const notify = useToast()
  const [tab, setTab] = useState<TaskInspectorTab>('output')
  const [canceling, setCanceling] = useState(false)

  useEffect(() => {
    setTab('output')
  }, [task?.id])

  if (!task) return null

  const terminal = isTaskTerminal(task.status)
  const hasArtifact = task.artifactBytes > 0 || Boolean(task.artifactSha256) || Boolean(task.artifactMime)
  const summary = summarizeTaskCommand(task)
  const totalDuration = formatMillisDelta(task.createdAt, task.finishedAt)

  const handleCancel = async () => {
    if (!window.confirm('确认中断并取消该任务吗？')) return
    setCanceling(true)
    try {
      await cancelTask(token, task.id)
      notify('已提交任务取消请求', 'success')
      onRefresh()
    } catch (err) {
      notify(err instanceof Error ? err.message : '取消任务失败', 'error')
    } finally {
      setCanceling(false)
    }
  }

  return (
    <GlassDialog
      open={Boolean(task)}
      title={`任务详情 · ${task.id}`}
      subtitle={`${machineName} · ${task.kind} · ${summary.length > 96 ? `${summary.slice(0, 96)}…` : summary}`}
      size="xl"
      fillBody
      busy={canceling}
      onClose={onClose}
      headerExtra={
        <>
          <StatusBadge label={getTaskStatusLabel(task.status)} tone={getTaskTone(task.status)} pulse={!terminal} />
          <CopyButton text={task.id} label="ID" size="sm" />
          {!terminal && (
            <button type="button" className="btn btn-danger btn-xs" onClick={handleCancel} disabled={canceling}>
              {canceling ? '取消中…' : '取消任务'}
            </button>
          )}
        </>
      }
      tabs={
        <>
          <div className="segmented-group" role="tablist" aria-label="任务气泡页签">
            <button
              type="button"
              role="tab"
              aria-selected={tab === 'output'}
              className={`segmented-btn ${tab === 'output' ? 'active' : ''}`}
              onClick={() => setTab('output')}
            >
              <span>实时输出</span>
              <b className="tabular">{formatBytes(task.outputBytes)}</b>
            </button>
            <button
              type="button"
              role="tab"
              aria-selected={tab === 'command'}
              className={`segmented-btn ${tab === 'command' ? 'active' : ''}`}
              onClick={() => setTab('command')}
            >
              <span>输入与参数</span>
            </button>
            {hasArtifact && (
              <button
                type="button"
                role="tab"
                aria-selected={tab === 'artifact'}
                className={`segmented-btn ${tab === 'artifact' ? 'active' : ''}`}
                onClick={() => setTab('artifact')}
              >
                <span>任务工件</span>
                <b className="tabular">{formatBytes(task.artifactBytes)}</b>
              </button>
            )}
          </div>
          {onInspectMachine && (
            <button
              type="button"
              className="btn btn-secondary btn-xs"
              onClick={() => onInspectMachine(task.machineId)}
            >
              <ServerIcon size={12} />
              <span>打开机器工作台</span>
            </button>
          )}
        </>
      }
      footer={
        <div style={{ width: '100%', display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 10, flexWrap: 'wrap' }}>
          <span className="pane-subtitle tabular">
            创建于 {formatDateTime(task.createdAt)}
            {task.startedAt ? ` · 开始 ${formatDateTime(task.startedAt)}` : ''}
            {task.finishedAt ? ` · 结束 ${formatDateTime(task.finishedAt)}` : ''}
            {totalDuration ? ` · 共耗时 ${totalDuration}` : ''}
          </span>
          <button type="button" className="btn btn-secondary btn-sm" onClick={onClose}>
            关闭
          </button>
        </div>
      }
    >
      <TaskInspectorPanel
        key={task.id}
        task={task}
        machineName={machineName}
        token={token}
        onRefresh={onRefresh}
        tab={tab}
        onTabChange={setTab}
        showInlineTabs={false}
        onInspectMachine={onInspectMachine}
      />
    </GlassDialog>
  )
}
