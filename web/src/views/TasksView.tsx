import { useEffect, useMemo, useState } from 'react'
import { PlusIcon, ServerIcon, TerminalIcon } from '../icons/Icons'
import { StatusBadge } from '../components/StatusBadge'
import { CopyButton } from '../components/CopyButton'
import { EmptyState } from '../components/EmptyState'
import { PaginationBar } from '../components/PaginationBar'
import { GlassDialog } from '../components/GlassDialog'
import { TaskDetailModal, summarizeTaskCommand } from '../components/TaskDetailModal'
import { MachineWorkbenchModal, type MachineWorkbenchTab } from '../components/MachineWorkbenchModal'
import { useToast } from '../components/ToastProvider'
import {
  cancelTask,
  createTask,
  listTasksPage,
  type Machine,
  type Task,
} from '../api'
import { usePagedTail, usePagination } from '../utils'
import { commandForDisplay } from '../commandDisplay'
import {
  formatBytes,
  formatDateTime,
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
  onMachineUpdated?: (machine: Machine) => void
  query: string
  initialMachineId?: string
}

export function TasksView({
  rows,
  machines,
  adminToken,
  onRefresh,
  onMachineUpdated,
  query,
  initialMachineId = '',
}: TasksViewProps) {
  const notify = useToast()
  const [composerOpen, setComposerOpen] = useState(false)
  const [statusFilter, setStatusFilter] = useState<string>('all')
  const [kindFilter, setKindFilter] = useState<string>('all')
  const [inspectedTaskId, setInspectedTaskId] = useState('')
  const [optimisticTask, setOptimisticTask] = useState<Task | null>(null)
  const [inspectedMachine, setInspectedMachine] = useState<{ machineId: string; tab: MachineWorkbenchTab } | null>(null)
  const [cancelingId, setCancelingId] = useState('')
  const paged = usePagedTail(rows, 50, (offset, limit) => listTasksPage(adminToken, offset, limit))

  const taskList = useMemo(() => {
    const base = paged.rows ?? []
    if (optimisticTask && !base.some((t) => t.id === optimisticTask.id)) {
      return [optimisticTask, ...base]
    }
    return base
  }, [paged.rows, optimisticTask])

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

  const inspectedTask = useMemo(
    () => (inspectedTaskId ? taskList.find((t) => t.id === inspectedTaskId) ?? null : null),
    [inspectedTaskId, taskList],
  )
  const activeMachine = inspectedMachine
    ? machines.find((m) => m.id === inspectedMachine.machineId) ?? null
    : null

  const quickCancel = async (taskId: string) => {
    if (!window.confirm('确认中断并取消该任务吗？')) return
    setCancelingId(taskId)
    try {
      await cancelTask(adminToken, taskId)
      notify('已提交任务取消请求', 'success')
      onRefresh()
    } catch (err) {
      notify(err instanceof Error ? err.message : '取消任务失败', 'error')
    } finally {
      setCancelingId('')
    }
  }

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

          <span className="pane-subtitle">点击任意任务在气泡窗内切换实时输出、原始命令与工件</span>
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

      {/* Full-Width Single-Viewport Tasks Table */}
      <section className="glass-pane" aria-label="任务列表" style={{ flex: 1, minHeight: 0 }}>
        <div className="pane-scroll">
          <table className="data-table">
            <thead>
              <tr>
                <th>类型与任务 ID</th>
                <th>目标机器</th>
                <th>命令 / 请求摘要</th>
                <th>输出与进度</th>
                <th>状态</th>
                <th>创建时间</th>
                <th style={{ textAlign: 'right' }}>操作</th>
              </tr>
            </thead>
            <tbody>
              {pagination.pagedItems.length > 0 ? (
                pagination.pagedItems.map((task) => {
                  const isOpen = task.id === inspectedTask?.id
                  const terminal = isTaskTerminal(task.status)
                  const progressPercent = task.progressPercent == null ? null : Math.max(0, Math.min(100, task.progressPercent))
                  const summary = summarizeTaskCommand(task)
                  const targetMachine = machines.find((m) => m.id === task.machineId)
                  return (
                    <tr
                      key={task.id}
                      data-selected={isOpen}
                      onClick={() => setInspectedTaskId(task.id)}
                      style={{ cursor: 'pointer' }}
                    >
                      <td>
                        <button
                          type="button"
                          className="row-select-btn"
                          aria-haspopup="dialog"
                          onClick={(event) => {
                            event.stopPropagation()
                            setInspectedTaskId(task.id)
                          }}
                        >
                          <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap' }}>
                            <span className="tag-badge accent">{task.kind}</span>
                            <span className="font-mono" style={{ fontSize: 12, color: 'var(--text-primary)', fontWeight: 600 }}>
                              {task.id.slice(0, 16)}
                            </span>
                          </div>
                        </button>
                      </td>
                      <td onClick={(event) => event.stopPropagation()}>
                        {targetMachine ? (
                          <button
                            type="button"
                            className="row-select-btn"
                            aria-haspopup="dialog"
                            style={{ width: 'auto' }}
                            title="打开该机器工作台"
                            onClick={() => setInspectedMachine({ machineId: targetMachine.id, tab: 'overview' })}
                          >
                            <span style={{ display: 'inline-flex', alignItems: 'center', gap: 5, fontSize: 12.5, fontWeight: 600, color: 'var(--text-primary)' }}>
                              <ServerIcon size={12} style={{ color: 'var(--accent-primary)' }} />
                              {targetMachine.name}
                            </span>
                          </button>
                        ) : (
                          <span className="font-mono" style={{ fontSize: 12 }}>
                            {machineNames[task.machineId] ?? task.machineId}
                          </span>
                        )}
                      </td>
                      <td>
                        <div className="table-summary-cell font-mono" title={summary}>
                          {summary}
                        </div>
                        {task.cwd && (
                          <div className="font-mono" style={{ fontSize: 10.5, color: 'var(--text-tertiary)', marginTop: 2 }}>
                            {task.cwd}
                          </div>
                        )}
                      </td>
                      <td>
                        <div style={{ display: 'flex', flexDirection: 'column', gap: 4, minWidth: 110 }}>
                          <span className="font-mono tabular" style={{ fontSize: 11.5, color: 'var(--text-secondary)' }}>
                            {formatBytes(task.outputBytes)}
                            {task.exitCode != null ? ` · exit ${task.exitCode}` : ''}
                            {task.artifactBytes > 0 ? ` · 工件 ${formatBytes(task.artifactBytes)}` : ''}
                          </span>
                          {!terminal && progressPercent != null && (
                            <div className="progress-rail" style={{ height: 4 }}>
                              <div className="progress-fill" style={{ width: `${progressPercent}%` }} />
                            </div>
                          )}
                        </div>
                      </td>
                      <td>
                        <StatusBadge
                          label={getTaskStatusLabel(task.status)}
                          tone={getTaskTone(task.status)}
                          pulse={!terminal}
                        />
                      </td>
                      <td style={{ whiteSpace: 'nowrap' }}>
                        <span className="font-mono tabular" style={{ fontSize: 11, color: 'var(--text-tertiary)' }}>
                          {formatDateTime(task.createdAt)}
                        </span>
                      </td>
                      <td style={{ textAlign: 'right' }} onClick={(event) => event.stopPropagation()}>
                        <div className="machine-row-actions">
                          <button
                            type="button"
                            className="btn btn-primary btn-xs"
                            aria-haspopup="dialog"
                            onClick={() => setInspectedTaskId(task.id)}
                          >
                            <TerminalIcon size={12} />
                            <span>详情</span>
                          </button>
                          {!terminal && (
                            <button
                              type="button"
                              className="btn btn-danger btn-xs"
                              disabled={cancelingId === task.id}
                              onClick={() => void quickCancel(task.id)}
                            >
                              {cancelingId === task.id ? '取消中…' : '取消'}
                            </button>
                          )}
                          <CopyButton text={task.id} label="ID" size="sm" />
                        </div>
                      </td>
                    </tr>
                  )
                })
              ) : (
                <tr>
                  <td colSpan={7} style={{ padding: 0 }}>
                    <EmptyState
                      title="暂无匹配的任务记录"
                      description="下发命令、桌面或浏览器任务后，这里将实时追踪进度与控制台输出"
                      action={{ label: '新建执行任务', onClick: () => setComposerOpen(true) }}
                    />
                  </td>
                </tr>
              )}
            </tbody>
          </table>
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
            onPageSizeChange={pagination.setPageSize}
            pageSizeOptions={[12, 25, 50]}
            serverHasMore={paged.hasMore}
            serverLoading={paged.loadingMore}
            serverError={paged.loadError}
            onServerLoadMore={paged.loadMore}
            unit="条"
          />
        </div>
      </section>

      {/* In-Place Multi-Tab Task Detail Modal */}
      <TaskDetailModal
        task={inspectedTask}
        machineName={inspectedTask ? (machineNames[inspectedTask.machineId] ?? inspectedTask.machineId) : ''}
        token={adminToken}
        onClose={() => setInspectedTaskId('')}
        onRefresh={onRefresh}
        onInspectMachine={(machineId) => {
          setInspectedTaskId('')
          setInspectedMachine({ machineId, tab: 'overview' })
        }}
      />

      {/* In-Place Machine Workbench Modal (Zero Page Jump from Tasks) */}
      <MachineWorkbenchModal
        machine={activeMachine}
        token={adminToken}
        tasks={taskList}
        initialTab={inspectedMachine?.tab ?? 'overview'}
        onClose={() => setInspectedMachine(null)}
        onMachineUpdated={onMachineUpdated}
        onRefresh={onRefresh}
      />

      {/* Liquid Glass Task Composer Modal */}
      <TaskComposerDialog
        open={composerOpen}
        machines={machines}
        token={adminToken}
        initialMachineId={initialMachineId}
        onClose={() => setComposerOpen(false)}
        onCreated={(task) => {
          setOptimisticTask(task)
          setInspectedTaskId(task.id)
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
      subtitle="提交后写入 Center 队列，并在气泡窗中实时回传 UTF-8 有界输出与工件"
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
