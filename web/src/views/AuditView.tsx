import { useEffect, useMemo, useState } from 'react'
import { FileCodeIcon, InfoIcon, ServerIcon, SettingsIcon, ShieldIcon, TerminalIcon, TrashIcon } from '../icons/Icons'
import { CopyButton } from '../components/CopyButton'
import { StatusBadge } from '../components/StatusBadge'
import { EmptyState } from '../components/EmptyState'
import { PaginationBar } from '../components/PaginationBar'
import { GlassDialog } from '../components/GlassDialog'
import { TaskInspectorPanel } from '../components/TaskDetailModal'
import { MachineWorkbenchModal, type MachineWorkbenchTab } from '../components/MachineWorkbenchModal'
import { useToast } from '../components/ToastProvider'
import { listAuditPage, purgeAudit, type AuditEvent, type Machine, type Task } from '../api'
import { usePagedTail, usePagination } from '../utils'
import {
  formatDateTime,
  getAuditBehaviorMeta,
  getAuditOutcomeMeta,
  getAuditRiskMeta,
  type AuditDomain,
} from '../lib/format'

type AuditModalTab = 'event' | 'machine' | 'task'

interface AuditViewProps {
  rows: AuditEvent[] | null
  machines: Machine[]
  tasks?: Task[] | null
  token: string
  onRefresh: () => void
  onMachineUpdated?: (machine: Machine) => void
  query: string
}

export function AuditView({
  rows,
  machines,
  tasks = [],
  token,
  onRefresh,
  onMachineUpdated,
  query,
}: AuditViewProps) {
  const notify = useToast()
  const paged = usePagedTail(rows, 100, (offset, limit) => listAuditPage(token, offset, limit))
  const [purging, setPurging] = useState(false)
  const [purgeOpen, setPurgeOpen] = useState(false)
  const [purgeDays, setPurgeDays] = useState('30')
  const [riskFilter, setRiskFilter] = useState<'all' | 'high' | 'medium'>('all')
  const [domainFilter, setDomainFilter] = useState<'all' | AuditDomain>('all')
  const [inspectedId, setInspectedId] = useState('')
  const [modalTab, setModalTab] = useState<AuditModalTab>('event')
  const [workbenchState, setWorkbenchState] = useState<{ machineId: string; tab: MachineWorkbenchTab } | null>(null)

  const machineNames = useMemo(() => Object.fromEntries(machines.map((m) => [m.id, m.name])), [machines])
  const auditEvents = paged.rows ?? []
  const taskList = tasks ?? []

  const filtered = useMemo(() => auditEvents
    .filter((item) => {
      if (riskFilter === 'high') return item.risk === 'high' || item.risk === 'critical'
      if (riskFilter === 'medium') return item.risk === 'medium'
      return true
    })
    .filter((item) => {
      if (domainFilter === 'all') return true
      return getAuditBehaviorMeta(item.eventType).domain === domainFilter
    })
    .filter((item) => {
      if (!query.trim()) return true
      const q = query.toLowerCase()
      const behavior = getAuditBehaviorMeta(item.eventType)
      return (
        item.eventType.toLowerCase().includes(q) ||
        behavior.category.toLowerCase().includes(q) ||
        item.actor.toLowerCase().includes(q) ||
        (item.outcome && item.outcome.toLowerCase().includes(q)) ||
        (item.detail && item.detail.toLowerCase().includes(q)) ||
        (item.agentId && item.agentId.toLowerCase().includes(q))
      )
    }), [auditEvents, riskFilter, domainFilter, query])

  const pagination = usePagination(filtered, { defaultPageSize: 15 })

  const inspectedEvent = useMemo(
    () => (inspectedId ? auditEvents.find((item) => item.id === inspectedId) ?? null : null),
    [inspectedId, auditEvents],
  )
  const relatedMachine = useMemo(
    () => (inspectedEvent?.agentId ? machines.find((m) => m.id === inspectedEvent.agentId) ?? null : null),
    [inspectedEvent?.agentId, machines],
  )
  const relatedTask = useMemo(
    () => (inspectedEvent?.taskId ? taskList.find((t) => t.id === inspectedEvent.taskId) ?? null : null),
    [inspectedEvent?.taskId, taskList],
  )
  const workbenchMachine = workbenchState
    ? machines.find((m) => m.id === workbenchState.machineId) ?? null
    : null

  useEffect(() => {
    setModalTab('event')
  }, [inspectedEvent?.id])

  const confirmPurge = async (event: React.FormEvent) => {
    event.preventDefault()
    const days = parseInt(purgeDays, 10)
    if (Number.isNaN(days) || days < 1) {
      notify('请输入大于 0 的保留天数', 'warning')
      return
    }
    setPurging(true)
    try {
      const result = await purgeAudit(token, days, 500)
      setPurgeOpen(false)
      onRefresh()
      notify(`审计日志清理完成，共移除 ${result.deleted} 条历史记录`, 'success')
    } catch (err) {
      notify(`清理失败: ${err instanceof Error ? err.message : String(err)}`, 'error')
    } finally {
      setPurging(false)
    }
  }

  return (
    <div className="workspace view-enter">
      {/* Compact Toolbar with Risk & Behavior Domain Filters */}
      <div className="view-toolbar glass-shell">
        <div className="view-toolbar-group">
          <div className="segmented-group" role="tablist" aria-label="风险级别筛选">
            <button
              type="button"
              role="tab"
              aria-selected={riskFilter === 'all'}
              className={`segmented-btn ${riskFilter === 'all' ? 'active' : ''}`}
              onClick={() => setRiskFilter('all')}
            >
              <span>全部级别</span>
              <b>{auditEvents.length}</b>
            </button>
            <button
              type="button"
              role="tab"
              aria-selected={riskFilter === 'high'}
              className={`segmented-btn ${riskFilter === 'high' ? 'active' : ''}`}
              onClick={() => setRiskFilter('high')}
            >
              <span style={{ color: 'var(--accent-rose)' }}>高危</span>
              <b>{auditEvents.filter((e) => e.risk === 'high' || e.risk === 'critical').length}</b>
            </button>
            <button
              type="button"
              role="tab"
              aria-selected={riskFilter === 'medium'}
              className={`segmented-btn ${riskFilter === 'medium' ? 'active' : ''}`}
              onClick={() => setRiskFilter('medium')}
            >
              <span style={{ color: 'var(--accent-amber)' }}>中危</span>
              <b>{auditEvents.filter((e) => e.risk === 'medium').length}</b>
            </button>
          </div>

          <select
            className="form-select"
            aria-label="按行为类别筛选"
            value={domainFilter}
            onChange={(event) => setDomainFilter(event.target.value as 'all' | AuditDomain)}
            style={{ width: 136, minHeight: 30, padding: '3px 26px 3px 10px', fontSize: 12 }}
          >
            <option value="all">全部行为</option>
            <option value="task">任务与工件</option>
            <option value="credential">凭证与授权</option>
            <option value="upgrade">升级编排</option>
            <option value="config">配置与治理</option>
          </select>

          <span className="pane-subtitle">点击任意审计记录，在气泡窗内查看载荷、关联机器与关联任务输出</span>
        </div>

        <button
          type="button"
          className="btn btn-secondary btn-sm"
          onClick={() => setPurgeOpen(true)}
          disabled={purging}
        >
          <TrashIcon size={13} />
          <span>归档清理</span>
        </button>
      </div>

      {/* Full-Width Single-Viewport Audit Stream Table */}
      <section className="glass-pane" aria-label="安全审计事件列表" style={{ flex: 1, minHeight: 0 }}>
        <div className="pane-scroll">
          <table className="data-table">
            <thead>
              <tr>
                <th>行为分类与事件</th>
                <th>操作者</th>
                <th>目标节点</th>
                <th>风险</th>
                <th>结果</th>
                <th>详情摘要</th>
                <th>时间</th>
                <th style={{ textAlign: 'right' }}>操作</th>
              </tr>
            </thead>
            <tbody>
              {pagination.pagedItems.length > 0 ? (
                pagination.pagedItems.map((item) => {
                  const behavior = getAuditBehaviorMeta(item.eventType)
                  const risk = getAuditRiskMeta(item.risk)
                  const outcome = getAuditOutcomeMeta(item.outcome)
                  const isOpen = item.id === inspectedEvent?.id
                  const summary = summarizeAuditDetail(item.detail)
                  return (
                    <tr
                      key={item.id}
                      data-selected={isOpen}
                      onClick={() => setInspectedId(item.id)}
                      style={{ cursor: 'pointer' }}
                    >
                      <td>
                        <button
                          type="button"
                          className="row-select-btn"
                          aria-haspopup="dialog"
                          onClick={(event) => {
                            event.stopPropagation()
                            setInspectedId(item.id)
                          }}
                        >
                          <span className="audit-event-cell">
                            <span
                              className="audit-category-dot"
                              aria-hidden="true"
                              style={{ color: behavior.accentColor }}
                            />
                            <StatusBadge label={behavior.category} tone={behavior.tone} />
                            <strong className="font-mono" style={{ color: 'var(--text-primary)', fontSize: 12 }}>
                              {item.eventType}
                            </strong>
                          </span>
                        </button>
                      </td>
                      <td><span className="font-mono">{item.actor}</span></td>
                      <td>
                        <span className="font-mono" style={{ fontSize: 11.5 }}>
                          {item.agentId ? (machineNames[item.agentId] ?? item.agentId) : '—'}
                        </span>
                      </td>
                      <td>
                        <StatusBadge label={risk.label} tone={risk.tone} />
                      </td>
                      <td>
                        <StatusBadge label={outcome.label} tone={outcome.tone} />
                      </td>
                      <td>
                        <div className="table-summary-cell font-mono" style={{ maxWidth: 260, color: 'var(--text-secondary)', fontSize: 11.5 }} title={summary}>
                          {summary}
                        </div>
                      </td>
                      <td style={{ whiteSpace: 'nowrap' }}>
                        <span className="font-mono tabular" style={{ fontSize: 11, color: 'var(--text-tertiary)' }}>
                          {formatDateTime(item.createdAt)}
                        </span>
                      </td>
                      <td style={{ textAlign: 'right' }} onClick={(event) => event.stopPropagation()}>
                        <button
                          type="button"
                          className="btn btn-primary btn-xs"
                          aria-haspopup="dialog"
                          onClick={() => setInspectedId(item.id)}
                        >
                          <InfoIcon size={12} />
                          <span>详情</span>
                        </button>
                      </td>
                    </tr>
                  )
                })
              ) : (
                <tr>
                  <td colSpan={8} style={{ padding: 0 }}>
                    <EmptyState
                      title="暂无审计事件记录"
                      description="系统管理操作与 Agent 鉴权调用均会自动留存审计追踪链"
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
            pageSizeOptions={[15, 30, 60]}
            serverHasMore={paged.hasMore}
            serverLoading={paged.loadingMore}
            serverError={paged.loadError}
            onServerLoadMore={paged.loadMore}
            unit="条记录"
          />
        </div>
      </section>

      {/* In-Place Multi-Tab Audit Event Inspector Modal */}
      {inspectedEvent && (() => {
        const behavior = getAuditBehaviorMeta(inspectedEvent.eventType)
        const risk = getAuditRiskMeta(inspectedEvent.risk)
        const outcome = getAuditOutcomeMeta(inspectedEvent.outcome)
        return (
          <GlassDialog
            open={Boolean(inspectedEvent)}
            title={`审计事件 · ${inspectedEvent.eventType}`}
            subtitle={`操作者 ${inspectedEvent.actor} · ${formatDateTime(inspectedEvent.createdAt)}`}
            size="xl"
            fillBody
            onClose={() => setInspectedId('')}
            headerExtra={
              <>
                <StatusBadge label={behavior.category} tone={behavior.tone} />
                <StatusBadge label={risk.label} tone={risk.tone} />
                <StatusBadge label={outcome.label} tone={outcome.tone} />
                <CopyButton text={inspectedEvent.detail || inspectedEvent.id} label="复制载荷" size="sm" />
              </>
            }
            tabs={
              <div className="segmented-group" role="tablist" aria-label="审计事件详情页签">
                <button
                  type="button"
                  role="tab"
                  aria-selected={modalTab === 'event'}
                  className={`segmented-btn ${modalTab === 'event' ? 'active' : ''}`}
                  onClick={() => setModalTab('event')}
                >
                  <ShieldIcon size={12} />
                  <span>事件与载荷</span>
                </button>
                {relatedMachine && (
                  <button
                    type="button"
                    role="tab"
                    aria-selected={modalTab === 'machine'}
                    className={`segmented-btn ${modalTab === 'machine' ? 'active' : ''}`}
                    onClick={() => setModalTab('machine')}
                  >
                    <ServerIcon size={12} />
                    <span>关联机器 · {relatedMachine.name}</span>
                  </button>
                )}
                {relatedTask && (
                  <button
                    type="button"
                    role="tab"
                    aria-selected={modalTab === 'task'}
                    className={`segmented-btn ${modalTab === 'task' ? 'active' : ''}`}
                    onClick={() => setModalTab('task')}
                  >
                    <TerminalIcon size={12} />
                    <span>关联任务输出</span>
                  </button>
                )}
              </div>
            }
            footer={
              <div style={{ width: '100%', display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 10, flexWrap: 'wrap' }}>
                <span className="pane-subtitle font-mono">事件 ID: {inspectedEvent.id}</span>
                <button type="button" className="btn btn-secondary btn-sm" onClick={() => setInspectedId('')}>
                  关闭
                </button>
              </div>
            }
          >
            {modalTab === 'event' && (
              <div className="workbench-scroll">
                <div className="kv-grid">
                  <div className="kv-cell">
                    <div className="kv-label">操作者 (Actor)</div>
                    <div className="kv-value font-mono" style={{ fontSize: 12 }}>{inspectedEvent.actor}</div>
                  </div>
                  <div className="kv-cell">
                    <div className="kv-label">目标节点</div>
                    <div className="kv-value font-mono" style={{ fontSize: 12 }}>
                      {inspectedEvent.agentId ? (machineNames[inspectedEvent.agentId] ?? inspectedEvent.agentId) : '—'}
                    </div>
                  </div>
                  <div className="kv-cell">
                    <div className="kv-label">原始结果值</div>
                    <div className="kv-value font-mono" style={{ fontSize: 12 }}>{inspectedEvent.outcome || '—'}</div>
                  </div>
                  <div className="kv-cell">
                    <div className="kv-label">时间戳</div>
                    <div className="kv-value tabular font-mono" style={{ fontSize: 12 }}>{formatDateTime(inspectedEvent.createdAt)}</div>
                  </div>
                  {inspectedEvent.taskId && (
                    <div className="kv-cell" style={{ gridColumn: '1 / -1' }}>
                      <div className="kv-label" style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
                        <span>关联任务 ID</span>
                        <CopyButton text={inspectedEvent.taskId} label="复制" size="sm" />
                      </div>
                      <div className="kv-value font-mono" style={{ fontSize: 12 }}>{inspectedEvent.taskId}</div>
                    </div>
                  )}
                </div>

                <div style={{ display: 'flex', flexDirection: 'column', gap: 6, flex: 1, minHeight: 0 }}>
                  <div className="kv-label">事件载荷 (Payload)</div>
                  <pre className="code-surface" style={{ flex: 1, minHeight: 220 }}>
                    {formatPayload(inspectedEvent.detail)}
                  </pre>
                </div>
              </div>
            )}

            {modalTab === 'machine' && relatedMachine && (
              <div className="workbench-scroll">
                <div className="machine-modal-hero">
                  <div className="machine-modal-hero-meta">
                    <StatusBadge
                      label={relatedMachine.online ? '在线' : '离线'}
                      tone={relatedMachine.online ? 'online' : 'offline'}
                      pulse={relatedMachine.online}
                    />
                    <strong style={{ fontSize: 13 }}>{relatedMachine.name}</strong>
                    <span className="font-mono pane-subtitle">{relatedMachine.hostId} · {relatedMachine.version || '未知版本'}</span>
                  </div>
                  <div className="machine-modal-actions">
                    <button
                      type="button"
                      className="btn btn-primary btn-xs"
                      onClick={() => {
                        setInspectedId('')
                        setWorkbenchState({ machineId: relatedMachine.id, tab: 'files' })
                      }}
                    >
                      <FileCodeIcon size={12} />
                      <span>浏览文件</span>
                    </button>
                    <button
                      type="button"
                      className="btn btn-secondary btn-xs"
                      onClick={() => {
                        setInspectedId('')
                        setWorkbenchState({ machineId: relatedMachine.id, tab: 'tasks' })
                      }}
                    >
                      <TerminalIcon size={12} />
                      <span>下发任务</span>
                    </button>
                    <button
                      type="button"
                      className="btn btn-secondary btn-xs"
                      onClick={() => {
                        setInspectedId('')
                        setWorkbenchState({ machineId: relatedMachine.id, tab: 'runtime' })
                      }}
                    >
                      <SettingsIcon size={12} />
                      <span>运行时参数</span>
                    </button>
                  </div>
                </div>

                <div className="machine-modal-section">
                  <span className="machine-modal-section-title">关联节点摘要</span>
                  <div className="kv-grid">
                    <div className="kv-cell">
                      <div className="kv-label">Machine ID</div>
                      <div className="kv-value font-mono" style={{ fontSize: 11.5 }}>{relatedMachine.id}</div>
                    </div>
                    <div className="kv-cell">
                      <div className="kv-label">系统 / 架构</div>
                      <div className="kv-value">{relatedMachine.os ?? '—'} · {relatedMachine.arch ?? '—'}</div>
                    </div>
                    <div className="kv-cell">
                      <div className="kv-label">默认工作目录</div>
                      <div className="kv-value font-mono" style={{ fontSize: 11.5 }}>{relatedMachine.defaultCwd || '—'}</div>
                    </div>
                    <div className="kv-cell">
                      <div className="kv-label">最近心跳</div>
                      <div className="kv-value tabular">{formatDateTime(relatedMachine.lastSeen)}</div>
                    </div>
                  </div>
                  {relatedMachine.tags.length > 0 && (
                    <div style={{ display: 'flex', flexWrap: 'wrap', gap: 5, marginTop: 4 }}>
                      {relatedMachine.tags.map((tag) => (
                        <span key={tag} className="tag-badge semantic">{tag}</span>
                      ))}
                    </div>
                  )}
                  {relatedMachine.description && (
                    <p className="pane-subtitle" style={{ margin: '4px 0 0' }}>{relatedMachine.description}</p>
                  )}
                </div>
              </div>
            )}

            {modalTab === 'task' && relatedTask && (
              <TaskInspectorPanel
                key={relatedTask.id}
                task={relatedTask}
                machineName={machineNames[relatedTask.machineId] ?? relatedTask.machineId}
                token={token}
                onRefresh={onRefresh}
                showInlineTabs
                onInspectMachine={(machineId) => {
                  setInspectedId('')
                  setWorkbenchState({ machineId, tab: 'overview' })
                }}
              />
            )}
          </GlassDialog>
        )
      })()}

      {/* In-Place Machine Workbench Modal (Launched from Audit's Related Machine Tab) */}
      <MachineWorkbenchModal
        machine={workbenchMachine}
        token={token}
        tasks={taskList}
        initialTab={workbenchState?.tab ?? 'overview'}
        onClose={() => setWorkbenchState(null)}
        onMachineUpdated={onMachineUpdated}
        onRefresh={onRefresh}
      />

      {/* Liquid Glass Purge Dialog */}
      <GlassDialog
        open={purgeOpen}
        title="归档清理历史审计日志"
        subtitle="清理指定保留天数之前的历史审计记录，每次最多清理 500 条"
        busy={purging}
        onClose={() => setPurgeOpen(false)}
        footer={
          <>
            <button type="button" className="btn btn-secondary btn-sm" disabled={purging} onClick={() => setPurgeOpen(false)}>
              取消
            </button>
            <button type="submit" form="audit-purge-form" className="btn btn-danger btn-sm" disabled={purging}>
              {purging ? '清理中…' : '确认清理'}
            </button>
          </>
        }
      >
        <form id="audit-purge-form" onSubmit={confirmPurge}>
          <div className="form-group">
            <label className="form-label" htmlFor="purge-days">保留最近天数（早于此天数的记录将被清除）</label>
            <input
              id="purge-days"
              type="number"
              className="form-input"
              min={1}
              max={3650}
              value={purgeDays}
              onChange={(event) => setPurgeDays(event.target.value)}
              required
            />
          </div>
        </form>
      </GlassDialog>
    </div>
  )
}

function summarizeAuditDetail(detail?: string): string {
  if (!detail) return '—'
  const compact = detail.replace(/\s+/g, ' ').trim()
  return compact.length > 72 ? `${compact.slice(0, 72)}…` : compact
}

function formatPayload(detail?: string): string {
  if (!detail) return '(无附加详情)'
  try {
    return JSON.stringify(JSON.parse(detail), null, 2)
  } catch {
    return detail
  }
}
