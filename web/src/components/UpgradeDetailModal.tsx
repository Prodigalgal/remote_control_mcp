import { useEffect, useMemo, useState } from 'react'
import { PlayIcon, ServerIcon, XIcon } from '../icons/Icons'
import { GlassDialog } from './GlassDialog'
import { StatusBadge } from './StatusBadge'
import { CopyButton } from './CopyButton'
import { EmptyState } from './EmptyState'
import { useToast } from './ToastProvider'
import { controlUpgrade, retryUpgradeTarget, type Machine, type UpgradeCampaign } from '../api'
import {
  formatDateTime,
  formatTime,
  getComponentLabel,
  getUpgradeStatusLabel,
  getUpgradeTone,
} from '../lib/format'

type UpgradeTab = 'targets' | 'strategy'
type TargetFilter = 'all' | 'failed' | 'active' | 'completed' | 'deferred'

interface UpgradeDetailModalProps {
  campaign: UpgradeCampaign | null
  machines: Machine[]
  token: string
  onClose: () => void
  onRefresh: () => void
  onInspectMachine?: (machineId: string) => void
}

/** In-place Liquid Glass modal for monitoring and controlling an upgrade rollout campaign. */
export function UpgradeDetailModal({
  campaign,
  machines,
  token,
  onClose,
  onRefresh,
  onInspectMachine,
}: UpgradeDetailModalProps) {
  const notify = useToast()
  const [tab, setTab] = useState<UpgradeTab>('targets')
  const [targetFilter, setTargetFilter] = useState<TargetFilter>('all')
  const [busy, setBusy] = useState(false)

  useEffect(() => {
    setTab('targets')
    setTargetFilter('all')
  }, [campaign?.id])

  const names = useMemo(
    () => Object.fromEntries(machines.map((machine) => [machine.id, machine.name])),
    [machines],
  )

  if (!campaign) return null

  const done = campaign.targets.filter((t) => t.status === 'completed').length
  const failed = campaign.targets.filter((t) => t.status === 'failed').length
  const deferred = campaign.summary?.deferred ?? campaign.targets.filter((t) => t.status === 'deferred').length
  const eligible = campaign.summary?.eligible ?? campaign.targets.length - deferred
  const retrying = campaign.summary?.retrying ?? campaign.targets.filter((t) => t.status === 'retrying').length
  const activeCount = campaign.targets.filter((t) => !['completed', 'failed', 'deferred', 'canceled'].includes(t.status)).length
  const percent = eligible ? Math.round((done * 100) / eligible) : 0
  const retryAllowed = campaign.status !== 'completed' && campaign.status !== 'canceled'

  const filteredTargets = campaign.targets.filter((target) => {
    if (targetFilter === 'all') return true
    if (targetFilter === 'failed') return target.status === 'failed'
    if (targetFilter === 'completed') return target.status === 'completed'
    if (targetFilter === 'deferred') return target.status === 'deferred'
    return !['completed', 'failed', 'deferred', 'canceled'].includes(target.status)
  })

  const componentPlanEntries = campaign.componentPlans ? Object.entries(campaign.componentPlans) : []

  const handleControl = async (value: 'resume' | 'cancel') => {
    if (!window.confirm(`确认执行 [${value === 'resume' ? '恢复' : '取消'}] 操作吗？`)) return
    setBusy(true)
    try {
      await controlUpgrade(token, campaign.id, value)
      notify(value === 'resume' ? '升级活动已恢复' : '升级活动已取消', 'success')
      onRefresh()
    } catch (err) {
      notify(`控制操作失败: ${err instanceof Error ? err.message : String(err)}`, 'error')
    } finally {
      setBusy(false)
    }
  }

  const handleRetryTarget = async (machineId: string) => {
    if (!window.confirm('确认只重新排队该失败 Agent？已成功的目标不会重复升级。')) return
    setBusy(true)
    try {
      await retryUpgradeTarget(token, campaign.id, machineId)
      notify(`已重新排队 ${names[machineId] ?? machineId}`, 'success')
      onRefresh()
    } catch (err) {
      notify(`重试失败: ${err instanceof Error ? err.message : String(err)}`, 'error')
    } finally {
      setBusy(false)
    }
  }

  return (
    <GlassDialog
      open={Boolean(campaign)}
      title={`灰度升级活动 → ${campaign.version}`}
      subtitle={`活动 ID ${campaign.id} · 创建于 ${formatDateTime(campaign.createdAt)}`}
      size="xl"
      fillBody
      busy={busy}
      onClose={onClose}
      headerExtra={
        <>
          <StatusBadge
            label={campaign.status === 'completed' && deferred > 0 ? '本轮完成 · 待补更' : getUpgradeStatusLabel(campaign.status)}
            tone={getUpgradeTone(campaign.status)}
            pulse={campaign.status === 'running'}
          />
          <CopyButton text={campaign.id} label="ID" size="sm" />
          {campaign.status === 'paused' && (
            <button type="button" className="btn btn-secondary btn-xs" disabled={busy} onClick={() => void handleControl('resume')}>
              <PlayIcon size={12} />
              <span>恢复</span>
            </button>
          )}
          {campaign.status === 'running' && (
            <button type="button" className="btn btn-danger btn-xs" disabled={busy} onClick={() => void handleControl('cancel')}>
              <XIcon size={12} />
              <span>取消</span>
            </button>
          )}
        </>
      }
      tabs={
        <div className="segmented-group" role="tablist" aria-label="升级活动详情页签">
          <button
            type="button"
            role="tab"
            aria-selected={tab === 'targets'}
            className={`segmented-btn ${tab === 'targets' ? 'active' : ''}`}
            onClick={() => setTab('targets')}
          >
            <span>节点执行进度</span>
            <b className="tabular">{campaign.targets.length}</b>
          </button>
          <button
            type="button"
            role="tab"
            aria-selected={tab === 'strategy'}
            className={`segmented-btn ${tab === 'strategy' ? 'active' : ''}`}
            onClick={() => setTab('strategy')}
          >
            <span>灰度策略与组件</span>
            {componentPlanEntries.length > 0 && <b className="tabular">{componentPlanEntries.length}</b>}
          </button>
        </div>
      }
      footer={
        <div style={{ width: '100%', display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 10, flexWrap: 'wrap' }}>
          <span className="pane-subtitle tabular">
            验收 {done}/{eligible} 台
            {deferred > 0 ? ` · ${deferred} 台离线待补更` : ''}
            {failed > 0 ? ` · ${failed} 台失败` : ''}
            {campaign.finishedAt ? ` · 完成于 ${formatDateTime(campaign.finishedAt)}` : ''}
          </span>
          <button type="button" className="btn btn-secondary btn-sm" disabled={busy} onClick={onClose}>
            关闭
          </button>
        </div>
      }
    >
      {tab === 'targets' ? (
        <div className="workbench-scroll">
          {/* Progress Summary Card */}
          <div className="glass-subcard" style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
            <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'baseline', gap: 12, flexWrap: 'wrap', fontSize: 12 }}>
              <span style={{ color: 'var(--text-secondary)' }}>
                首批验证 {campaign.canaryCount} 台 · 后续每批 {campaign.batchSize} 台 · 本轮验收 {done}/{eligible} 台
                {deferred > 0 ? ` · ${deferred} 台离线待补更` : ''}
                {retrying > 0 ? ` · ${retrying} 台等待重试` : ''}
                {failed > 0 ? ` · ${failed} 台失败` : ''}
              </span>
              <strong className="tabular" style={{ fontSize: 16, color: 'var(--text-primary)' }}>
                {eligible ? `${percent}%` : '—'}
              </strong>
            </div>
            <div className="progress-rail" style={{ height: 7 }}>
              <div className="progress-fill" style={{ width: `${percent}%` }} />
            </div>
          </div>

          {/* Target Status Filter Strip */}
          <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 8, flexWrap: 'wrap' }}>
            <div className="segmented-group" role="tablist" aria-label="筛选节点升级状态">
              <button type="button" role="tab" aria-selected={targetFilter === 'all'} className={`segmented-btn ${targetFilter === 'all' ? 'active' : ''}`} onClick={() => setTargetFilter('all')}>
                <span>全部</span>
                <b>{campaign.targets.length}</b>
              </button>
              <button type="button" role="tab" aria-selected={targetFilter === 'active'} className={`segmented-btn ${targetFilter === 'active' ? 'active' : ''}`} onClick={() => setTargetFilter('active')}>
                <span>进行中</span>
                <b>{activeCount}</b>
              </button>
              <button type="button" role="tab" aria-selected={targetFilter === 'completed'} className={`segmented-btn ${targetFilter === 'completed' ? 'active' : ''}`} onClick={() => setTargetFilter('completed')}>
                <span>已完成</span>
                <b style={{ color: 'var(--accent-emerald)' }}>{done}</b>
              </button>
              <button type="button" role="tab" aria-selected={targetFilter === 'failed'} className={`segmented-btn ${targetFilter === 'failed' ? 'active' : ''}`} onClick={() => setTargetFilter('failed')}>
                <span>失败</span>
                <b style={{ color: 'var(--accent-rose)' }}>{failed}</b>
              </button>
              <button type="button" role="tab" aria-selected={targetFilter === 'deferred'} className={`segmented-btn ${targetFilter === 'deferred' ? 'active' : ''}`} onClick={() => setTargetFilter('deferred')}>
                <span>待补更</span>
                <b>{deferred}</b>
              </button>
            </div>
            <span className="pane-subtitle">仅对失败节点支持单独重试，已成功节点不会重复升级</span>
          </div>

          {/* Target Nodes Grid */}
          {filteredTargets.length > 0 ? (
            <div className="target-grid">
              {filteredTargets.map((target) => (
                <div
                  key={target.machineId}
                  className={`target-card ${target.status === 'failed' ? 'failed' : ''}`}
                >
                  <div style={{ minWidth: 0, overflowWrap: 'anywhere' }}>
                    <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap' }}>
                      {onInspectMachine ? (
                        <button
                          type="button"
                          className="row-select-btn"
                          style={{ width: 'auto' }}
                          onClick={() => onInspectMachine(target.machineId)}
                          title="查看该机器工作台"
                        >
                          <strong style={{ color: 'var(--accent-primary)', fontSize: 12, display: 'inline-flex', alignItems: 'center', gap: 4 }}>
                            <ServerIcon size={11} />
                            {names[target.machineId] ?? target.machineId}
                          </strong>
                        </button>
                      ) : (
                        <strong style={{ color: 'var(--text-primary)', display: 'block', fontSize: 12 }}>
                          {names[target.machineId] ?? target.machineId}
                        </strong>
                      )}
                    </div>
                    <span style={{ fontSize: 11, color: target.status === 'failed' ? 'var(--accent-rose)' : 'var(--text-secondary)' }}>
                      {getUpgradeStatusLabel(target.status)}{target.error ? ` · ${target.error}` : ''}
                    </span>
                    {target.retryAt && (
                      <div style={{ color: 'var(--text-tertiary)', fontSize: 10.5, marginTop: 2 }}>
                        下次重试：{formatTime(target.retryAt)}
                      </div>
                    )}
                    {target.componentStatuses && Object.keys(target.componentStatuses).length > 0 && (
                      <div style={{ color: 'var(--text-tertiary)', fontSize: 10.5, marginTop: 3 }}>
                        {Object.entries(target.componentStatuses)
                          .map(([comp, st]) => `${getComponentLabel(comp)}：${getUpgradeStatusLabel(st)}`)
                          .join(' · ')}
                      </div>
                    )}
                  </div>
                  <div style={{ display: 'flex', flexDirection: 'column', alignItems: 'flex-end', gap: 4, flexShrink: 0 }}>
                    <span className="font-mono tabular" style={{ fontSize: 10.5, color: 'var(--text-tertiary)' }}>
                      {target.attempts}/{campaign.summary?.maxAutoAttempts ?? 3}
                    </span>
                    {target.status === 'failed' && retryAllowed && (
                      <button
                        type="button"
                        className="btn btn-secondary btn-xs"
                        disabled={busy}
                        onClick={() => void handleRetryTarget(target.machineId)}
                      >
                        重试该机
                      </button>
                    )}
                  </div>
                </div>
              ))}
            </div>
          ) : (
            <EmptyState
              title="当前筛选下无目标节点"
              description="切换上方节点状态筛选标签可查看其他机器的升级进度"
            />
          )}
        </div>
      ) : (
        <div className="workbench-scroll">
          <div className="machine-modal-section">
            <span className="machine-modal-section-title">灰度策略与时间线</span>
            <div className="kv-grid">
              <div className="kv-cell">
                <div className="kv-label">目标版本</div>
                <div className="kv-value font-mono">{campaign.version}</div>
              </div>
              <div className="kv-cell">
                <div className="kv-label">活动 ID</div>
                <div className="kv-value font-mono" style={{ fontSize: 11.5 }}>{campaign.id}</div>
              </div>
              <div className="kv-cell">
                <div className="kv-label">首批验证 / 后续每批</div>
                <div className="kv-value tabular">{campaign.canaryCount} 台 / {campaign.batchSize} 台</div>
              </div>
              <div className="kv-cell">
                <div className="kv-label">并发上限 / 自动重试上限</div>
                <div className="kv-value tabular">
                  {campaign.activeLimit > 0 ? `${campaign.activeLimit} 台` : '默认'} · 最多 {campaign.summary?.maxAutoAttempts ?? 3} 次
                </div>
              </div>
              <div className="kv-cell">
                <div className="kv-label">灰度核验状态</div>
                <div className="kv-value">
                  {campaign.summary?.canaryVerified ? '首批已验收通过' : '待首批验收'}
                  {campaign.summary?.fullyUpdated ? ' · 已全量到位' : ''}
                </div>
              </div>
              <div className="kv-cell">
                <div className="kv-label">时间节点</div>
                <div className="kv-value tabular" style={{ fontSize: 11.5 }}>
                  创建 {formatDateTime(campaign.createdAt)}
                  {campaign.finishedAt ? ` · 完成 ${formatDateTime(campaign.finishedAt)}` : ''}
                </div>
              </div>
            </div>
          </div>

          <div className="machine-modal-section">
            <span className="machine-modal-section-title">目标平台与组件清单</span>
            {componentPlanEntries.length > 0 ? (
              <div style={{ overflowX: 'auto' }}>
                <table className="data-table">
                  <thead>
                    <tr>
                      <th>平台 (OS / Arch)</th>
                      <th>升级组件</th>
                    </tr>
                  </thead>
                  <tbody>
                    {componentPlanEntries.map(([platform, plans]) => (
                      <tr key={platform}>
                        <td className="font-mono" style={{ fontWeight: 600 }}>{platform}</td>
                        <td>
                          {plans.length > 0 ? (
                            <div style={{ display: 'flex', flexWrap: 'wrap', gap: 5 }}>
                              {plans.map((plan) => (
                                <span key={`${platform}-${plan.component}`} className="tag-badge accent">
                                  {getComponentLabel(plan.component)} · {plan.version}
                                </span>
                              ))}
                            </div>
                          ) : (
                            <span className="pane-subtitle">仅升级核心 command-agent</span>
                          )}
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            ) : (
              <p className="pane-subtitle" style={{ margin: 0 }}>
                跟随 Release 默认策略：自动升级 command-agent 及当前平台已启用的 companion 组件。
              </p>
            )}
          </div>
        </div>
      )}
    </GlassDialog>
  )
}
