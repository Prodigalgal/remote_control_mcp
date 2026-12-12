import { useEffect, useMemo, useState } from 'react'
import { ShieldIcon, TrashIcon } from '../icons/Icons'
import { CopyButton } from '../components/CopyButton'
import { StatusBadge } from '../components/StatusBadge'
import { EmptyState } from '../components/EmptyState'
import { PaginationBar } from '../components/PaginationBar'
import { GlassDialog } from '../components/GlassDialog'
import { useToast } from '../components/ToastProvider'
import { listAuditPage, purgeAudit, type AuditEvent, type Machine } from '../api'
import { usePagedTail, usePagination } from '../utils'
import {
  formatDateTime,
  getAuditBehaviorMeta,
  getAuditOutcomeMeta,
  getAuditRiskMeta,
  type AuditDomain,
} from '../lib/format'

interface AuditViewProps {
  rows: AuditEvent[] | null
  machines: Machine[]
  token: string
  onRefresh: () => void
  query: string
}

export function AuditView({ rows, machines, token, onRefresh, query }: AuditViewProps) {
  const notify = useToast()
  const paged = usePagedTail(rows, 100, (offset, limit) => listAuditPage(token, offset, limit))
  const [purging, setPurging] = useState(false)
  const [purgeOpen, setPurgeOpen] = useState(false)
  const [purgeDays, setPurgeDays] = useState('30')
  const [riskFilter, setRiskFilter] = useState<'all' | 'high' | 'medium'>('all')
  const [domainFilter, setDomainFilter] = useState<'all' | AuditDomain>('all')
  const [selectedId, setSelectedId] = useState('')

  const machineNames = useMemo(() => Object.fromEntries(machines.map((m) => [m.id, m.name])), [machines])
  const auditEvents = paged.rows ?? []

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

  useEffect(() => {
    if (!filtered.length) {
      setSelectedId('')
      return
    }
    if (!filtered.some((item) => item.id === selectedId)) {
      setSelectedId(filtered[0].id)
    }
  }, [filtered, selectedId])

  const selectedEvent = filtered.find((item) => item.id === selectedId) ?? null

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

      {/* Master-Detail Split */}
      <div className="split-grid master-right">
        {/* Left: Color-Coded Audit Stream Table */}
        <section className="glass-pane" aria-label="安全审计事件列表">
          <div className="pane-scroll">
            <table className="data-table">
              <thead>
                <tr>
                  <th>行为分类与事件</th>
                  <th>操作者</th>
                  <th>目标节点</th>
                  <th>风险</th>
                  <th>结果</th>
                  <th style={{ textAlign: 'right' }}>时间</th>
                </tr>
              </thead>
              <tbody>
                {pagination.pagedItems.length > 0 ? (
                  pagination.pagedItems.map((item) => {
                    const behavior = getAuditBehaviorMeta(item.eventType)
                    const risk = getAuditRiskMeta(item.risk)
                    const outcome = getAuditOutcomeMeta(item.outcome)
                    const isSelected = item.id === selectedEvent?.id
                    return (
                      <tr
                        key={item.id}
                        data-selected={isSelected}
                        onClick={() => setSelectedId(item.id)}
                        style={{ cursor: 'pointer' }}
                      >
                        <td>
                          <button
                            type="button"
                            className="row-select-btn"
                            aria-current={isSelected ? 'true' : undefined}
                            onClick={() => setSelectedId(item.id)}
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
                        <td style={{ textAlign: 'right', whiteSpace: 'nowrap' }}>
                          <span className="font-mono tabular" style={{ fontSize: 11 }}>{formatDateTime(item.createdAt)}</span>
                        </td>
                      </tr>
                    )
                  })
                ) : (
                  <tr>
                    <td colSpan={6} style={{ padding: 0 }}>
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

        {/* Right: Event Detail Inspector */}
        <aside className="glass-pane" aria-label="审计事件详情">
          <header className="pane-header">
            <div className="pane-title-group">
              <ShieldIcon size={15} style={{ color: 'var(--accent-primary)' }} />
              <h2 className="pane-title">事件详情检查器</h2>
            </div>
            {selectedEvent && <CopyButton text={selectedEvent.detail || selectedEvent.id} label="复制" size="sm" />}
          </header>

          {selectedEvent ? (() => {
            const behavior = getAuditBehaviorMeta(selectedEvent.eventType)
            const risk = getAuditRiskMeta(selectedEvent.risk)
            const outcome = getAuditOutcomeMeta(selectedEvent.outcome)
            return (
              <div className="pane-scroll pane-body" style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
                <div className="kv-grid">
                  <div className="kv-cell" style={{ gridColumn: '1 / -1' }}>
                    <div className="kv-label">事件行为</div>
                    <div style={{ display: 'flex', alignItems: 'center', gap: 7, marginTop: 4, flexWrap: 'wrap' }}>
                      <StatusBadge label={behavior.category} tone={behavior.tone} />
                      <span className="font-mono" style={{ color: 'var(--text-primary)', fontWeight: 600 }}>
                        {selectedEvent.eventType}
                      </span>
                    </div>
                  </div>

                  <div className="kv-cell">
                    <div className="kv-label">操作者 (Actor)</div>
                    <div className="kv-value font-mono" style={{ fontSize: 11.5 }}>{selectedEvent.actor}</div>
                  </div>
                  <div className="kv-cell">
                    <div className="kv-label">风险与结果</div>
                    <div style={{ display: 'flex', gap: 5, marginTop: 3, flexWrap: 'wrap' }}>
                      <StatusBadge label={risk.label} tone={risk.tone} />
                      <StatusBadge label={outcome.label} tone={outcome.tone} />
                    </div>
                  </div>
                  <div className="kv-cell">
                    <div className="kv-label">目标节点</div>
                    <div className="kv-value font-mono" style={{ fontSize: 11.5 }}>
                      {selectedEvent.agentId ? (machineNames[selectedEvent.agentId] ?? selectedEvent.agentId) : '—'}
                    </div>
                  </div>
                  <div className="kv-cell">
                    <div className="kv-label">原始结果值</div>
                    <div className="kv-value font-mono" style={{ fontSize: 11.5 }}>{selectedEvent.outcome || '—'}</div>
                  </div>
                  <div className="kv-cell" style={{ gridColumn: '1 / -1' }}>
                    <div className="kv-label">时间戳</div>
                    <div className="kv-value tabular font-mono" style={{ fontSize: 11.5 }}>{formatDateTime(selectedEvent.createdAt)}</div>
                  </div>
                  {selectedEvent.taskId && (
                    <div className="kv-cell" style={{ gridColumn: '1 / -1' }}>
                      <div className="kv-label">关联任务 ID</div>
                      <div className="kv-value font-mono" style={{ fontSize: 11.5 }}>{selectedEvent.taskId}</div>
                    </div>
                  )}
                </div>

                <div style={{ display: 'flex', flexDirection: 'column', gap: 6, flex: 1, minHeight: 0 }}>
                  <div className="kv-label">事件载荷 (Payload)</div>
                  <pre className="code-surface" style={{ flex: 1, minHeight: 140 }}>
                    {formatPayload(selectedEvent.detail)}
                  </pre>
                </div>
              </div>
            )
          })() : (
            <EmptyState title="未选中审计事件" description="在左侧列表中点击任意事件即可查看完整上下文与 Payload" />
          )}
        </aside>
      </div>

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

function formatPayload(detail?: string): string {
  if (!detail) return '(无附加详情)'
  try {
    return JSON.stringify(JSON.parse(detail), null, 2)
  } catch {
    return detail
  }
}
