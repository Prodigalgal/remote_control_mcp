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
    parts.push(`CPU ${cpuPct.toFixed(1)}%`)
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
  if (telemetry.sampledAt) {
    parts.push(`${online ? '采样' : '离线前最后采样'} ${formatDateTime(telemetry.sampledAt)}`)
  }
  return parts.length > 0 ? parts.join(' · ') : undefined
}

interface TelemetryInlineProps {
  telemetry?: AgentTelemetry
  online: boolean
  compact?: boolean
}

export function TelemetryInline({ telemetry, online, compact = false }: TelemetryInlineProps) {
  if (!telemetry) {
    return <span className="pane-subtitle">—</span>
  }
  const { cpuPct, memPct, diskPct } = computeMetrics(telemetry)
  if (cpuPct === undefined && memPct === undefined && diskPct === undefined) {
    return <span className="pane-subtitle">—</span>
  }

  const items: Array<{ key: string; label: string; pct: number | undefined }> = [
    { key: 'cpu', label: 'CPU', pct: cpuPct },
    { key: 'mem', label: 'MEM', pct: memPct },
    { key: 'dsk', label: 'DSK', pct: diskPct },
  ]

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
    </div>
  )
}

interface TelemetryCardProps {
  telemetry?: AgentTelemetry
  online: boolean
}

export function TelemetryCard({ telemetry, online }: TelemetryCardProps) {
  const { cpuPct, memPct, diskPct } = computeMetrics(telemetry)
  const hasAny = Boolean(telemetry && (cpuPct !== undefined || memPct !== undefined || diskPct !== undefined))

  return (
    <div className="machine-modal-section" aria-label="实时资源水位">
      <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 8, flexWrap: 'wrap' }}>
        <span className="machine-modal-section-title">实时资源水位</span>
        <span className="pane-subtitle tabular">
          {telemetry?.sampledAt
            ? `${online ? '心跳采样' : '离线前最后采样'} ${formatDateTime(telemetry.sampledAt)}`
            : online
              ? '等待下一次心跳上报'
              : '节点离线'}
        </span>
      </div>

      {hasAny && telemetry ? (
        <div className={`telemetry-grid ${online ? '' : 'is-stale'}`.trim()}>
          <div className={`telemetry-tile ${toneForPercent(cpuPct, online)}`}>
            <div className="telemetry-tile-top">
              <span className="kv-label">CPU 负载</span>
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
            <div className="telemetry-tile-meta">主机整机瞬时利用率</div>
          </div>

          <div className={`telemetry-tile ${toneForPercent(memPct, online)}`}>
            <div className="telemetry-tile-top">
              <span className="kv-label">物理内存</span>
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
      ) : (
        <div className="pane-subtitle" style={{ padding: '4px 0' }}>
          {online
            ? '当前 Agent 尚未上报实时遥测（升级至最新 Agent 后随心跳自动附带 CPU / 内存 / 磁盘水位）'
            : '节点离线且暂无历史遥测快照'}
        </div>
      )}
    </div>
  )
}
