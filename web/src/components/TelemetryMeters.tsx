import type { AgentTelemetry } from '../api'
import { formatBytes, formatDateTime } from '../lib/format'

type MeterTone = 'good' | 'warn' | 'crit' | 'muted'

function clampPercent(value: number | undefined): number | undefined {
  if (value === undefined || !Number.isFinite(value)) return undefined
  return Math.min(100, Math.max(0, value))
}

function toneForPercent(percent: number | undefined, online: boolean): MeterTone {
  if (!online || percent === undefined) return 'muted'
  if (percent >= 90) return 'crit'
  if (percent >= 75) return 'warn'
  return 'good'
}

function formatDurationCompact(seconds: number | undefined): string {
  if (seconds === undefined || !Number.isFinite(seconds) || seconds < 0) return '—'
  const total = Math.floor(seconds)
  const days = Math.floor(total / 86400)
  const hours = Math.floor((total % 86400) / 3600)
  const mins = Math.floor((total % 3600) / 60)
  if (days > 0) return `${days}d ${hours}h`
  if (hours > 0) return `${hours}h ${mins}m`
  if (mins > 0) return `${mins}m ${total % 60}s`
  return `${total}s`
}

function computeMetrics(telemetry: AgentTelemetry | undefined) {
  const cpuPct = clampPercent(telemetry?.cpuPercent)
  const memPct = (
    telemetry?.memoryUsedBytes !== undefined
    && telemetry?.memoryTotalBytes !== undefined
    && telemetry.memoryTotalBytes > 0
  )
    ? clampPercent((telemetry.memoryUsedBytes / telemetry.memoryTotalBytes) * 100)
    : undefined
  const diskUsedBytes = (
    telemetry?.diskFreeBytes !== undefined
    && telemetry?.diskTotalBytes !== undefined
    && telemetry.diskTotalBytes >= telemetry.diskFreeBytes
  )
    ? telemetry.diskTotalBytes - telemetry.diskFreeBytes
    : undefined
  const diskPct = (
    diskUsedBytes !== undefined
    && telemetry?.diskTotalBytes !== undefined
    && telemetry.diskTotalBytes > 0
  )
    ? clampPercent((diskUsedBytes / telemetry.diskTotalBytes) * 100)
    : undefined

  return { cpuPct, memPct, diskPct, diskUsedBytes }
}

function buildTooltip(telemetry: AgentTelemetry | undefined, online: boolean): string | undefined {
  if (!telemetry) return undefined
  const { cpuPct, memPct, diskPct } = computeMetrics(telemetry)
  const parts: string[] = []
  if (cpuPct !== undefined) {
    parts.push(`CPU ${cpuPct.toFixed(1)}%${telemetry.hostLoad1m !== undefined ? ` (load ${telemetry.hostLoad1m.toFixed(2)})` : ''}`)
  }
  if (telemetry.memoryUsedBytes !== undefined && telemetry.memoryTotalBytes !== undefined) {
    parts.push(
      `内存 ${formatBytes(telemetry.memoryUsedBytes)} / ${formatBytes(telemetry.memoryTotalBytes)}${
        memPct !== undefined ? ` (${Math.round(memPct)}%)` : ''
      }`,
    )
  }
  if (telemetry.diskFreeBytes !== undefined && telemetry.diskTotalBytes !== undefined) {
    parts.push(
      `工作盘剩余 ${formatBytes(telemetry.diskFreeBytes)} / ${formatBytes(telemetry.diskTotalBytes)}${
        diskPct !== undefined ? ` (已用 ${Math.round(diskPct)}%)` : ''
      }`,
    )
  }
  if (telemetry.agentRssBytes !== undefined) {
    parts.push(`Agent RSS ${formatBytes(telemetry.agentRssBytes)}`)
  }
  if (telemetry.agentHeapUsedBytes !== undefined && telemetry.agentHeapCommittedBytes !== undefined) {
    parts.push(`Heap ${formatBytes(telemetry.agentHeapUsedBytes)} / ${formatBytes(telemetry.agentHeapCommittedBytes)}`)
  }
  if (telemetry.wakeTransport) {
    parts.push(`唤醒 ${telemetry.wakeTransport === 'websocket' ? 'WebSocket' : 'Long-Poll'}${telemetry.pollRttMs !== undefined ? ` (${telemetry.pollRttMs}ms)` : ''}`)
  }
  if (telemetry.sampledAt) {
    parts.push(`${online ? '采样' : '离线前最后采样'} ${formatDateTime(telemetry.sampledAt)}`)
  }
  return parts.length > 0 ? parts.join(' · ') : undefined
}

interface TelemetryInlineProps {
  telemetry?: AgentTelemetry
  online: boolean
  telemetryEnabled?: boolean
  compact?: boolean
}

export function TelemetryInline({ telemetry, online, telemetryEnabled, compact = false }: TelemetryInlineProps) {
  if (telemetryEnabled === false) {
    return (
      <span className="tag-badge" title="已远程关闭该节点的实时遥测上报">
        遥测已关
      </span>
    )
  }
  if (!telemetry) {
    return <span className="pane-subtitle">—</span>
  }
  const { cpuPct, memPct, diskPct } = computeMetrics(telemetry)
  const hasRss = telemetry.agentRssBytes !== undefined && telemetry.agentRssBytes > 0
  if (cpuPct === undefined && memPct === undefined && diskPct === undefined && !hasRss) {
    return <span className="pane-subtitle">—</span>
  }

  const items: Array<{ key: string; label: string; pct: number | undefined }> = [
    { key: 'cpu', label: 'CPU', pct: cpuPct },
    { key: 'mem', label: 'MEM', pct: memPct },
    { key: 'dsk', label: 'DSK', pct: diskPct },
  ]
  const rssMb = hasRss ? Math.round((telemetry.agentRssBytes! / (1024 * 1024)) * 10) / 10 : undefined

  return (
    <div
      className={`telemetry-inline ${compact ? 'is-compact' : ''} ${online ? '' : 'is-stale'}`.trim()}
      title={buildTooltip(telemetry, online)}
      aria-label="实时资源水位摘要"
    >
      {items.map((item) => {
        if (item.pct === undefined) return null
        const tone = toneForPercent(item.pct, online)
        const rounded = Math.round(item.pct)
        return (
          <span key={item.key} className={`telemetry-chip ${tone}`}>
            <span className="telemetry-chip-head">
              <span className="telemetry-chip-label">{item.label}</span>
              <b className="tabular">{rounded}%</b>
            </span>
            <span className="telemetry-track" aria-hidden="true">
              <span className="telemetry-fill" style={{ width: `${Math.max(4, rounded)}%` }} />
            </span>
          </span>
        )
      })}
      {!compact && rssMb !== undefined && (
        <span className="telemetry-rss-pill tabular" title="Native Agent 进程常驻物理内存 (RSS)">
          <span className="telemetry-chip-label">RSS</span>
          <b>{rssMb >= 100 ? `${Math.round(rssMb)}M` : `${rssMb.toFixed(1)}M`}</b>
        </span>
      )}
    </div>
  )
}

interface TelemetryCardProps {
  telemetry?: AgentTelemetry
  online: boolean
  telemetryEnabled?: boolean
  onConfigureTelemetry?: () => void
}

export function TelemetryCard({ telemetry, online, telemetryEnabled, onConfigureTelemetry }: TelemetryCardProps) {
  const { cpuPct, memPct, diskPct } = computeMetrics(telemetry)
  const hasHostMetrics = Boolean(telemetry && (cpuPct !== undefined || memPct !== undefined || diskPct !== undefined))
  const hasAgentMetrics = Boolean(
    telemetry && (
      telemetry.agentRssBytes !== undefined
      || telemetry.agentHeapUsedBytes !== undefined
      || telemetry.agentCpuPercent !== undefined
      || telemetry.wakeTransport !== undefined
      || telemetry.agentUptimeSeconds !== undefined
    ),
  )

  return (
    <div className="machine-modal-section" aria-label="实时资源水位">
      <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 8, flexWrap: 'wrap' }}>
        <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap' }}>
          <span className="machine-modal-section-title">实时资源水位与 Agent 遥测</span>
          {telemetryEnabled === false && (
            <span className="tag-badge" style={{ color: 'var(--accent-amber)' }}>已远程关闭</span>
          )}
          {telemetry?.wakeTransport && telemetryEnabled !== false && (
            <span className={`tag-badge ${telemetry.wakeTransport === 'websocket' ? 'accent' : ''}`}>
              {telemetry.wakeTransport === 'websocket' ? 'WS 瞬时唤醒' : 'HTTPS 长轮询'}
              {telemetry.pollRttMs !== undefined ? ` · ${telemetry.pollRttMs}ms` : ''}
            </span>
          )}
        </div>
        <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
          <span className="pane-subtitle tabular">
            {telemetryEnabled === false
              ? '遥测上报已暂停'
              : telemetry?.sampledAt
                ? `${online ? '心跳采样' : '离线前最后采样'} ${formatDateTime(telemetry.sampledAt)}`
                : online
                  ? '等待下一次心跳上报'
                  : '节点离线'}
          </span>
          {onConfigureTelemetry && (
            <button
              type="button"
              className="btn btn-ghost btn-xs"
              onClick={onConfigureTelemetry}
              title="在运行时参数页签中远程开关遥测或调整采样周期"
            >
              遥测开关
            </button>
          )}
        </div>
      </div>

      {telemetryEnabled === false ? (
        <div className="pane-subtitle" style={{ padding: '4px 0' }}>
          已远程关闭该节点的遥测采集（Agent 零采样开销）。可在「运行时参数」或「系统设置」中随时重新开启。
        </div>
      ) : (hasHostMetrics || hasAgentMetrics) && telemetry ? (
        <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
          <div className={`telemetry-grid ${online ? '' : 'is-stale'}`.trim()}>
            <div className={`telemetry-tile ${toneForPercent(cpuPct, online)}`}>
              <div className="telemetry-tile-top">
                <span className="kv-label">宿主机 CPU</span>
                <strong className="telemetry-tile-pct tabular">
                  {cpuPct !== undefined ? `${cpuPct.toFixed(1)}%` : '—'}
                </strong>
              </div>
              <div className="telemetry-bar-track" aria-hidden="true">
                <div
                  className="telemetry-bar-fill"
                  style={{ width: `${cpuPct !== undefined ? Math.max(3, Math.round(cpuPct)) : 0}%` }}
                />
              </div>
              <div className="telemetry-tile-meta tabular">
                {telemetry.hostCpuCores !== undefined ? `${telemetry.hostCpuCores} 核` : '整机瞬时利用率'}
                {telemetry.hostLoad1m !== undefined ? ` · load1m ${telemetry.hostLoad1m.toFixed(2)}` : ''}
              </div>
            </div>

            <div className={`telemetry-tile ${toneForPercent(memPct, online)}`}>
              <div className="telemetry-tile-top">
                <span className="kv-label">宿主机内存</span>
                <strong className="telemetry-tile-pct tabular">
                  {memPct !== undefined ? `${Math.round(memPct)}%` : '—'}
                </strong>
              </div>
              <div className="telemetry-bar-track" aria-hidden="true">
                <div
                  className="telemetry-bar-fill"
                  style={{ width: `${memPct !== undefined ? Math.max(3, Math.round(memPct)) : 0}%` }}
                />
              </div>
              <div className="telemetry-tile-meta tabular">
                {telemetry.memoryUsedBytes !== undefined && telemetry.memoryTotalBytes !== undefined
                  ? `${formatBytes(telemetry.memoryUsedBytes)} / ${formatBytes(telemetry.memoryTotalBytes)}`
                  : '未上报内存容量'}
              </div>
            </div>

            <div className={`telemetry-tile ${toneForPercent(diskPct, online)}`}>
              <div className="telemetry-tile-top">
                <span className="kv-label">工作盘空间</span>
                <strong className="telemetry-tile-pct tabular">
                  {diskPct !== undefined ? `${Math.round(diskPct)}%` : '—'}
                </strong>
              </div>
              <div className="telemetry-bar-track" aria-hidden="true">
                <div
                  className="telemetry-bar-fill"
                  style={{ width: `${diskPct !== undefined ? Math.max(3, Math.round(diskPct)) : 0}%` }}
                />
              </div>
              <div className="telemetry-tile-meta tabular">
                {telemetry.diskFreeBytes !== undefined && telemetry.diskTotalBytes !== undefined
                  ? `剩余 ${formatBytes(telemetry.diskFreeBytes)} / ${formatBytes(telemetry.diskTotalBytes)}`
                  : '未上报磁盘容量'}
              </div>
            </div>
          </div>

          {hasAgentMetrics && (
            <div className={`telemetry-agent-strip ${online ? '' : 'is-stale'}`.trim()} aria-label="Agent 进程诊断遥测">
              <div className="telemetry-mini-cell">
                <span className="kv-label">Agent 物理内存 (RSS)</span>
                <strong className="tabular font-mono">
                  {telemetry.agentRssBytes !== undefined ? formatBytes(telemetry.agentRssBytes) : '—'}
                </strong>
                <span className="telemetry-tile-meta tabular">
                  {telemetry.agentHeapUsedBytes !== undefined && telemetry.agentHeapCommittedBytes !== undefined
                    ? `堆 ${formatBytes(telemetry.agentHeapUsedBytes)} / ${formatBytes(telemetry.agentHeapCommittedBytes)}`
                    : '未上报堆统计'}
                </span>
              </div>

              <div className="telemetry-mini-cell">
                <span className="kv-label">Agent CPU · 线程 · GC</span>
                <strong className="tabular font-mono">
                  {telemetry.agentCpuPercent !== undefined ? `${telemetry.agentCpuPercent.toFixed(1)}%` : '—'}
                  {telemetry.agentThreads !== undefined ? ` · ${telemetry.agentThreads}T` : ''}
                </strong>
                <span className="telemetry-tile-meta tabular">
                  {telemetry.gcCount !== undefined
                    ? `GC ${telemetry.gcCount} 次 (${telemetry.gcTimeMs ?? 0}ms)`
                    : '原生运行时正常'}
                </span>
              </div>

              <div className="telemetry-mini-cell">
                <span className="kv-label">任务槽 · 会话 · 延迟</span>
                <strong className="tabular font-mono">
                  {telemetry.activeTasks ?? 0} 任务 · {telemetry.shellSessions ?? 0} 会话
                </strong>
                <span className="telemetry-tile-meta tabular">
                  {telemetry.wakeTransport === 'websocket' ? 'WS 推送' : telemetry.wakeTransport === 'long_poll' ? '长轮询' : '默认'}
                  {telemetry.pollRttMs !== undefined ? ` · RTT ${telemetry.pollRttMs}ms` : ''}
                </span>
              </div>

              <div className="telemetry-mini-cell">
                <span className="kv-label">运行时长 (Agent / 宿主机)</span>
                <strong className="tabular font-mono">
                  {formatDurationCompact(telemetry.agentUptimeSeconds)}
                </strong>
                <span className="telemetry-tile-meta tabular">
                  {telemetry.hostUptimeSeconds !== undefined
                    ? `宿主机 ${formatDurationCompact(telemetry.hostUptimeSeconds)}`
                    : '进程稳定运行中'}
                </span>
              </div>
            </div>
          )}
        </div>
      ) : (
        <div className="pane-subtitle" style={{ padding: '4px 0' }}>
          {online
            ? '当前 Agent 尚未上报实时遥测（升级至最新 Agent 后随心跳自动附带宿主机与进程遥测）'
            : '节点离线且暂无历史遥测快照'}
        </div>
      )}
    </div>
  )
}
