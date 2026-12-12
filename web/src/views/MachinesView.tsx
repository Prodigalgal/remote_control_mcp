import { useEffect, useMemo, useState } from 'react'
import { FileCodeIcon, PlusIcon, ServerIcon, SettingsIcon, TerminalIcon } from '../icons/Icons'
import { StatusBadge } from '../components/StatusBadge'
import { CopyButton } from '../components/CopyButton'
import { EmptyState } from '../components/EmptyState'
import { PaginationBar } from '../components/PaginationBar'
import { useToast } from '../components/ToastProvider'
import type { PageId } from '../components/Sidebar'
import { listMachinesPage, updateMachineMetadata, type Machine } from '../api'
import { matchesMachine, usePagedTail, usePagination } from '../utils'
import { formatBytes, formatDateTime } from '../lib/format'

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

interface MachinesViewProps {
  rows: Machine[] | null
  token: string
  onEnroll: () => void
  onNavigate: (page: PageId, machineId?: string) => void
  onMachineUpdated?: (machine: Machine) => void
  query: string
}

export function MachinesView({ rows, token, onEnroll, onNavigate, onMachineUpdated, query }: MachinesViewProps) {
  const notify = useToast()
  const [filter, setFilter] = useState<'all' | 'online' | 'offline'>('all')
  const [selectedId, setSelectedId] = useState('')
  const [tagsDraft, setTagsDraft] = useState('')
  const [descriptionDraft, setDescriptionDraft] = useState('')
  const [savingMetadata, setSavingMetadata] = useState(false)
  const [localOverrides, setLocalOverrides] = useState<Record<string, Machine>>({})
  const paged = usePagedTail(rows, 200, (offset, limit) => listMachinesPage(token, offset, limit))
  const sourceRows = useMemo(
    () => (paged.rows ?? []).map((machine) => localOverrides[machine.id] ?? machine),
    [paged.rows, localOverrides],
  )

  const filteredRows = sourceRows
    .filter((machine) => {
      if (filter === 'all') return true
      return filter === 'online' ? machine.online : !machine.online
    })
    .filter((machine) => matchesMachine(machine, query))

  const pagination = usePagination(filteredRows, { defaultPageSize: 12 })

  useEffect(() => {
    if (!filteredRows.length) {
      setSelectedId('')
      return
    }
    if (!filteredRows.some((item) => item.id === selectedId)) {
      setSelectedId(filteredRows[0].id)
    }
  }, [filteredRows, selectedId])

  const selectedMachine = filteredRows.find((item) => item.id === selectedId) ?? null
  const totalCount = sourceRows.length
  const onlineCount = sourceRows.filter((m) => m.online).length
  const offlineCount = totalCount - onlineCount

  useEffect(() => {
    if (!selectedMachine) {
      setTagsDraft('')
      setDescriptionDraft('')
      return
    }
    setTagsDraft((selectedMachine.tags ?? []).join(', '))
    setDescriptionDraft(selectedMachine.description ?? '')
  }, [selectedMachine?.id, selectedMachine?.tags?.join('|'), selectedMachine?.description])

  const parsedTags = useMemo(() => parseTagsInput(tagsDraft), [tagsDraft])
  const trimmedDescription = descriptionDraft.trim()
  const metadataDirty = Boolean(
    selectedMachine
    && (parsedTags.join('\u0000') !== (selectedMachine.tags ?? []).join('\u0000')
      || trimmedDescription !== (selectedMachine.description ?? '').trim()),
  )
  const metadataInvalid = parsedTags.length > 12
    || parsedTags.some((tag) => tag.length > 32)
    || trimmedDescription.length > 512

  const togglePresetTag = (preset: string) => {
    const exists = parsedTags.some((tag) => tag.toLocaleLowerCase() === preset.toLocaleLowerCase())
    const next = exists
      ? parsedTags.filter((tag) => tag.toLocaleLowerCase() !== preset.toLocaleLowerCase())
      : [...parsedTags, preset]
    setTagsDraft(next.join(', '))
  }

  const handleSaveMetadata = async () => {
    if (!selectedMachine || savingMetadata || metadataInvalid) return
    setSavingMetadata(true)
    try {
      const updated = await updateMachineMetadata(token, selectedMachine.id, {
        tags: parsedTags,
        description: trimmedDescription,
      })
      setLocalOverrides((prev) => ({ ...prev, [updated.id]: updated }))
      onMachineUpdated?.(updated)
      notify(`已保存「${updated.name}」的 AI 语义名片`, 'success')
    } catch (error) {
      notify(error instanceof Error ? error.message : '保存机器标签与备注失败', 'error')
    } finally {
      setSavingMetadata(false)
    }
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
          <span className="pane-subtitle">点击任意节点在右侧查看运行时配额与快捷操作</span>
        </div>

        <button type="button" className="btn btn-primary btn-sm" onClick={onEnroll}>
          <PlusIcon size={14} />
          <span>接入新机器</span>
        </button>
      </div>

      {/* Master-Detail Single-Viewport Split */}
      <div className="split-grid master-right">
        {/* Left: Fleet Data Table */}
        <section className="glass-pane" aria-label="已注册机器列表">
          <div className="pane-scroll">
            <table className="data-table">
              <thead>
                <tr>
                  <th>Agent 标识与版本</th>
                  <th>Host ID</th>
                  <th>支持能力</th>
                  <th>平台</th>
                  <th>状态</th>
                  <th style={{ textAlign: 'right' }}>ID</th>
                </tr>
              </thead>
              <tbody>
                {pagination.pagedItems.length > 0 ? (
                  pagination.pagedItems.map((machine) => {
                    const isSelected = machine.id === selectedMachine?.id
                    return (
                      <tr
                        key={machine.id}
                        data-selected={isSelected}
                        onClick={() => setSelectedId(machine.id)}
                        style={{ cursor: 'pointer' }}
                      >
                        <td>
                          <button
                            type="button"
                            className="row-select-btn"
                            aria-current={isSelected ? 'true' : undefined}
                            onClick={() => setSelectedId(machine.id)}
                          >
                            <div title={machine.description || undefined}>
                              <strong style={{ color: 'var(--text-primary)', fontSize: '12.5px', display: 'block' }}>
                                {machine.name}
                              </strong>
                              <span className="font-mono" style={{ fontSize: '10.5px', color: 'var(--text-tertiary)' }}>
                                {machine.version || '—'}
                              </span>
                              {machine.tags.length > 0 && (
                                <div className="machine-tag-row">
                                  {machine.tags.slice(0, 3).map((tag) => (
                                    <span key={tag} className="tag-badge semantic">{tag}</span>
                                  ))}
                                  {machine.tags.length > 3 && (
                                    <span className="tag-badge">+{machine.tags.length - 3}</span>
                                  )}
                                </div>
                              )}
                            </div>
                          </button>
                        </td>
                        <td>
                          <span className="font-mono">{machine.hostId}</span>
                        </td>
                        <td>
                          <div style={{ display: 'flex', flexWrap: 'wrap', gap: 4 }}>
                            {machine.capabilities.map((cap) => (
                              <span key={cap} className="tag-badge">{cap}</span>
                            ))}
                          </div>
                        </td>
                        <td>
                          <span style={{ fontSize: '12px', whiteSpace: 'nowrap' }}>
                            {machine.os ?? 'unknown'} · {machine.arch ?? 'unknown'}
                          </span>
                        </td>
                        <td>
                          <StatusBadge
                            label={machine.online ? '在线' : '离线'}
                            tone={machine.online ? 'online' : 'offline'}
                            pulse={machine.online}
                          />
                        </td>
                        <td style={{ textAlign: 'right' }} onClick={(event) => event.stopPropagation()}>
                          <CopyButton text={machine.id} label="ID" size="sm" />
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

        {/* Right: Live Machine Inspector */}
        <aside className="glass-pane" aria-label="机器节点详情">
          <header className="pane-header">
            <div className="pane-title-group">
              <ServerIcon size={15} style={{ color: 'var(--accent-primary)' }} />
              <h2 className="pane-title">{selectedMachine ? selectedMachine.name : '节点检查器'}</h2>
            </div>
            {selectedMachine && (
              <StatusBadge
                label={selectedMachine.online ? '在线' : '离线'}
                tone={selectedMachine.online ? 'online' : 'offline'}
                pulse={selectedMachine.online}
              />
            )}
          </header>

          {selectedMachine ? (
            <div className="pane-scroll pane-body" style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
              {/* Quick Actions */}
              <div style={{ display: 'flex', gap: 6, flexWrap: 'wrap' }}>
                <button
                  type="button"
                  className="btn btn-primary btn-xs"
                  onClick={() => onNavigate('artifacts', selectedMachine.id)}
                >
                  <FileCodeIcon size={12} />
                  <span>浏览文件</span>
                </button>
                <button
                  type="button"
                  className="btn btn-secondary btn-xs"
                  onClick={() => onNavigate('tasks', selectedMachine.id)}
                >
                  <TerminalIcon size={12} />
                  <span>下发任务</span>
                </button>
                <button
                  type="button"
                  className="btn btn-secondary btn-xs"
                  onClick={() => onNavigate('settings', selectedMachine.id)}
                >
                  <SettingsIcon size={12} />
                  <span>运行时参数</span>
                </button>
              </div>

              {/* AI Semantic Card (Tags & Purpose Notes) */}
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

                <div className="form-field" style={{ gap: 4 }}>
                  <label htmlFor="machine-tags-input" className="kv-label">语义标签（逗号或空格分隔）</label>
                  <input
                    id="machine-tags-input"
                    aria-label="机器语义标签"
                    className="form-input"
                    style={{ fontSize: '12px', padding: '6px 10px', minHeight: 32 }}
                    placeholder="如：个人电脑, 主力开发机, GPU"
                    value={tagsDraft}
                    onChange={(event) => setTagsDraft(event.target.value)}
                  />
                </div>

                <div className="form-field" style={{ gap: 4 }}>
                  <label htmlFor="machine-desc-input" className="kv-label">用途备注（帮助 AI 自动识别目标机与常用路径）</label>
                  <textarea
                    id="machine-desc-input"
                    aria-label="机器用途备注"
                    className="form-textarea"
                    rows={2}
                    style={{ fontSize: '12px', padding: '6px 10px', resize: 'vertical', minHeight: 52 }}
                    placeholder="例：主力 Windows 开发机，桌面存放常用报表，装有 Java 25 与 Docker"
                    value={descriptionDraft}
                    onChange={(event) => setDescriptionDraft(event.target.value)}
                  />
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

              {/* Identity */}
              <div className="kv-grid">
                <div className="kv-cell" style={{ gridColumn: '1 / -1' }}>
                  <div className="kv-label" style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
                    <span>Machine ID</span>
                    <CopyButton text={selectedMachine.id} label="复制" size="sm" />
                  </div>
                  <div className="kv-value font-mono" style={{ fontSize: '11.5px', marginTop: 4 }}>
                    {selectedMachine.id}
                  </div>
                </div>

                <div className="kv-cell">
                  <div className="kv-label">Host ID</div>
                  <div className="kv-value font-mono" style={{ fontSize: '11.5px' }}>{selectedMachine.hostId}</div>
                </div>
                <div className="kv-cell">
                  <div className="kv-label">Agent 版本</div>
                  <div className="kv-value font-mono">{selectedMachine.version || '—'}</div>
                </div>
                <div className="kv-cell">
                  <div className="kv-label">系统 / 架构</div>
                  <div className="kv-value">{selectedMachine.os ?? '—'} · {selectedMachine.arch ?? '—'}</div>
                </div>
                <div className="kv-cell">
                  <div className="kv-label">最近心跳</div>
                  <div className="kv-value tabular" style={{ fontSize: '11.5px' }}>{formatDateTime(selectedMachine.lastSeen)}</div>
                </div>
                {selectedMachine.defaultCwd && (
                  <div className="kv-cell" style={{ gridColumn: '1 / -1' }}>
                    <div className="kv-label">默认工作目录</div>
                    <div className="kv-value font-mono" style={{ fontSize: '11.5px' }}>{selectedMachine.defaultCwd}</div>
                  </div>
                )}
              </div>

              {/* Capabilities */}
              <div>
                <div className="kv-label" style={{ marginBottom: 6 }}>已启用能力</div>
                <div style={{ display: 'flex', flexWrap: 'wrap', gap: 5 }}>
                  {selectedMachine.capabilities.length > 0 ? (
                    selectedMachine.capabilities.map((cap) => (
                      <span key={cap} className="tag-badge accent">{cap}</span>
                    ))
                  ) : (
                    <span className="pane-subtitle">暂无声明能力</span>
                  )}
                </div>
              </div>

              {/* Runtime Limits */}
              {selectedMachine.runtime && (
                <div>
                  <div className="kv-label" style={{ marginBottom: 6 }}>运行时资源与隔离配额</div>
                  <div className="kv-grid">
                    <div className="kv-cell">
                      <div className="kv-label">配置代际</div>
                      <div className="kv-value font-mono">g{selectedMachine.runtime.configGeneration}</div>
                    </div>
                    <div className="kv-cell">
                      <div className="kv-label">最大并发</div>
                      <div className="kv-value tabular">{selectedMachine.runtime.maxConcurrency}</div>
                    </div>
                    <div className="kv-cell">
                      <div className="kv-label">子进程预算</div>
                      <div className="kv-value tabular">
                        单任务 {selectedMachine.runtime.maxChildProcesses} / 总计 {selectedMachine.runtime.maxTotalChildProcesses}
                      </div>
                    </div>
                    <div className="kv-cell">
                      <div className="kv-label">输出上限</div>
                      <div className="kv-value tabular">{formatBytes(selectedMachine.runtime.maxOutputBytes)}</div>
                    </div>
                    <div className="kv-cell">
                      <div className="kv-label">资源隔离</div>
                      <div className="kv-value font-mono" style={{ fontSize: '11.5px' }}>{selectedMachine.runtime.resourceEnforcement}</div>
                    </div>
                    <div className="kv-cell">
                      <div className="kv-label">桌面 / 浏览器会话</div>
                      <div className="kv-value" style={{ fontSize: '11.5px' }}>
                        {selectedMachine.runtime.desktopSessionAvailable ? '桌面就绪' : '桌面关闭'} · {selectedMachine.runtime.browserSessionAvailable ? '浏览器就绪' : '浏览器关闭'}
                      </div>
                    </div>
                  </div>
                </div>
              )}
            </div>
          ) : (
            <EmptyState title="未选中机器" description="在左侧列表中选择一台机器查看详细运行状态" />
          )}
        </aside>
      </div>
    </div>
  )
}
