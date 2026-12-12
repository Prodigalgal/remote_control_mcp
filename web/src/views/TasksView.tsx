import { useEffect, useMemo, useState } from 'react'
import { AlertCircleIcon, DownloadIcon, FileCodeIcon, PlusIcon, TerminalIcon } from '../icons/Icons'
import { StatusBadge } from '../components/StatusBadge'
import { CopyButton } from '../components/CopyButton'
import { TerminalOutput } from '../components/TerminalOutput'
import { EmptyState } from '../components/EmptyState'
import { PaginationBar } from '../components/PaginationBar'
import { GlassDialog } from '../components/GlassDialog'
import { useToast } from '../components/ToastProvider'
import {
  cancelTask,
  createTask,
  listTasksPage,
  readTaskArtifact,
  type Machine,
  type Task,
} from '../api'
import { usePagedTail, usePagination } from '../utils'
import { useTaskOutput } from '../useTaskOutput'
import { commandForDisplay } from '../commandDisplay'
import {
  formatBytes,
  formatTime,
  getTaskStatusLabel,
  getTaskTone,
  isTaskActive,
  isTaskTerminal,
} from '../lib/format'

interface TasksViewProps {
  rows: Task[] | null
  machines: Machine[]
  adminToken: string
  onRefresh: () => void
  query: string
  initialMachineId?: string
}

export function TasksView({
  rows,
  machines,
  adminToken,
  onRefresh,
  query,
  initialMachineId = '',
}: TasksViewProps) {
  const [composerOpen, setComposerOpen] = useState(false)
  const [statusFilter, setStatusFilter] = useState<string>('all')
  const [kindFilter, setKindFilter] = useState<string>('all')
  const [selectedTaskId, setSelectedTaskId] = useState('')
  const paged = usePagedTail(rows, 50, (offset, limit) => listTasksPage(adminToken, offset, limit))

  const taskList = paged.rows ?? []
  const machineNames = useMemo(() => Object.fromEntries(machines.map((m) => [m.id, m.name])), [machines])

  const filteredTasks = useMemo(() => taskList
    .filter((task) => {
      if (statusFilter === 'active') return isTaskActive(task.status)
      if (statusFilter === 'completed') return task.status === 'completed' || task.status === 'succeeded'
      if (statusFilter !== 'all') return task.status === statusFilter
      return true
    })
    .filter((task) => kindFilter === 'all' || task.kind === kindFilter)
    .filter((task) => {
      if (!query.trim()) return true
      const q = query.toLowerCase()
      return (
        task.id.toLowerCase().includes(q) ||
        task.command?.toLowerCase().includes(q) ||
        commandForDisplay(task.command ?? '').toLowerCase().includes(q) ||
        task.machineId.toLowerCase().includes(q) ||
        (machineNames[task.machineId]?.toLowerCase().includes(q) ?? false) ||
        task.kind.toLowerCase().includes(q)
      )
    }), [taskList, statusFilter, kindFilter, query, machineNames])

  const pagination = usePagination(filteredTasks, { defaultPageSize: 12 })

  useEffect(() => {
    if (!filteredTasks.length) {
      setSelectedTaskId('')
      return
    }
    if (!filteredTasks.some((task) => task.id === selectedTaskId)) {
      setSelectedTaskId(filteredTasks[0].id)
    }
  }, [filteredTasks, selectedTaskId])

  const selectedTask = filteredTasks.find((task) => task.id === selectedTaskId) ?? null

  return (
    <div className="workspace view-enter">
      {/* Compact Toolbar */}
      <div className="view-toolbar glass-shell">
        <div className="view-toolbar-group">
          <div className="segmented-group" role="tablist" aria-label="任务状态筛选">
            <button
              type="button"
              role="tab"
              aria-selected={statusFilter === 'all'}
              className={`segmented-btn ${statusFilter === 'all' ? 'active' : ''}`}
              onClick={() => setStatusFilter('all')}
            >
              <span>全部</span>
              <b>{taskList.length}</b>
            </button>
            <button
              type="button"
              role="tab"
              aria-selected={statusFilter === 'active'}
              className={`segmented-btn ${statusFilter === 'active' ? 'active' : ''}`}
              onClick={() => setStatusFilter('active')}
            >
              <span>运行中</span>
              <b style={{ color: 'var(--accent-primary)' }}>{taskList.filter((t) => isTaskActive(t.status)).length}</b>
            </button>
            <button
              type="button"
              role="tab"
              aria-selected={statusFilter === 'completed'}
              className={`segmented-btn ${statusFilter === 'completed' ? 'active' : ''}`}
              onClick={() => setStatusFilter('completed')}
            >
              <span>成功</span>
              <b style={{ color: 'var(--accent-emerald)' }}>
                {taskList.filter((t) => t.status === 'completed' || t.status === 'succeeded').length}
              </b>
            </button>
            <button
              type="button"
              role="tab"
              aria-selected={statusFilter === 'failed'}
              className={`segmented-btn ${statusFilter === 'failed' ? 'active' : ''}`}
              onClick={() => setStatusFilter('failed')}
            >
              <span>失败</span>
              <b style={{ color: 'var(--accent-rose)' }}>{taskList.filter((t) => t.status === 'failed').length}</b>
            </button>
          </div>

          <select
            className="form-select"
            aria-label="筛选任务类型"
            value={kindFilter}
            onChange={(event) => setKindFilter(event.target.value)}
            style={{ width: 126, minHeight: 30, padding: '3px 26px 3px 10px', fontSize: 12 }}
          >
            <option value="all">全部类型</option>
            <option value="command">command</option>
            <option value="desktop">desktop</option>
            <option value="browser">browser</option>
            <option value="files">files</option>
          </select>
        </div>

        <button
          type="button"
          className="btn btn-primary btn-sm"
          onClick={() => setComposerOpen(true)}
        >
          <PlusIcon size={14} />
          <span>新建任务</span>
        </button>
      </div>

      {/* Master-Detail Split Workspace */}
      <div className="split-grid master-left">
        {/* Left: Task Feed */}
        <section className="glass-pane" aria-label="任务列表">
          <header className="pane-header">
            <div className="pane-title-group">
              <TerminalIcon size={15} style={{ color: 'var(--accent-primary)' }} />
              <h2 className="pane-title">执行记录</h2>
              <span className="tag-badge tabular">{filteredTasks.length}</span>
            </div>
          </header>

          <div className="pane-scroll">
            {pagination.pagedItems.length > 0 ? (
              <div className="feed-list">
                {pagination.pagedItems.map((task) => {
                  const isActive = task.id === selectedTask?.id
                  const terminal = isTaskTerminal(task.status)
                  const progressPercent = task.progressPercent == null ? null : Math.max(0, Math.min(100, task.progressPercent))
                  const summary = summarizeTaskCommand(task)
                  return (
                    <button
                      key={task.id}
                      type="button"
                      className={`feed-item ${isActive ? 'active' : ''}`}
                      aria-current={isActive ? 'true' : undefined}
                      onClick={() => setSelectedTaskId(task.id)}
                    >
                      <div className="feed-item-top">
                        <div style={{ display: 'flex', alignItems: 'center', gap: 6, minWidth: 0 }}>
                          <span className="tag-badge accent">{task.kind}</span>
                          <span className="feed-item-title">{machineNames[task.machineId] ?? task.machineId}</span>
                        </div>
                        <StatusBadge
                          label={getTaskStatusLabel(task.status)}
                          tone={getTaskTone(task.status)}
                          pulse={!terminal}
                        />
                      </div>

                      <div className="feed-item-sub font-mono" title={summary}>
                        {summary}
                      </div>

                      {!terminal && progressPercent != null && (
                        <div className="progress-rail" style={{ height: 4 }}>
                          <div className="progress-fill" style={{ width: `${progressPercent}%` }} />
                        </div>
                      )}

                      <div className="feed-item-meta tabular">
                        <span className="font-mono">{task.id.slice(0, 14)} · {formatBytes(task.outputBytes)}</span>
                        <span>{formatTime(task.createdAt)}</span>
                      </div>
                    </button>
                  )
                })}
              </div>
            ) : (
              <EmptyState
                title="暂无匹配的任务记录"
                description="下发命令、桌面或浏览器任务后，这里将实时追踪进度与控制台输出"
                action={{ label: '新建执行任务', onClick: () => setComposerOpen(true) }}
              />
            )}
          </div>

          <div className="pane-footer">
            <PaginationBar
              currentPage={pagination.currentPage}
              totalPages={pagination.totalPages}
              totalItems={pagination.totalItems}
              startIndex={pagination.startIndex}
              endIndex={pagination.endIndex}
              pageSize={pagination.pageSize}
              onPageChange={pagination.goToPage}
              serverHasMore={paged.hasMore}
              serverLoading={paged.loadingMore}
              serverError={paged.loadError}
              onServerLoadMore={paged.loadMore}
              compact
              unit="条"
            />
          </div>
        </section>

        {/* Right: Selected Task Inspector */}
        <section className="glass-pane" aria-label="任务详情与实时输出">
          {selectedTask ? (
            <TaskInspector
              key={selectedTask.id}
              task={selectedTask}
              machineName={machineNames[selectedTask.machineId] ?? selectedTask.machineId}
              token={adminToken}
              onRefresh={onRefresh}
            />
          ) : (
            <EmptyState
              title="选择一条任务查看输出"
              description="在左侧列表中点击任意任务，右侧将实时跟随终端回显、原始请求与生成工件"
            />
          )}
        </section>
      </div>

      {/* Liquid Glass Task Composer Modal */}
      <TaskComposerDialog
        open={composerOpen}
        machines={machines}
        token={adminToken}
        initialMachineId={initialMachineId}
        onClose={() => setComposerOpen(false)}
        onCreated={(task) => {
          setSelectedTaskId(task.id)
          setStatusFilter('all')
          setKindFilter('all')
          pagination.goToPage(1)
          setComposerOpen(false)
          onRefresh()
        }}
      />
    </div>
  )
}

function summarizeTaskCommand(task: Task): string {
  const readable = commandForDisplay(task.command || task.kind)
  if (task.kind === 'files' && task.command) {
    try {
      const request = JSON.parse(task.command)
      return `${request.operation}: ${request.path || '磁盘与根目录'}${request.destination_path ? ` → ${request.destination_path}` : ''}`
    } catch {
      /* Fallback to readable command string. */
    }
  }
  return readable
}

function TaskInspector({
  task: listedTask,
  machineName,
  token,
  onRefresh,
}: {
  task: Task
  machineName: string
  token: string
  onRefresh: () => void
}) {
  const notify = useToast()
  const [tab, setTab] = useState<'output' | 'command' | 'artifact'>('output')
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

  useEffect(() => () => {
    if (artifactUrl) URL.revokeObjectURL(artifactUrl)
  }, [artifactUrl])

  const readableCommand = useMemo(() => {
    const decoded = commandForDisplay(task.command || task.kind)
    if (task.kind === 'files' && task.command) {
      try {
        return JSON.stringify(JSON.parse(task.command), null, 2)
      } catch {
        /* Fallback to decoded text. */
      }
    }
    return decoded
  }, [task.command, task.kind])

  const hasEscapes = readableCommand !== (task.command || task.kind)
  const terminal = isTaskTerminal(task.status)
  const hasArtifact = task.artifactBytes > 0 || Boolean(task.artifactSha256) || Boolean(task.artifactMime)
  const progressPercent = task.progressPercent == null ? null : Math.max(0, Math.min(100, task.progressPercent))

  const loadArtifact = async () => {
    setLoadingArtifact(true)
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
      setTab('artifact')
    } catch (err) {
      notify(err instanceof Error ? err.message : '读取工件失败', 'error')
    } finally {
      setLoadingArtifact(false)
    }
  }

  const cancel = async () => {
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
    <>
      <header className="pane-header" style={{ flexWrap: 'wrap' }}>
        <div className="pane-title-group">
          <span className="font-mono" style={{ fontWeight: 700, color: 'var(--text-primary)' }}>{task.id}</span>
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
              {task.kind === 'command' ? '命令' : '请求'}
            </button>
            {hasArtifact && (
              <button
                type="button"
                role="tab"
                aria-selected={tab === 'artifact'}
                className={`segmented-btn ${tab === 'artifact' ? 'active' : ''}`}
                onClick={() => {
                  if (!artifactUrl) void loadArtifact()
                  else setTab('artifact')
                }}
              >
                工件
              </button>
            )}
          </div>

          {!terminal && (
            <button type="button" className="btn btn-danger btn-xs" onClick={cancel} disabled={canceling}>
              {canceling ? '取消中…' : '取消'}
            </button>
          )}
        </div>
      </header>

      {/* Compact Meta Strip */}
      <div
        style={{
          flex: '0 0 auto',
          display: 'flex',
          alignItems: 'center',
          gap: 12,
          flexWrap: 'wrap',
          padding: '7px 14px',
          borderBottom: '1px solid var(--glass-border-subtle)',
          fontSize: '11.5px',
          color: 'var(--text-secondary)',
        }}
      >
        <span>节点：<strong style={{ color: 'var(--text-primary)' }}>{machineName}</strong></span>
        <span>类型：<strong style={{ color: 'var(--text-primary)' }}>{task.kind}</strong></span>
        <span className="tabular">投递：第 {task.attempt} 次</span>
        <span className="tabular">输出：{formatBytes(task.outputBytes)}</span>
        {task.exitCode != null && (
          <span className="tabular">
            退出码：<strong style={{ color: task.exitCode === 0 ? 'var(--accent-emerald)' : 'var(--accent-rose)' }}>{task.exitCode}</strong>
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

      {/* Tab Body Filling Remaining Viewport Height */}
      <div className="pane-body" style={{ flex: 1, minHeight: 0, display: 'flex', flexDirection: 'column', gap: 10, overflow: 'hidden' }}>
        {tab === 'output' && (
          <>
            <TerminalOutput
              title={task.kind === 'command' ? '命令输出 (UTF-8)' : '任务输出'}
              content={logs.output}
              error={logs.error}
              loading={logs.loading}
              live={logs.live}
              receivedAt={logs.receivedAt}
              onRefresh={logs.refresh}
              onLoadMore={logs.loadMore}
              hasMore={logs.more && !logs.live}
              encoding={outputEncoding}
              onEncodingChange={setOutputEncoding}
            />
            {logs.cropped && (
              <div className="pane-subtitle">日志较长，当前显示最新部分。任务完成后可点击「刷新」从头读取。</div>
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
          <div className="pane-scroll" style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
            <div className="command-view-toolbar">
              <strong style={{ fontSize: 12.5 }}>
                {task.kind === 'command' ? '命令' : '请求'} · {hasEscapes && !showOriginalCommand ? '可读显示' : '原文'}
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
                  text={task.command || task.kind}
                  label={task.kind === 'command' ? '复制原始命令' : '复制原始请求'}
                  size="sm"
                />
              </div>
            </div>
            {hasEscapes && !showOriginalCommand && (
              <p className="command-view-hint">可读显示仅用于查看；复制将保留原始转义命令。</p>
            )}
            <pre className="code-surface" data-command-view={showOriginalCommand ? 'original' : 'readable'}>
              {showOriginalCommand ? task.command || task.kind : readableCommand}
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
          <div className="pane-scroll" style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
            {loadingArtifact ? (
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
    </>
  )
}

function TaskComposerDialog({
  open,
  machines,
  token,
  initialMachineId,
  onClose,
  onCreated,
}: {
  open: boolean
  machines: Machine[]
  token: string
  initialMachineId: string
  onClose: () => void
  onCreated: (task: Task) => void
}) {
  const notify = useToast()
  const [kind, setKind] = useState<'command' | 'desktop' | 'browser'>('command')
  const eligibleMachines = useMemo(
    () => machines.filter((m) => m.online && m.capabilities.includes(kind)),
    [machines, kind],
  )
  const [machineId, setMachineId] = useState(initialMachineId || eligibleMachines[0]?.id || '')
  const selectedMachineIsEligible = eligibleMachines.some((machine) => machine.id === machineId)

  useEffect(() => {
    if (initialMachineId && eligibleMachines.some((m) => m.id === initialMachineId)) {
      setMachineId(initialMachineId)
    } else if (!selectedMachineIsEligible) {
      setMachineId(eligibleMachines[0]?.id ?? '')
    }
  }, [initialMachineId, machineId, selectedMachineIsEligible, eligibleMachines])

  const [command, setCommand] = useState('')
  const [cwd, setCwd] = useState('')
  const [timeout, setTimeoutValue] = useState('120')
  const [idempotencyKey, setIdempotencyKey] = useState(() => `console-task-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`)

  const [desktopOperation, setDesktopOperation] = useState('screenshot')
  const [desktopExecutable, setDesktopExecutable] = useState('')
  const [desktopArgs, setDesktopArgs] = useState('')
  const [desktopText, setDesktopText] = useState('')
  const [desktopX, setDesktopX] = useState('')
  const [desktopY, setDesktopY] = useState('')
  const [desktopX2, setDesktopX2] = useState('')
  const [desktopY2, setDesktopY2] = useState('')
  const [desktopWindowTitle, setDesktopWindowTitle] = useState('')
  const [submitting, setSubmitting] = useState(false)

  const parseNumber = (val: string) => (val !== '' && !Number.isNaN(Number(val)) ? Number(val) : undefined)

  const handleSubmit = async (event: React.FormEvent) => {
    event.preventDefault()
    if (!token.trim()) {
      notify('请在系统设置中配置 Admin Token', 'warning')
      return
    }
    if (!machineId || !selectedMachineIsEligible) {
      notify('请选择一个在线且具备该能力的 Agent', 'warning')
      return
    }
    if (!command.trim() && kind !== 'desktop') {
      notify('请填写要下发的命令或请求内容', 'warning')
      return
    }
    if (kind === 'desktop') {
      if (desktopOperation === 'launch' && !desktopExecutable.trim()) {
        notify('启动桌面应用需要填写可执行文件路径', 'warning')
        return
      }
      if (desktopOperation === 'key' && !desktopText.trim()) {
        notify('模拟按键操作需要填写键位名称', 'warning')
        return
      }
      if (desktopOperation === 'type' && !desktopText) {
        notify('文本输入操作需要填写输入文本', 'warning')
        return
      }
      if (['click', 'double_click', 'right_click', 'move'].includes(desktopOperation) && (desktopX === '' || desktopY === '')) {
        notify(`${desktopOperation} 需要填写 X 和 Y 坐标`, 'warning')
        return
      }
      if (['drag', 'screenshot_region'].includes(desktopOperation) && (desktopX === '' || desktopY === '' || desktopX2 === '' || desktopY2 === '')) {
        notify(`${desktopOperation} 需要填写起始与目标坐标`, 'warning')
        return
      }
      if (desktopOperation === 'focus' && !desktopWindowTitle.trim()) {
        notify('激活置顶窗口需要填写窗口匹配标题', 'warning')
        return
      }
    }
    setSubmitting(true)
    try {
      const taskCommand = kind === 'browser' ? command.trim() || '{"operation":"snapshot"}' : command.trim()
      const isKeyOp = desktopOperation === 'key'
      const isTypeOp = ['type', 'clipboard_write'].includes(desktopOperation)

      const basePayload: Record<string, unknown> = {
        machine_id: machineId,
        kind,
        required_capability: kind,
        command: kind === 'command' ? command.trim() : taskCommand,
        cwd: cwd.trim() || undefined,
        env: {},
        timeout_seconds: Number(timeout) || (kind === 'browser' ? 300 : 0),
        idempotency_key: idempotencyKey.trim() || undefined,
      }

      if (kind === 'desktop') {
        basePayload.desktop = {
          operation: desktopOperation,
          executable: desktopOperation === 'launch' ? desktopExecutable.trim() || undefined : undefined,
          args: desktopOperation === 'launch' && desktopArgs ? desktopArgs.split('\n').map((item) => item.trim()).filter(Boolean) : [],
          cwd: cwd.trim() || undefined,
          text: isTypeOp ? desktopText || undefined : undefined,
          key: isKeyOp ? desktopText.trim() || undefined : undefined,
          x: parseNumber(desktopX),
          y: parseNumber(desktopY),
          x2: parseNumber(desktopX2),
          y2: parseNumber(desktopY2),
          window_title: desktopWindowTitle.trim() || undefined,
        }
      } else {
        basePayload.desktop = null
      }

      const task = await createTask(token, basePayload)
      notify(`已提交任务 ${task.id}，等待机器执行`, 'success')
      setCommand('')
      setIdempotencyKey(`console-task-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`)
      onCreated(task)
    } catch (err) {
      notify(err instanceof Error ? err.message : '创建任务失败', 'error')
    } finally {
      setSubmitting(false)
    }
  }

  return (
    <GlassDialog
      open={open}
      title="新建后台执行任务"
      subtitle="提交后写入 Center 队列，Agent 实时回传 UTF-8 有界输出与工件"
      wide
      busy={submitting}
      onClose={onClose}
      footer={
        <>
          <button type="button" className="btn btn-secondary btn-sm" disabled={submitting} onClick={onClose}>
            取消
          </button>
          <button
            type="submit"
            form="task-composer-form"
            className="btn btn-primary btn-sm"
            disabled={submitting || !token || !selectedMachineIsEligible}
          >
            {submitting ? '提交中…' : '立即入队执行'}
          </button>
        </>
      }
    >
      <form id="task-composer-form" onSubmit={handleSubmit}>
        <div className="form-row-3">
          <div className="form-group">
            <label className="form-label" htmlFor="task-kind">任务类型</label>
            <select
              id="task-kind"
              className="form-select"
              value={kind}
              onChange={(event) => {
                setKind(event.target.value as 'command' | 'desktop' | 'browser')
                setCommand('')
              }}
            >
              <option value="command">Command · 命令行</option>
              <option value="desktop">Desktop · 桌面控制</option>
              <option value="browser">Browser · 浏览器</option>
            </select>
          </div>

          <div className="form-group">
            <label className="form-label" htmlFor="task-machine">目标 Agent</label>
            <select
              id="task-machine"
              className="form-select"
              value={machineId}
              onChange={(event) => setMachineId(event.target.value)}
              required
            >
              <option value="">{eligibleMachines.length > 0 ? '选择在线 Agent' : '暂无可用 Agent'}</option>
              {eligibleMachines.map((m) => (
                <option key={m.id} value={m.id}>{m.name} · {m.os ?? 'unknown'}</option>
              ))}
            </select>
          </div>

          <div className="form-group">
            <label className="form-label" htmlFor="task-timeout">超时时限 (秒)</label>
            <input
              id="task-timeout"
              type="number"
              className="form-input"
              value={timeout}
              onChange={(event) => setTimeoutValue(event.target.value)}
              min={1}
            />
          </div>
        </div>

        <div className="form-row">
          <div className="form-group">
            <label className="form-label" htmlFor="task-cwd">工作目录 (可选)</label>
            <input
              id="task-cwd"
              type="text"
              className="form-input font-mono"
              placeholder="/opt/app 或 C:\apps"
              value={cwd}
              onChange={(event) => setCwd(event.target.value)}
            />
          </div>

          <div className="form-group">
            <label className="form-label" htmlFor="task-idem">任务幂等键</label>
            <input
              id="task-idem"
              type="text"
              className="form-input font-mono"
              value={idempotencyKey}
              onChange={(event) => setIdempotencyKey(event.target.value)}
            />
          </div>
        </div>

        {kind === 'desktop' ? (
          <div className="glass-subcard" style={{ marginTop: 4 }}>
            <div className="form-group">
              <label className="form-label" htmlFor="desktop-op">桌面操作类型</label>
              <select
                id="desktop-op"
                className="form-select"
                value={desktopOperation}
                onChange={(event) => setDesktopOperation(event.target.value)}
              >
                <option value="screenshot">screenshot · 屏幕截屏</option>
                <option value="screens">screens · 枚举显示器</option>
                <option value="windows">windows · 枚举顶层窗口</option>
                <option value="launch">launch · 启动应用程序</option>
                <option value="click">click · 鼠标单击</option>
                <option value="drag">drag · 鼠标拖拽</option>
                <option value="key">key · 模拟按键</option>
                <option value="type">type · 键盘文本输入</option>
                <option value="clipboard_read">clipboard_read · 读取剪贴板</option>
                <option value="clipboard_write">clipboard_write · 写入剪贴板</option>
                <option value="focus">focus · 激活置顶窗口</option>
              </select>
            </div>

            {desktopOperation === 'launch' && (
              <>
                <div className="form-group">
                  <label className="form-label">可执行文件绝对路径</label>
                  <input
                    type="text"
                    className="form-input font-mono"
                    placeholder="notepad.exe 或 /usr/bin/gedit"
                    value={desktopExecutable}
                    onChange={(event) => setDesktopExecutable(event.target.value)}
                  />
                </div>
                <div className="form-group">
                  <label className="form-label">启动参数（每行一个）</label>
                  <textarea
                    className="form-textarea font-mono"
                    rows={2}
                    value={desktopArgs}
                    onChange={(event) => setDesktopArgs(event.target.value)}
                  />
                </div>
              </>
            )}

            {['type', 'clipboard_write'].includes(desktopOperation) && (
              <div className="form-group">
                <label className="form-label">输入文本内容</label>
                <textarea
                  className="form-textarea"
                  rows={2}
                  value={desktopText}
                  onChange={(event) => setDesktopText(event.target.value)}
                />
              </div>
            )}

            {['click', 'drag'].includes(desktopOperation) && (
              <div className="form-row">
                <div className="form-group">
                  <label className="form-label">坐标 X</label>
                  <input type="number" className="form-input" value={desktopX} onChange={(event) => setDesktopX(event.target.value)} />
                </div>
                <div className="form-group">
                  <label className="form-label">坐标 Y</label>
                  <input type="number" className="form-input" value={desktopY} onChange={(event) => setDesktopY(event.target.value)} />
                </div>
              </div>
            )}

            {desktopOperation === 'drag' && (
              <div className="form-row">
                <div className="form-group">
                  <label className="form-label">目标坐标 X2</label>
                  <input type="number" className="form-input" value={desktopX2} onChange={(event) => setDesktopX2(event.target.value)} />
                </div>
                <div className="form-group">
                  <label className="form-label">目标坐标 Y2</label>
                  <input type="number" className="form-input" value={desktopY2} onChange={(event) => setDesktopY2(event.target.value)} />
                </div>
              </div>
            )}

            {desktopOperation === 'key' && (
              <div className="form-group">
                <label className="form-label">
                  <span>按键名称或组合</span>
                  <span style={{ color: 'var(--accent-rose)' }}>必填</span>
                </label>
                <input
                  type="text"
                  className="form-input font-mono"
                  placeholder="Return, Tab, Escape, Control_L+c"
                  value={desktopText}
                  onChange={(event) => setDesktopText(event.target.value)}
                  required
                />
              </div>
            )}

            {desktopOperation === 'focus' && (
              <div className="form-group">
                <label className="form-label">窗口匹配标题</label>
                <input
                  type="text"
                  className="form-input"
                  placeholder="Chrome 或 Terminal"
                  value={desktopWindowTitle}
                  onChange={(event) => setDesktopWindowTitle(event.target.value)}
                />
              </div>
            )}
          </div>
        ) : (
          <div className="form-group">
            <label className="form-label" htmlFor="task-command">
              {kind === 'browser' ? 'Browser Adapter 请求 JSON' : '执行 Shell 命令行'}
            </label>
            <textarea
              id="task-command"
              className="form-textarea font-mono"
              rows={3}
              placeholder={kind === 'browser' ? '{"operation":"snapshot"}' : '例如：git status --short 或 pnpm test'}
              value={command}
              onChange={(event) => setCommand(event.target.value)}
              required
            />
          </div>
        )}
      </form>
    </GlassDialog>
  )
}
