import { useEffect, useMemo, useState } from 'react'
import { FileCodeIcon, InfoIcon, PlusIcon, SettingsIcon, TerminalIcon } from '../icons/Icons'
import { StatusBadge } from '../components/StatusBadge'
import { CopyButton } from '../components/CopyButton'
import { EmptyState } from '../components/EmptyState'
import { PaginationBar } from '../components/PaginationBar'
import { TelemetryInline } from '../components/TelemetryMeters'
import { MachineWorkbenchModal, type MachineWorkbenchTab } from '../components/MachineWorkbenchModal'
import { listMachinesPage, type Machine, type Task } from '../api'
import { matchesMachine, usePagedTail, usePagination } from '../utils'
import { formatDateTime } from '../lib/format'

interface MachinesViewProps {
  rows: Machine[] | null
  tasks?: Task[] | null
  token: string
  onEnroll: () => void
  onRefresh?: () => void
  onMachineUpdated?: (machine: Machine) => void
  initialInspectMachineId?: string
  onConsumeInitialInspect?: () => void
  query: string
}

export function MachinesView({
  rows,
  tasks = [],
  token,
  onEnroll,
  onRefresh,
  onMachineUpdated,
  initialInspectMachineId = '',
  onConsumeInitialInspect,
  query,
}: MachinesViewProps) {
  const [filter, setFilter] = useState<'all' | 'online' | 'offline'>('all')
  const [inspected, setInspected] = useState<{ machineId: string; tab: MachineWorkbenchTab } | null>(null)
  const [localOverrides, setLocalOverrides] = useState<Record<string, Machine>>({})
  const paged = usePagedTail(rows, 200, (offset, limit) => listMachinesPage(token, offset, limit))
  const sourceRows = useMemo(
    () => (paged.rows ?? []).map((machine) => localOverrides[machine.id] ?? machine),
    [paged.rows, localOverrides],
  )

  useEffect(() => {
    if (!initialInspectMachineId) return
    if (sourceRows.some((item) => item.id === initialInspectMachineId)) {
      setInspected({ machineId: initialInspectMachineId, tab: 'overview' })
      onConsumeInitialInspect?.()
    }
  }, [initialInspectMachineId, sourceRows, onConsumeInitialInspect])

  const filteredRows = sourceRows
    .filter((machine) => {
      if (filter === 'all') return true
      return filter === 'online' ? machine.online : !machine.online
    })
    .filter((machine) => matchesMachine(machine, query))

  const pagination = usePagination(filteredRows, { defaultPageSize: 12 })

  const inspectedMachine = useMemo(
    () => (inspected ? sourceRows.find((item) => item.id === inspected.machineId) ?? null : null),
    [inspected, sourceRows],
  )
  const totalCount = sourceRows.length
  const onlineCount = sourceRows.filter((m) => m.online).length
  const offlineCount = totalCount - onlineCount

  const openWorkbench = (machineId: string, tab: MachineWorkbenchTab = 'overview') => {
    setInspected({ machineId, tab })
  }

  return (
    <div className="workspace view-enter">
      {/* Compact Filter & Action Strip */}
      <div className="view-toolbar glass-shell">
        <div className="view-toolbar-group">
          <div className="segmented-group" role="tablist" aria-label="机器状态筛选">
            <button
              type="button"
              role="tab"
              aria-selected={filter === 'all'}
              className={`segmented-btn ${filter === 'all' ? 'active' : ''}`}
              onClick={() => setFilter('all')}
            >
              <span>全部</span>
              <b>{totalCount}</b>
            </button>
            <button
              type="button"
              role="tab"
              aria-selected={filter === 'online'}
              className={`segmented-btn ${filter === 'online' ? 'active' : ''}`}
              onClick={() => setFilter('online')}
            >
              <span>在线</span>
              <b style={{ color: 'var(--accent-emerald)' }}>{onlineCount}</b>
            </button>
            <button
              type="button"
              role="tab"
              aria-selected={filter === 'offline'}
              className={`segmented-btn ${filter === 'offline' ? 'active' : ''}`}
              onClick={() => setFilter('offline')}
            >
              <span>离线</span>
              <b style={{ color: 'var(--accent-rose)' }}>{offlineCount}</b>
            </button>
          </div>
          <span className="pane-subtitle">点击任意机器或快捷入口，直接在气泡工作台内切换概览、文件、任务与运行时参数</span>
        </div>

        <button type="button" className="btn btn-primary btn-sm" onClick={onEnroll}>
          <PlusIcon size={14} />
          <span>接入新机器</span>
        </button>
      </div>

      {/* Full-Width Single-Viewport Fleet Table */}
      <section className="glass-pane" aria-label="已注册机器列表" style={{ flex: 1, minHeight: 0 }}>
        <div className="pane-scroll">
          <table className="data-table">
            <thead>
              <tr>
                <th>机器名称与语义名片</th>
                <th>主机与平台</th>
                <th>支持能力</th>
                <th>资源水位</th>
                <th>状态与心跳</th>
                <th style={{ textAlign: 'right' }}>操作</th>
              </tr>
            </thead>
            <tbody>
              {pagination.pagedItems.length > 0 ? (
                pagination.pagedItems.map((machine) => {
                  const isOpen = machine.id === inspectedMachine?.id
                  return (
                    <tr
                      key={machine.id}
                      data-selected={isOpen}
                      onClick={() => openWorkbench(machine.id, 'overview')}
                      style={{ cursor: 'pointer' }}
                    >
                      <td>
                        <button
                          type="button"
                          className="row-select-btn"
                          aria-label={`查看 ${machine.name} 机器详情`}
                          aria-haspopup="dialog"
                          onClick={(event) => {
                            event.stopPropagation()
                            openWorkbench(machine.id, 'overview')
                          }}
                        >
                          <div title={machine.description || undefined}>
                            <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap' }}>
                              <strong style={{ color: 'var(--text-primary)', fontSize: '12.5px' }}>
                                {machine.name}
                              </strong>
                              <span className="font-mono" style={{ fontSize: '10.5px', color: 'var(--text-tertiary)' }}>
                                {machine.version || '—'}
                              </span>
                            </div>
                            {machine.tags.length > 0 && (
                              <div className="machine-tag-row">
                                {machine.tags.slice(0, 4).map((tag) => (
                                  <span key={tag} className="tag-badge semantic">{tag}</span>
                                ))}
                                {machine.tags.length > 4 && (
                                  <span className="tag-badge">+{machine.tags.length - 4}</span>
                                )}
                              </div>
                            )}
                            {machine.description && (
                              <div className="machine-desc-preview">{machine.description}</div>
                            )}
                          </div>
                        </button>
                      </td>
                      <td>
                        <div style={{ display: 'flex', flexDirection: 'column', gap: 2 }}>
                          <span className="font-mono" style={{ fontSize: '12px', color: 'var(--text-primary)' }}>
                            {machine.hostId}
                          </span>
                          <span style={{ fontSize: '11px', color: 'var(--text-tertiary)', whiteSpace: 'nowrap' }}>
                            {machine.os ?? 'unknown'} · {machine.arch ?? 'unknown'}
                            {machine.defaultCwd ? ` · ${machine.defaultCwd}` : ''}
                          </span>
                        </div>
                      </td>
                      <td>
                        <div style={{ display: 'flex', flexWrap: 'wrap', gap: 4 }}>
                          {machine.capabilities.length > 0 ? (
                            machine.capabilities.map((cap) => (
                              <span key={cap} className="tag-badge">{cap}</span>
                            ))
                          ) : (
                            <span className="pane-subtitle">—</span>
                          )}
                        </div>
                      </td>
                      <td>
                        <TelemetryInline
                          telemetry={machine.telemetry}
                          online={machine.online}
                          telemetryEnabled={machine.telemetryEnabled}
                        />
                      </td>
                      <td>
                        <div style={{ display: 'flex', flexDirection: 'column', alignItems: 'flex-start', gap: 3 }}>
                          <StatusBadge
                            label={machine.online ? '在线' : '离线'}
                            tone={machine.online ? 'online' : 'offline'}
                            pulse={machine.online}
                          />
                          <span className="tabular" style={{ fontSize: '10.5px', color: 'var(--text-tertiary)', whiteSpace: 'nowrap' }}>
                            {formatDateTime(machine.lastSeen)}
                          </span>
                        </div>
                      </td>
                      <td style={{ textAlign: 'right' }} onClick={(event) => event.stopPropagation()}>
                        <div className="machine-row-actions">
                          <button
                            type="button"
                            className="btn btn-primary btn-xs"
                            aria-haspopup="dialog"
                            onClick={() => openWorkbench(machine.id, 'overview')}
                          >
                            <InfoIcon size={12} />
                            <span>详情</span>
                          </button>
                          <button
                            type="button"
                            className="btn btn-secondary btn-xs"
                            aria-haspopup="dialog"
                            title="在弹窗内浏览该机器文件"
                            onClick={() => openWorkbench(machine.id, 'files')}
                          >
                            <FileCodeIcon size={12} />
                            <span>文件</span>
                          </button>
                          <button
                            type="button"
                            className="btn btn-secondary btn-xs"
                            aria-haspopup="dialog"
                            title="在弹窗内向该机器下发任务"
                            onClick={() => openWorkbench(machine.id, 'tasks')}
                          >
                            <TerminalIcon size={12} />
                            <span>任务</span>
                          </button>
                          <button
                            type="button"
                            className="btn btn-secondary btn-xs"
                            aria-haspopup="dialog"
                            title="在弹窗内调整该机器运行时参数"
                            onClick={() => openWorkbench(machine.id, 'runtime')}
                          >
                            <SettingsIcon size={12} />
                            <span>参数</span>
                          </button>
                          <CopyButton text={machine.id} label="ID" size="sm" />
                        </div>
                      </td>
                    </tr>
                  )
                })
              ) : (
                <tr>
                  <td colSpan={6} style={{ padding: 0 }}>
                    <EmptyState
                      title="暂无符合条件的机器节点"
                      description="切换筛选状态或前往「添加机器」生成一键安装脚本"
                      action={{ label: '快速接入节点', onClick: onEnroll }}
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
            unit="台"
          />
        </div>
      </section>

      {/* Unified 4-Tab Liquid Glass Machine Workbench Modal */}
      <MachineWorkbenchModal
        machine={inspectedMachine}
        token={token}
        tasks={tasks}
        initialTab={inspected?.tab ?? 'overview'}
        onClose={() => setInspected(null)}
        onMachineUpdated={(updated) => {
          setLocalOverrides((prev) => ({ ...prev, [updated.id]: updated }))
          onMachineUpdated?.(updated)
        }}
        onRefresh={onRefresh}
      />
    </div>
  )
}
