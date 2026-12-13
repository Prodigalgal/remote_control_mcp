import { useMemo, useState } from 'react'
import {
  ActivityIcon,
  ChevronRightIcon,
  ClockIcon,
  FileCodeIcon,
  KeyIcon,
  RocketIcon,
  ServerIcon,
  TerminalIcon,
} from '../icons/Icons'
import { MetricCard } from '../components/MetricCard'
import { StatusBadge } from '../components/StatusBadge'
import { EmptyState } from '../components/EmptyState'
import { CopyButton } from '../components/CopyButton'
import { TelemetryInline } from '../components/TelemetryMeters'
import { MachineWorkbenchModal, type MachineWorkbenchTab } from '../components/MachineWorkbenchModal'
import { TaskDetailModal, summarizeTaskCommand } from '../components/TaskDetailModal'
import { UpgradeDetailModal } from '../components/UpgradeDetailModal'
import type { PageId } from '../components/Sidebar'
import type { Machine, Task, UpgradeCampaign } from '../api'
import { matchesMachine, matchesTask } from '../utils'
import {
  formatTime,
  getTaskStatusLabel,
  getTaskTone,
  getUpgradeStatusLabel,
  getUpgradeTone,
  isTaskActive,
} from '../lib/format'

interface OverviewViewProps {
  onNavigate: (page: PageId, machineId?: string) => void
  onEnroll: () => void
  token: string
  rows: Machine[] | null
  tasks: Task[] | null
  upgrades: UpgradeCampaign[] | null
  onRefresh: () => void
  onMachineUpdated?: (machine: Machine) => void
  query: string
}

export function OverviewView({
  onNavigate,
  onEnroll,
  token,
  rows,
  tasks,
  upgrades,
  onRefresh,
  onMachineUpdated,
  query,
}: OverviewViewProps) {
  const [inspectedMachine, setInspectedMachine] = useState<{ machineId: string; tab: MachineWorkbenchTab } | null>(null)
  const [inspectedTaskId, setInspectedTaskId] = useState('')
  const [inspectedUpgradeId, setInspectedUpgradeId] = useState('')
  const [localOverrides, setLocalOverrides] = useState<Record<string, Machine>>({})

  const machines = useMemo(
    () => (rows ?? []).map((machine) => localOverrides[machine.id] ?? machine),
    [rows, localOverrides],
  )
  const taskList = tasks ?? []
  const upgradeList = upgrades ?? []

  const filteredMachines = machines.filter((machine) => matchesMachine(machine, query))
  const filteredTasks = taskList.filter((task) => matchesTask(task, query))

  const onlineCount = machines.filter((m) => m.online).length
  const totalCount = machines.length
  const availability = totalCount > 0 ? Math.round((onlineCount / totalCount) * 100) : 0
  const activeTaskCount = taskList.filter((t) => isTaskActive(t.status)).length
  const activeUpgradeCount = upgradeList.filter((u) => ['running', 'paused'].includes(u.status)).length
  const latestUpgrade = upgradeList[0] ?? null

  const machineNames = useMemo(() => Object.fromEntries(machines.map((m) => [m.id, m.name])), [machines])

  const activeMachine = inspectedMachine
    ? machines.find((m) => m.id === inspectedMachine.machineId) ?? null
    : null
  const activeTask = inspectedTaskId
    ? taskList.find((t) => t.id === inspectedTaskId) ?? null
    : null
  const activeUpgrade = inspectedUpgradeId
    ? upgradeList.find((u) => u.id === inspectedUpgradeId) ?? null
    : null

  return (
    <div className="workspace view-enter">
      {/* Compact Top KPI + Quick Actions Bento Strip */}
      <section className="kpi-strip" aria-label="关键运行指标">
        <MetricCard
          label="已注册节点"
          value={totalCount}
          meta={`${onlineCount} 台在线`}
          tone="blue"
          icon={<ServerIcon size={15} />}
          onClick={() => onNavigate('machines')}
        />
        <MetricCard
          label="节点可用率"
          value={`${availability}%`}
          meta={totalCount > 0 ? `${totalCount - onlineCount} 台离线` : '暂无节点'}
          tone="emerald"
          icon={<ActivityIcon size={15} />}
          onClick={() => onNavigate('machines')}
        />
        <MetricCard
          label="运行中任务"
          value={activeTaskCount}
          meta={`近期共 ${taskList.length} 条`}
          tone="amber"
          icon={<ClockIcon size={15} />}
          onClick={() => onNavigate('tasks')}
        />
        <MetricCard
          label="活动升级"
          value={activeUpgradeCount}
          meta={`历史 ${upgradeList.length} 轮`}
          tone="purple"
          icon={<RocketIcon size={15} />}
          onClick={() => onNavigate('upgrades')}
        />

        <div className="glass-card quick-actions-card" aria-label="快捷入口">
          <button type="button" className="btn btn-primary btn-sm" onClick={() => onNavigate('tasks')}>
            <TerminalIcon size={14} />
            <span>任务</span>
          </button>
          <button type="button" className="btn btn-secondary btn-sm" onClick={() => onNavigate('artifacts')}>
            <FileCodeIcon size={14} />
            <span>文件</span>
          </button>
          <button type="button" className="btn btn-secondary btn-sm" aria-haspopup="dialog" onClick={onEnroll}>
            <KeyIcon size={14} />
            <span>添加机器</span>
          </button>
        </div>
      </section>

      {/* Main Single-Viewport Two-Column Live Workspace */}
      <div className="split-grid overview-bento">
        {/* Left Pane: Active Fleet Nodes */}
        <section className="glass-pane" aria-label="集群节点实时状态">
          <header className="pane-header">
            <div className="pane-title-group">
              <ServerIcon size={15} style={{ color: 'var(--accent-primary)' }} />
              <h2 className="pane-title">活跃终端与 Agent</h2>
              <span className="tag-badge tabular">{filteredMachines.length}</span>
            </div>
            <button
              type="button"
              className="btn btn-ghost btn-xs"
              onClick={() => onNavigate('machines')}
            >
              <span>全部节点</span>
              <ChevronRightIcon size={13} />
            </button>
          </header>

          <div className="pane-scroll">
            {filteredMachines.length > 0 ? (
              <table className="data-table">
                <thead>
                  <tr>
                    <th>节点名称</th>
                    <th>平台</th>
                    <th>能力</th>
                    <th>资源与配额</th>
                    <th>状态</th>
                  </tr>
                </thead>
                <tbody>
                  {filteredMachines.slice(0, 20).map((machine) => (
                    <tr
                      key={machine.id}
                      style={{ cursor: 'pointer' }}
                      onClick={() => setInspectedMachine({ machineId: machine.id, tab: 'overview' })}
                    >
                      <td>
                        <button
                          type="button"
                          className="row-select-btn"
                          aria-haspopup="dialog"
                          onClick={(event) => {
                            event.stopPropagation()
                            setInspectedMachine({ machineId: machine.id, tab: 'overview' })
                          }}
                          title={`在气泡工作台中打开 ${machine.name}`}
                        >
                          <div>
                            <strong style={{ color: 'var(--text-primary)', fontSize: '12.5px', display: 'block' }}>
                              {machine.name}
                            </strong>
                            <span className="font-mono" style={{ fontSize: '10.5px', color: 'var(--text-tertiary)' }}>
                              {machine.version || machine.hostId}
                            </span>
                          </div>
                        </button>
                      </td>
                      <td>
                        <span style={{ fontSize: '12px', whiteSpace: 'nowrap' }}>
                          {machine.os ?? 'unknown'} · {machine.arch ?? '—'}
                        </span>
                      </td>
                      <td>
                        <div style={{ display: 'flex', gap: 4, flexWrap: 'wrap' }}>
                          {machine.capabilities.slice(0, 3).map((cap) => (
                            <span key={cap} className="tag-badge">{cap}</span>
                          ))}
                          {machine.capabilities.length > 3 && (
                            <span className="tag-badge">+{machine.capabilities.length - 3}</span>
                          )}
                        </div>
                      </td>
                      <td>
                        <div style={{ display: 'flex', flexDirection: 'column', alignItems: 'flex-start', gap: 3 }}>
                          {machine.telemetryEnabled === false || machine.telemetry ? (
                            <TelemetryInline
                              telemetry={machine.telemetry}
                              online={machine.online}
                              telemetryEnabled={machine.telemetryEnabled}
                              compact
                            />
                          ) : null}
                          <span className="font-mono" style={{ fontSize: '11px', color: 'var(--text-tertiary)' }}>
                            {machine.runtime ? `并发 ${machine.runtime.maxConcurrency} · g${machine.runtime.configGeneration}` : '默认配额'}
                          </span>
                        </div>
                      </td>
                      <td>
                        <StatusBadge
                          label={machine.online ? '在线' : '离线'}
                          tone={machine.online ? 'online' : 'offline'}
                          pulse={machine.online}
                        />
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            ) : (
              <EmptyState
                title="暂无匹配的机器节点"
                description="添加机器或调整搜索关键词后，节点实时状态会在此呈现"
                action={{ label: '添加机器', onClick: onEnroll }}
              />
            )}
          </div>
        </section>

        {/* Right Stack: Recent Tasks Stream + Latest Upgrade Pulse */}
        <div className="stack-col">
          <section className="glass-pane" style={{ flex: 1 }} aria-label="最近执行任务">
            <header className="pane-header">
              <div className="pane-title-group">
                <TerminalIcon size={15} style={{ color: 'var(--accent-cyan)' }} />
                <h2 className="pane-title">实时任务流</h2>
                <span className="tag-badge tabular">{filteredTasks.length}</span>
              </div>
              <button
                type="button"
                className="btn btn-ghost btn-xs"
                onClick={() => onNavigate('tasks')}
              >
                <span>全部任务</span>
                <ChevronRightIcon size={13} />
              </button>
            </header>

            <div className="pane-scroll">
              {filteredTasks.length > 0 ? (
                <div className="feed-list">
                  {filteredTasks.slice(0, 14).map((task) => {
                    const active = isTaskActive(task.status)
                    const summary = summarizeTaskCommand(task)
                    return (
                      <button
                        key={task.id}
                        type="button"
                        className="feed-item"
                        aria-haspopup="dialog"
                        onClick={() => setInspectedTaskId(task.id)}
                      >
                        <div className="feed-item-top">
                          <div style={{ display: 'flex', alignItems: 'center', gap: 6, minWidth: 0 }}>
                            <span className="tag-badge accent">{task.kind}</span>
                            <span className="feed-item-title">{machineNames[task.machineId] ?? task.machineId}</span>
                          </div>
                          <StatusBadge
                            label={getTaskStatusLabel(task.status)}
                            tone={getTaskTone(task.status)}
                            pulse={active}
                          />
                        </div>
                        <div className="feed-item-sub font-mono" title={summary}>
                          {summary}
                        </div>
                        <div className="feed-item-meta">
                          <span className="font-mono">{task.id.slice(0, 14)}</span>
                          <span className="tabular">{formatTime(task.createdAt)}</span>
                        </div>
                      </button>
                    )
                  })}
                </div>
              ) : (
                <EmptyState
                  title="暂无执行任务"
                  description="下发命令、桌面或文件任务后，执行动态将实时显示于此"
                  action={{ label: '新建任务', onClick: () => onNavigate('tasks') }}
                />
              )}
            </div>
          </section>

          {/* Compact Upgrade Rollout Pulse Strip */}
          <section className="glass-pane" style={{ flex: '0 0 auto' }} aria-label="最新升级概览">
            <div className="pane-header" style={{ borderBottom: latestUpgrade ? undefined : 0 }}>
              <div className="pane-title-group">
                <RocketIcon size={15} style={{ color: 'var(--accent-purple)' }} />
                <h2 className="pane-title">
                  {latestUpgrade ? `最近升级 · ${latestUpgrade.version}` : '集群版本升级'}
                </h2>
                {latestUpgrade && (
                  <StatusBadge
                    label={getUpgradeStatusLabel(latestUpgrade.status)}
                    tone={getUpgradeTone(latestUpgrade.status)}
                    pulse={latestUpgrade.status === 'running'}
                  />
                )}
              </div>
              <div style={{ display: 'flex', alignItems: 'center', gap: 4 }}>
                {latestUpgrade && (
                  <button
                    type="button"
                    className="btn btn-secondary btn-xs"
                    aria-haspopup="dialog"
                    onClick={() => setInspectedUpgradeId(latestUpgrade.id)}
                  >
                    <span>详情</span>
                  </button>
                )}
                <button
                  type="button"
                  className="btn btn-ghost btn-xs"
                  onClick={() => onNavigate('upgrades')}
                >
                  <span>管理升级</span>
                  <ChevronRightIcon size={13} />
                </button>
              </div>
            </div>
            {latestUpgrade && (() => {
              const done = latestUpgrade.targets.filter((t) => t.status === 'completed').length
              const deferred = latestUpgrade.summary?.deferred ?? latestUpgrade.targets.filter((t) => t.status === 'deferred').length
              const eligible = latestUpgrade.summary?.eligible ?? latestUpgrade.targets.length - deferred
              const percent = eligible ? Math.round((done * 100) / eligible) : 0
              return (
                <div
                  className="pane-body clickable-card"
                  role="button"
                  tabIndex={0}
                  onClick={() => setInspectedUpgradeId(latestUpgrade.id)}
                  onKeyDown={(event) => {
                    if (event.key === 'Enter' || event.key === ' ') {
                      event.preventDefault()
                      setInspectedUpgradeId(latestUpgrade.id)
                    }
                  }}
                  style={{ padding: '10px 14px', display: 'flex', flexDirection: 'column', gap: 6 }}
                >
                  <div style={{ display: 'flex', justifyContent: 'space-between', fontSize: '11.5px', color: 'var(--text-secondary)' }}>
                    <span className="tabular">
                      本轮验证 {done}/{eligible} 台{deferred > 0 ? ` · 待补更 ${deferred} 台` : ''}
                    </span>
                    <div
                      style={{ display: 'flex', alignItems: 'center', gap: 8 }}
                      onClick={(event) => event.stopPropagation()}
                    >
                      <CopyButton text={latestUpgrade.id} label="ID" size="sm" />
                      <strong className="tabular" style={{ color: 'var(--text-primary)' }}>{eligible ? `${percent}%` : '—'}</strong>
                    </div>
                  </div>
                  <div className="progress-rail">
                    <div className="progress-fill" style={{ width: `${percent}%` }} />
                  </div>
                </div>
              )
            })()}
          </section>
        </div>
      </div>

      {/* In-Place Modals: Zero Page Jumps from Overview */}
      <MachineWorkbenchModal
        machine={activeMachine}
        token={token}
        tasks={taskList}
        initialTab={inspectedMachine?.tab ?? 'overview'}
        onClose={() => setInspectedMachine(null)}
        onMachineUpdated={(updated) => {
          setLocalOverrides((prev) => ({ ...prev, [updated.id]: updated }))
          onMachineUpdated?.(updated)
        }}
        onRefresh={onRefresh}
      />

      <TaskDetailModal
        task={activeTask}
        machineName={activeTask ? (machineNames[activeTask.machineId] ?? activeTask.machineId) : ''}
        token={token}
        onClose={() => setInspectedTaskId('')}
        onRefresh={onRefresh}
        onInspectMachine={(machineId) => {
          setInspectedTaskId('')
          setInspectedMachine({ machineId, tab: 'overview' })
        }}
      />

      <UpgradeDetailModal
        campaign={activeUpgrade}
        machines={machines}
        token={token}
        onClose={() => setInspectedUpgradeId('')}
        onRefresh={onRefresh}
        onInspectMachine={(machineId) => {
          setInspectedUpgradeId('')
          setInspectedMachine({ machineId, tab: 'overview' })
        }}
      />
    </div>
  )
}
