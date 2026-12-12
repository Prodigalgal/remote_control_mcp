import { useEffect, useState } from 'react'
import { ClockIcon, FileCodeIcon, RefreshCwIcon, TrashIcon } from '../icons/Icons'
import { CopyButton } from '../components/CopyButton'
import { useToast } from '../components/ToastProvider'
import { StatusBadge } from '../components/StatusBadge'
import { EmptyState } from '../components/EmptyState'
import { PaginationBar } from '../components/PaginationBar'
import {
  deleteArtifact,
  extendArtifactRetention,
  listArtifacts,
  type ArtifactAdmin,
  type Machine,
} from '../api'
import { usePagedTail, usePagination } from '../utils'
import { formatBytes, formatDate, getArtifactTone } from '../lib/format'
import { FilesView } from './FilesView'

interface ArtifactsViewProps {
  token: string
  machines: Machine[]
  query: string
  initialMachineId?: string
}

export function ArtifactsView({ token, machines, query, initialMachineId = '' }: ArtifactsViewProps) {
  const [tab, setTab] = useState<'files' | 'artifacts'>('files')

  return (
    <div className="workspace view-enter">
      {/* Compact Sub-View Tab Bar */}
      <div className="view-toolbar glass-shell">
        <div className="segmented-group" role="tablist" aria-label="文件与工件">
          <button
            type="button"
            className={`segmented-btn ${tab === 'files' ? 'active' : ''}`}
            role="tab"
            aria-selected={tab === 'files'}
            onClick={() => setTab('files')}
          >
            机器文件
          </button>
          <button
            type="button"
            className={`segmented-btn ${tab === 'artifacts' ? 'active' : ''}`}
            role="tab"
            aria-selected={tab === 'artifacts'}
            onClick={() => setTab('artifacts')}
          >
            传输与工件
          </button>
        </div>

        <span className="pane-subtitle">
          {tab === 'files'
            ? 'Finder 模式浏览、编辑、压缩与传输宿主机文件'
            : '跨节点管理任务输出工件、传输进度与过期策略'}
        </span>
      </div>

      {tab === 'files' ? (
        <FilesView token={token} machines={machines} initialMachineId={initialMachineId} />
      ) : (
        <ArtifactRecords token={token} machines={machines} query={query} />
      )}
    </div>
  )
}

function ArtifactRecords({ token, machines, query }: { token: string; machines: Machine[]; query: string }) {
  const notify = useToast()
  const [selectedMachineId, setSelectedMachineId] = useState<string>('')
  const [statusFilter, setStatusFilter] = useState<string>('all')
  const [loading, setLoading] = useState(false)
  const [initialRows, setInitialRows] = useState<ArtifactAdmin[] | null>(null)

  const loadInitial = async (mId = selectedMachineId, announceSuccess = false) => {
    if (!token.trim()) return
    setLoading(true)
    try {
      const filters = mId ? { machineId: mId } : {}
      const res = await listArtifacts(token, filters, 0, 50)
      setInitialRows(res.items)
      if (announceSuccess) notify('工件列表已刷新', 'success')
    } catch (err) {
      notify(err instanceof Error ? err.message : '获取工件列表失败', 'error')
      setInitialRows([])
    } finally {
      setLoading(false)
    }
  }

  const paged = usePagedTail(initialRows, 50, (offset, limit) => {
    const filters = selectedMachineId ? { machineId: selectedMachineId } : {}
    return listArtifacts(token, filters, offset, limit)
  })

  useEffect(() => {
    void loadInitial(selectedMachineId)
  }, [selectedMachineId, token])

  const handleDelete = async (artifactId: string) => {
    if (!window.confirm('确定要删除此工件吗？此操作无法撤销。')) return
    try {
      await deleteArtifact(token, artifactId)
      notify('工件已删除', 'success')
      await loadInitial(selectedMachineId)
    } catch (err) {
      notify(`删除失败: ${err instanceof Error ? err.message : String(err)}`, 'error')
    }
  }

  const handleExtendRetention = async (artifactId: string) => {
    const hoursStr = window.prompt('延长保留时间（小时）：', '24')
    if (!hoursStr) return
    const seconds = parseInt(hoursStr, 10) * 3600
    if (Number.isNaN(seconds) || seconds <= 0) {
      notify('请输入大于 0 的保留小时数', 'warning')
      return
    }
    try {
      await extendArtifactRetention(token, artifactId, seconds)
      notify('保留期已延长', 'success')
      await loadInitial(selectedMachineId)
    } catch (err) {
      notify(`延长失败: ${err instanceof Error ? err.message : String(err)}`, 'error')
    }
  }

  const allItems = paged.rows ?? []
  const filtered = allItems
    .filter((item) => {
      if (statusFilter === 'all') return true
      return item.status === statusFilter || item.transferStatus === statusFilter
    })
    .filter((item) => {
      if (!query.trim()) return true
      const q = query.toLowerCase()
      return (
        item.fileName.toLowerCase().includes(q) ||
        item.artifactId.toLowerCase().includes(q) ||
        (item.mimeType && item.mimeType.toLowerCase().includes(q)) ||
        (item.machineId && item.machineId.toLowerCase().includes(q))
      )
    })

  const pagination = usePagination(filtered, { defaultPageSize: 12 })

  return (
    <section className="glass-pane" style={{ flex: 1 }} aria-label="工件与生成文件列表">
      <header className="pane-header" style={{ flexWrap: 'wrap' }}>
        <div className="pane-title-group">
          <FileCodeIcon size={15} style={{ color: 'var(--accent-primary)' }} />
          <h2 className="pane-title">归档工件与文件传输</h2>
          <span className="tag-badge tabular">{filtered.length}</span>
        </div>

        <div className="view-toolbar-group">
          <select
            className="form-select"
            aria-label="按机器筛选工件"
            style={{ width: 165, minHeight: 30, padding: '3px 26px 3px 10px', fontSize: 12 }}
            value={selectedMachineId}
            onChange={(event) => setSelectedMachineId(event.target.value)}
          >
            <option value="">全部机器节点</option>
            {machines.map((m) => (
              <option key={m.id} value={m.id}>{m.name}</option>
            ))}
          </select>

          <select
            className="form-select"
            aria-label="按状态筛选工件"
            style={{ width: 120, minHeight: 30, padding: '3px 26px 3px 10px', fontSize: 12 }}
            value={statusFilter}
            onChange={(event) => setStatusFilter(event.target.value)}
          >
            <option value="all">全部状态</option>
            <option value="ready">ready</option>
            <option value="completed">completed</option>
            <option value="transferring">transferring</option>
            <option value="failed">failed</option>
          </select>

          <button
            type="button"
            className="icon-btn"
            onClick={() => void loadInitial(selectedMachineId, true)}
            disabled={loading}
            title="刷新工件列表"
            aria-label="刷新工件列表"
          >
            <RefreshCwIcon size={14} className={loading ? 'is-spinning' : ''} />
          </button>
        </div>
      </header>

      <div className="pane-scroll">
        <table className="data-table">
          <thead>
            <tr>
              <th>工件名称</th>
              <th>工件 ID</th>
              <th>所属机器</th>
              <th>MIME 类型</th>
              <th>大小 / 进度</th>
              <th>状态</th>
              <th>过期时间</th>
              <th style={{ textAlign: 'right' }}>操作</th>
            </tr>
          </thead>
          <tbody>
            {pagination.pagedItems.length > 0 ? (
              pagination.pagedItems.map((item) => {
                const statusStr = item.transferStatus || item.status || 'unknown'
                const tone = getArtifactTone(statusStr)
                const isTransferring = statusStr === 'transferring' || statusStr === 'in_progress'
                return (
                  <tr key={item.artifactId}>
                    <td>
                      <strong style={{ color: 'var(--text-primary)', fontSize: '12.5px', display: 'block' }}>{item.fileName}</strong>
                      {item.taskId && (
                        <span className="font-mono" style={{ fontSize: '10.5px', color: 'var(--text-tertiary)' }}>
                          task: {item.taskId.slice(0, 12)}
                        </span>
                      )}
                    </td>
                    <td>
                      <div style={{ display: 'flex', alignItems: 'center', gap: 6 }}>
                        <span className="font-mono">{item.artifactId.slice(0, 12)}…</span>
                        <CopyButton text={item.artifactId} label="" size="sm" />
                      </div>
                    </td>
                    <td>
                      <span className="font-mono" style={{ fontSize: '11.5px' }}>{item.machineId || '—'}</span>
                    </td>
                    <td>
                      <span className="tag-badge">{item.mimeType || 'application/octet-stream'}</span>
                    </td>
                    <td className="tabular">
                      <div>{formatBytes(item.bytes)}</div>
                      {item.bytesTransferred > 0 && item.bytesTransferred < item.bytes && (
                        <div style={{ fontSize: '10.5px', color: 'var(--accent-primary)' }}>
                          已传 {formatBytes(item.bytesTransferred)}
                        </div>
                      )}
                    </td>
                    <td>
                      <StatusBadge label={statusStr} tone={tone} pulse={isTransferring} />
                    </td>
                    <td>
                      <div style={{ display: 'inline-flex', alignItems: 'center', gap: 4, fontSize: '11.5px', color: 'var(--text-tertiary)' }}>
                        <ClockIcon size={12} />
                        <span className="tabular">{item.expiresAt ? formatDate(item.expiresAt) : '永久保留'}</span>
                      </div>
                    </td>
                    <td style={{ textAlign: 'right' }}>
                      <div style={{ display: 'inline-flex', gap: 6 }}>
                        <button
                          type="button"
                          className="btn btn-secondary btn-xs"
                          onClick={() => void handleExtendRetention(item.artifactId)}
                        >
                          延长
                        </button>
                        <button
                          type="button"
                          className="btn btn-danger btn-xs"
                          onClick={() => void handleDelete(item.artifactId)}
                          aria-label={`删除工件 ${item.fileName}`}
                          title="立即删除"
                        >
                          <TrashIcon size={12} />
                        </button>
                      </div>
                    </td>
                  </tr>
                )
              })
            ) : (
              <tr>
                <td colSpan={8} style={{ padding: 0 }}>
                  <EmptyState
                    title="暂无工件文件"
                    description={selectedMachineId ? '所选机器当前无工件记录，可切换为「全部机器节点」查看' : '下发产生输出文件的任务后，相关工件将在此安全归档'}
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
          unit="个工件"
        />
      </div>
    </section>
  )
}
