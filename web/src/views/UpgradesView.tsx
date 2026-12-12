import { useEffect, useState } from 'react'
import { PlayIcon, PlusIcon, RefreshCwIcon, RocketIcon, XIcon } from '../icons/Icons'
import { StatusBadge } from '../components/StatusBadge'
import { EmptyState } from '../components/EmptyState'
import { PaginationBar } from '../components/PaginationBar'
import { GlassDialog } from '../components/GlassDialog'
import { useToast } from '../components/ToastProvider'
import {
  controlUpgrade,
  createUpgrade,
  listReleaseComponents,
  listUpgradesPage,
  retryUpgradeTarget,
  type Machine,
  type ReleaseCatalog,
  type UpgradeCampaign,
  type UpgradeComponentCatalog,
} from '../api'
import { usePagedTail, usePagination } from '../utils'
import {
  formatDateTime,
  formatTime,
  getComponentLabel,
  getUpgradeStatusLabel,
  getUpgradeTone,
} from '../lib/format'

interface UpgradesViewProps {
  token: string
  rows: UpgradeCampaign[] | null
  releases: ReleaseCatalog | null
  machines: Machine[]
  onRefresh: () => void
  onRefreshReleases: () => void
  query: string
}

export function UpgradesView({
  token,
  rows,
  releases,
  machines,
  onRefresh,
  onRefreshReleases,
  query,
}: UpgradesViewProps) {
  const notify = useToast()
  const [composerOpen, setComposerOpen] = useState(false)
  const [statusFilter, setStatusFilter] = useState<'all' | 'active' | 'completed' | 'failed'>('all')
  const [selectedId, setSelectedId] = useState('')

  const [version, setVersion] = useState('')
  const [canary, setCanary] = useState('1')
  const [batch, setBatch] = useState('3')
  const [componentMode, setComponentMode] = useState<'all' | 'command' | 'selected'>('all')
  const [componentCatalog, setComponentCatalog] = useState<UpgradeComponentCatalog | null>(null)
  const [selectedComponents, setSelectedComponents] = useState<Record<string, boolean>>({})
  const [componentLoading, setComponentLoading] = useState(false)
  const [submitting, setSubmitting] = useState(false)
  const [manualOpen, setManualOpen] = useState(false)

  const paged = usePagedTail(rows, 50, (offset, limit) => listUpgradesPage(token, offset, limit))
  const campaigns = paged.rows ?? []
  const names = Object.fromEntries(machines.map((machine) => [machine.id, machine.name]))

  useEffect(() => {
    if (version || !releases?.items.length) return
    const preferred =
      releases.items.find((release) => !release.prerelease && release.assets.some((asset) => asset.available && asset.checksumAvailable)) ??
      releases.items.find((release) => release.assets.some((asset) => asset.available && asset.checksumAvailable)) ??
      releases.items[0]
    if (preferred) setVersion(preferred.version)
  }, [releases, version])

  useEffect(() => {
    if (!token || !version.trim() || componentMode === 'all') {
      setComponentCatalog(null)
      return
    }
    setComponentLoading(true)
    void listReleaseComponents(token, version.trim())
      .then((catalog) => {
        setComponentCatalog(catalog)
        const defaults: Record<string, boolean> = {}
        Object.values(catalog.components).flat().forEach((item) => {
          defaults[item.component] = true
        })
        setSelectedComponents(defaults)
      })
      .catch(() => setComponentCatalog(null))
      .finally(() => setComponentLoading(false))
  }, [token, version, componentMode])

  const filteredCampaigns = campaigns
    .filter((c) => {
      if (statusFilter === 'all') return true
      if (statusFilter === 'active') return ['running', 'paused'].includes(c.status)
      if (statusFilter === 'completed') return c.status === 'completed'
      return c.status === 'failed' || c.status === 'canceled'
    })
    .filter((c) => {
      if (!query.trim()) return true
      const q = query.toLowerCase()
      return c.id.toLowerCase().includes(q) || c.version.toLowerCase().includes(q)
    })

  const pagination = usePagination(filteredCampaigns, { defaultPageSize: 10 })

  useEffect(() => {
    if (!filteredCampaigns.length) {
      setSelectedId('')
      return
    }
    if (!filteredCampaigns.some((c) => c.id === selectedId)) {
      setSelectedId(filteredCampaigns[0].id)
    }
  }, [filteredCampaigns, selectedId])

  const selectedCampaign = filteredCampaigns.find((c) => c.id === selectedId) ?? null

  const submit = async (event: React.FormEvent) => {
    event.preventDefault()
    if (!token.trim()) {
      notify('未配置 Admin Token，无法启动升级', 'warning')
      return
    }
    if (!version.trim()) {
      notify('请选择或指定目标升级版本', 'warning')
      return
    }
    setSubmitting(true)
    try {
      const payload: Record<string, unknown> = {
        version: version.trim(),
        canary_count: Number(canary) || 1,
        batch_size: Number(batch) || 1,
      }
      if (componentMode !== 'all') {
        const componentPlans: Record<string, unknown[]> = {}
        const knownPlatforms = componentCatalog
          ? Object.keys(componentCatalog.components)
          : Array.from(new Set(machines.filter((m) => m.os && m.arch).map((m) => `${m.os}/${m.arch}`)))

        if (componentMode === 'command') {
          knownPlatforms.forEach((platform) => {
            componentPlans[platform] = []
          })
          payload.component_plans = componentPlans
        } else if (componentCatalog) {
          Object.entries(componentCatalog.components).forEach(([platform, plans]) => {
            componentPlans[platform] = plans.filter((plan) => selectedComponents[plan.component])
          })
          payload.component_plans = componentPlans
        }
      }
      const created = await createUpgrade(token, payload)
      notify('升级活动已创建并下发，Agent 将在下一次心跳中领取任务。', 'success')
      setSelectedId(created.id)
      setComposerOpen(false)
      onRefresh()
    } catch (err) {
      notify(err instanceof Error ? err.message : '创建升级失败', 'error')
    } finally {
      setSubmitting(false)
    }
  }

  const action = async (upgradeId: string, value: 'resume' | 'cancel') => {
    if (!window.confirm(`确认执行 [${value === 'resume' ? '恢复' : '取消'}] 操作吗？`)) return
    try {
      await controlUpgrade(token, upgradeId, value)
      notify(value === 'resume' ? '升级活动已恢复' : '升级活动已取消', 'success')
      onRefresh()
    } catch (err) {
      notify(`控制操作失败: ${err instanceof Error ? err.message : String(err)}`, 'error')
    }
  }

  const retryTarget = async (campaign: UpgradeCampaign, machineId: string) => {
    if (!window.confirm('确认只重新排队该失败 Agent？已成功的目标不会重复升级。')) return
    try {
      await retryUpgradeTarget(token, campaign.id, machineId)
      notify(`已重新排队 ${names[machineId] ?? machineId}`, 'success')
      onRefresh()
    } catch (err) {
      notify(`重试失败: ${err instanceof Error ? err.message : String(err)}`, 'error')
    }
  }

  return (
    <div className="workspace view-enter">
      {/* Compact Top Control Bar */}
      <div className="view-toolbar glass-shell">
        <div className="view-toolbar-group">
          <div className="segmented-group" role="tablist" aria-label="升级活动状态筛选">
            <button
              type="button"
              role="tab"
              aria-selected={statusFilter === 'all'}
              className={`segmented-btn ${statusFilter === 'all' ? 'active' : ''}`}
              onClick={() => setStatusFilter('all')}
            >
              <span>全部</span>
              <b>{campaigns.length}</b>
            </button>
            <button
              type="button"
              role="tab"
              aria-selected={statusFilter === 'active'}
              className={`segmented-btn ${statusFilter === 'active' ? 'active' : ''}`}
              onClick={() => setStatusFilter('active')}
            >
              <span>进行中</span>
              <b>{campaigns.filter((c) => ['running', 'paused'].includes(c.status)).length}</b>
            </button>
            <button
              type="button"
              role="tab"
              aria-selected={statusFilter === 'completed'}
              className={`segmented-btn ${statusFilter === 'completed' ? 'active' : ''}`}
              onClick={() => setStatusFilter('completed')}
            >
              <span>已完成</span>
              <b>{campaigns.filter((c) => c.status === 'completed').length}</b>
            </button>
            <button
              type="button"
              role="tab"
              aria-selected={statusFilter === 'failed'}
              className={`segmented-btn ${statusFilter === 'failed' ? 'active' : ''}`}
              onClick={() => setStatusFilter('failed')}
            >
              <span>异常</span>
              <b>{campaigns.filter((c) => c.status === 'failed' || c.status === 'canceled').length}</b>
            </button>
          </div>
          <span className="pane-subtitle">GitHub 发布后自动灰度推进，离线节点上线补更</span>
        </div>

        <div className="view-toolbar-group">
          <button
            type="button"
            className="btn btn-secondary btn-sm"
            onClick={onRefreshReleases}
            disabled={!token}
          >
            <RefreshCwIcon size={13} />
            <span>刷新版本目录</span>
          </button>
          <button
            type="button"
            className="btn btn-primary btn-sm"
            onClick={() => setComposerOpen(true)}
            disabled={!token}
          >
            <PlusIcon size={14} />
            <span>手动发起升级</span>
          </button>
        </div>
      </div>

      {/* Master-Detail Split */}
      <div className="split-grid master-left">
        {/* Left: Campaigns Feed */}
        <section className="glass-pane" aria-label="升级活动列表">
          <header className="pane-header">
            <div className="pane-title-group">
              <RocketIcon size={15} style={{ color: 'var(--accent-purple)' }} />
              <h2 className="pane-title">升级活动</h2>
              <span className="tag-badge tabular">{filteredCampaigns.length}</span>
            </div>
          </header>

          <div className="pane-scroll">
            {pagination.pagedItems.length > 0 ? (
              <div className="feed-list">
                {pagination.pagedItems.map((campaign) => {
                  const isActive = campaign.id === selectedCampaign?.id
                  const done = campaign.targets.filter((t) => t.status === 'completed').length
                  const deferred = campaign.summary?.deferred ?? campaign.targets.filter((t) => t.status === 'deferred').length
                  const eligible = campaign.summary?.eligible ?? campaign.targets.length - deferred
                  const percent = eligible ? Math.round((done * 100) / eligible) : 0
                  return (
                    <button
                      key={campaign.id}
                      type="button"
                      className={`feed-item ${isActive ? 'active' : ''}`}
                      aria-current={isActive ? 'true' : undefined}
                      onClick={() => setSelectedId(campaign.id)}
                    >
                      <div className="feed-item-top">
                        <span className="feed-item-title">→ {campaign.version}</span>
                        <StatusBadge
                          label={campaign.status === 'completed' && deferred > 0 ? '待补更' : getUpgradeStatusLabel(campaign.status)}
                          tone={getUpgradeTone(campaign.status)}
                          pulse={campaign.status === 'running'}
                        />
                      </div>
                      <div className="progress-rail" style={{ height: 4 }}>
                        <div className="progress-fill" style={{ width: `${percent}%` }} />
                      </div>
                      <div className="feed-item-meta tabular">
                        <span>验收 {done}/{eligible}{deferred > 0 ? ` · 补更 ${deferred}` : ''}</span>
                        <span className="font-mono">{campaign.id.slice(0, 8)}</span>
                      </div>
                    </button>
                  )
                })}
              </div>
            ) : (
              <EmptyState
                title="暂无升级活动"
                description="新版本发布后会自动创建，或点击右上角手动发起灰度升级"
                action={{ label: '手动发起升级', onClick: () => setComposerOpen(true) }}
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
              unit="轮"
            />
          </div>
        </section>

        {/* Right: Campaign Detail & Target Grid */}
        <section className="glass-pane" aria-label="升级活动详情">
          {selectedCampaign ? (() => {
            const done = selectedCampaign.targets.filter((t) => t.status === 'completed').length
            const failed = selectedCampaign.targets.filter((t) => t.status === 'failed').length
            const deferred = selectedCampaign.summary?.deferred ?? selectedCampaign.targets.filter((t) => t.status === 'deferred').length
            const eligible = selectedCampaign.summary?.eligible ?? selectedCampaign.targets.length - deferred
            const retrying = selectedCampaign.summary?.retrying ?? selectedCampaign.targets.filter((t) => t.status === 'retrying').length
            const percent = eligible ? Math.round((done * 100) / eligible) : 0
            const retryAllowed = selectedCampaign.status !== 'completed' && selectedCampaign.status !== 'canceled'

            return (
              <>
                <header className="pane-header">
                  <div className="pane-title-group">
                    <h2 className="pane-title">机器升级 → {selectedCampaign.version}</h2>
                    <span className="font-mono pane-subtitle">{selectedCampaign.id.slice(0, 12)}</span>
                    <StatusBadge
                      label={selectedCampaign.status === 'completed' && deferred > 0 ? '本轮完成 · 尚有待补更' : getUpgradeStatusLabel(selectedCampaign.status)}
                      tone={getUpgradeTone(selectedCampaign.status)}
                      pulse={selectedCampaign.status === 'running'}
                    />
                  </div>
                  <div style={{ display: 'flex', gap: 6 }}>
                    {selectedCampaign.status === 'paused' && (
                      <button type="button" className="btn btn-secondary btn-xs" onClick={() => void action(selectedCampaign.id, 'resume')}>
                        <PlayIcon size={12} />
                        <span>恢复</span>
                      </button>
                    )}
                    {selectedCampaign.status === 'running' && (
                      <button type="button" className="btn btn-danger btn-xs" onClick={() => void action(selectedCampaign.id, 'cancel')}>
                        <XIcon size={12} />
                        <span>取消</span>
                      </button>
                    )}
                  </div>
                </header>

                <div className="pane-scroll pane-body" style={{ display: 'flex', flexDirection: 'column', gap: 14 }}>
                  {/* Progress & Strategy Strip */}
                  <div className="glass-subcard" style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
                    <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'baseline', fontSize: '12px' }}>
                      <span style={{ color: 'var(--text-secondary)' }}>
                        首批验证 {selectedCampaign.canaryCount} · 每批 {selectedCampaign.batchSize} · 本轮验收 {done}/{eligible} 台
                        {deferred > 0 ? ` · ${deferred} 台离线待补更` : ''}
                        {retrying > 0 ? ` · ${retrying} 台等待重试` : ''}
                        {failed > 0 ? ` · ${failed} 台失败` : ''}
                      </span>
                      <strong className="tabular" style={{ fontSize: '15px', color: 'var(--text-primary)' }}>
                        {eligible ? `${percent}%` : '—'}
                      </strong>
                    </div>
                    <div className="progress-rail" style={{ height: 7 }}>
                      <div className="progress-fill" style={{ width: `${percent}%` }} />
                    </div>
                    <div className="pane-subtitle tabular">
                      创建于 {formatDateTime(selectedCampaign.createdAt)}
                      {selectedCampaign.finishedAt ? ` · 完成于 ${formatDateTime(selectedCampaign.finishedAt)}` : ''}
                    </div>
                  </div>

                  {/* Target Nodes Grid */}
                  <div>
                    <div className="kv-label" style={{ marginBottom: 8 }}>
                      目标节点执行状态（{selectedCampaign.targets.length} 台）
                    </div>
                    {selectedCampaign.targets.length > 0 ? (
                      <div className="target-grid">
                        {selectedCampaign.targets.map((target) => (
                          <div
                            key={target.machineId}
                            className={`target-card ${target.status === 'failed' ? 'failed' : ''}`}
                          >
                            <div style={{ minWidth: 0, overflowWrap: 'anywhere' }}>
                              <strong style={{ color: 'var(--text-primary)', display: 'block', fontSize: '12px' }}>
                                {names[target.machineId] ?? target.machineId}
                              </strong>
                              <span style={{ fontSize: '11px', color: target.status === 'failed' ? 'var(--accent-rose)' : 'var(--text-secondary)' }}>
                                {getUpgradeStatusLabel(target.status)}{target.error ? ` · ${target.error}` : ''}
                              </span>
                              {target.retryAt && (
                                <div style={{ color: 'var(--text-tertiary)', fontSize: '10.5px', marginTop: 2 }}>
                                  下次重试：{formatTime(target.retryAt)}
                                </div>
                              )}
                              {target.componentStatuses && Object.keys(target.componentStatuses).length > 0 && (
                                <div style={{ color: 'var(--text-tertiary)', fontSize: '10.5px', marginTop: 3 }}>
                                  {Object.entries(target.componentStatuses)
                                    .map(([comp, st]) => `${getComponentLabel(comp)}：${getUpgradeStatusLabel(st)}`)
                                    .join(' · ')}
                                </div>
                              )}
                            </div>
                            <div style={{ display: 'flex', flexDirection: 'column', alignItems: 'flex-end', gap: 4, flexShrink: 0 }}>
                              <span className="font-mono tabular" style={{ fontSize: '10.5px', color: 'var(--text-tertiary)' }}>
                                {target.attempts}/{selectedCampaign.summary?.maxAutoAttempts ?? 3}
                              </span>
                              {target.status === 'failed' && retryAllowed && (
                                <button
                                  type="button"
                                  className="btn btn-secondary btn-xs"
                                  onClick={() => void retryTarget(selectedCampaign, target.machineId)}
                                >
                                  重试该机
                                </button>
                              )}
                            </div>
                          </div>
                        ))}
                      </div>
                    ) : (
                      <EmptyState title="暂无目标节点" description="该升级活动未包含目标机器" />
                    )}
                  </div>
                </div>
              </>
            )
          })() : (
            <EmptyState
              title="选择一轮升级活动"
              description="在左侧点击任意升级活动，即可查看各节点升级进度与组件核验状态"
            />
          )}
        </section>
      </div>

      {/* Liquid Glass Launch Upgrade Sheet */}
      <GlassDialog
        open={composerOpen}
        title="手动发起灰度升级"
        subtitle="临时下载故障最多自动尝试 3 次；首批失败自动暂停，后续批次保留失败记录并继续"
        busy={submitting}
        onClose={() => setComposerOpen(false)}
        footer={
          <>
            <button type="button" className="btn btn-secondary btn-sm" disabled={submitting} onClick={() => setComposerOpen(false)}>
              取消
            </button>
            <button
              type="submit"
              form="upgrade-launch-form"
              className="btn btn-primary btn-sm"
              disabled={submitting || !token || !version.trim()}
            >
              {submitting ? '下发中…' : '开始灰度升级'}
            </button>
          </>
        }
      >
        <form id="upgrade-launch-form" onSubmit={submit}>
          <div className="form-group">
            <label className="form-label" htmlFor="upgrade-version">目标 Release 版本</label>
            <select
              id="upgrade-version"
              className="form-select"
              value={version}
              onChange={(event) => setVersion(event.target.value)}
              disabled={!releases?.items.length}
              required
            >
              <option value="">{releases?.items.length ? '请选择版本' : '等待版本目录加载…'}</option>
              {releases?.items.map((release) => {
                const ready = release.assets.filter((asset) => asset.available && asset.checksumAvailable).length
                return (
                  <option key={release.version} value={release.version}>
                    {release.version}{release.prerelease ? ' · 预发布' : ''} · {ready}/{release.assets.length} 平台资产
                  </option>
                )
              })}
            </select>
          </div>

          <div className="form-row">
            <div className="form-group">
              <label className="form-label" htmlFor="upgrade-canary">首批验证机器数</label>
              <input
                id="upgrade-canary"
                type="number"
                className="form-input"
                min="1"
                value={canary}
                onChange={(event) => setCanary(event.target.value)}
              />
            </div>

            <div className="form-group">
              <label className="form-label" htmlFor="upgrade-batch">后续每批机器数</label>
              <input
                id="upgrade-batch"
                type="number"
                className="form-input"
                min="1"
                value={batch}
                onChange={(event) => setBatch(event.target.value)}
              />
            </div>
          </div>

          <div className="form-group">
            <label className="form-label" htmlFor="upgrade-component-mode">升级组件范围</label>
            <select
              id="upgrade-component-mode"
              className="form-select"
              value={componentMode}
              onChange={(event) => setComponentMode(event.target.value as 'all' | 'command' | 'selected')}
            >
              <option value="all">跟随 Release：command + 可用 companion</option>
              <option value="command">仅升级 command-agent</option>
              <option value="selected">按组件选择</option>
            </select>
          </div>

          {componentMode === 'selected' && (
            <div className="glass-subcard" style={{ marginBottom: 12 }}>
              <div className="kv-label" style={{ marginBottom: 6 }}>选择要升级的组件</div>
              {componentLoading && <span className="pane-subtitle">正在读取 Release 组件清单…</span>}
              {componentCatalog && (
                <div style={{ display: 'flex', flexWrap: 'wrap', gap: 12 }}>
                  {Array.from(new Set(Object.values(componentCatalog.components).flat().map((item) => item.component))).map((cName) => (
                    <label key={cName} style={{ display: 'inline-flex', alignItems: 'center', gap: 6, cursor: 'pointer', fontSize: '12px' }}>
                      <input
                        type="checkbox"
                        checked={selectedComponents[cName] !== false}
                        onChange={(event) => setSelectedComponents((prev) => ({ ...prev, [cName]: event.target.checked }))}
                        style={{ accentColor: 'var(--accent-primary)' }}
                      />
                      <span>{cName}</span>
                    </label>
                  ))}
                </div>
              )}
            </div>
          )}

          <div>
            <button
              type="button"
              className="btn btn-ghost btn-xs"
              style={{ paddingLeft: 0 }}
              onClick={() => setManualOpen((v) => !v)}
            >
              {manualOpen ? '收起手动填写' : '高级：手动填写特定版本号'}
            </button>
            {manualOpen && (
              <div style={{ marginTop: 6 }}>
                <input
                  type="text"
                  className="form-input font-mono"
                  placeholder="例如: v0.1.22"
                  value={version}
                  onChange={(event) => setVersion(event.target.value)}
                />
              </div>
            )}
          </div>
        </form>
      </GlassDialog>
    </div>
  )
}
