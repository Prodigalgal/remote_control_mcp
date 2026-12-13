import { useEffect, useId, useMemo, useState } from 'react'
import { RefreshCwIcon } from '../icons/Icons'
import {
  getMachineTelemetryHistory,
  type AgentTelemetry,
  type TelemetryHistoryPoint,
} from '../api'
import { formatDateTime } from '../lib/format'

type TrendMetric = 'rss' | 'rtt' | 'host' | 'gc'
type TrendHours = 1 | 6 | 24

interface TelemetryTrendChartProps {
  machineId: string
  token: string
  liveTelemetry?: AgentTelemetry
  telemetryEnabled?: boolean
}

interface SeriesPoint {
  ts: string
  primary?: number
  secondary?: number
  extra?: string
  isLive?: boolean
}

const CHART_W = 640
const CHART_H = 152
const PAD_L = 44
const PAD_R = 14
const PAD_T = 14
const PAD_B = 26

function formatClockShort(iso: string): string {
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return ''
  return `${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}`
}

function round1(value: number): number {
  return Math.round(value * 10) / 10
}

function buildPolyline(coords: Array<{ x: number; y: number }>): string {
  return coords.map((pt) => `${pt.x.toFixed(1)},${pt.y.toFixed(1)}`).join(' ')
}

function buildAreaPath(coords: Array<{ x: number; y: number }>, baselineY: number): string {
  if (coords.length < 2) return ''
  const first = coords[0]
  const last = coords[coords.length - 1]
  const line = coords.map((pt, idx) => `${idx === 0 ? 'M' : 'L'} ${pt.x.toFixed(1)} ${pt.y.toFixed(1)}`).join(' ')
  return `${line} L ${last.x.toFixed(1)} ${baselineY.toFixed(1)} L ${first.x.toFixed(1)} ${baselineY.toFixed(1)} Z`
}

export function TelemetryTrendChart({
  machineId,
  token,
  liveTelemetry,
  telemetryEnabled,
}: TelemetryTrendChartProps) {
  const gradientId = useId().replace(/:/g, '')
  const [hours, setHours] = useState<TrendHours>(24)
  const [metric, setMetric] = useState<TrendMetric>('rss')
  const [points, setPoints] = useState<TelemetryHistoryPoint[]>([])
  const [loading, setLoading] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const [hoverIdx, setHoverIdx] = useState<number | null>(null)
  const [reloadTick, setReloadTick] = useState(0)

  useEffect(() => {
    if (!machineId || !token.trim() || telemetryEnabled === false) {
      setPoints([])
      setError(null)
      return
    }
    let cancelled = false
    setLoading(true)
    setError(null)
    getMachineTelemetryHistory(token, machineId, hours)
      .then((res) => {
        if (!cancelled) setPoints(res.points)
      })
      .catch((err) => {
        if (!cancelled) {
          setError(err instanceof Error ? err.message : '加载遥测趋势失败')
        }
      })
      .finally(() => {
        if (!cancelled) setLoading(false)
      })
    return () => {
      cancelled = true
    }
  }, [machineId, token, hours, telemetryEnabled, reloadTick])

  const mergedPoints = useMemo(() => {
    const list: Array<TelemetryHistoryPoint & { isLive?: boolean }> = [...points]
    if (liveTelemetry?.sampledAt) {
      const lastTs = list.length > 0 ? Date.parse(list[list.length - 1].sampledAt) : 0
      const liveTs = Date.parse(liveTelemetry.sampledAt)
      if (!Number.isNaN(liveTs) && (list.length === 0 || liveTs - lastTs > 60_000)) {
        list.push({
          bucketAt: liveTelemetry.sampledAt,
          sampledAt: liveTelemetry.sampledAt,
          cpuPercent: liveTelemetry.cpuPercent,
          memoryUsedBytes: liveTelemetry.memoryUsedBytes,
          memoryTotalBytes: liveTelemetry.memoryTotalBytes,
          agentRssBytes: liveTelemetry.agentRssBytes,
          agentHeapUsedBytes: liveTelemetry.agentHeapUsedBytes,
          agentCpuPercent: liveTelemetry.agentCpuPercent,
          agentThreads: liveTelemetry.agentThreads,
          hostLoad1m: liveTelemetry.hostLoad1m,
          pollRttMs: liveTelemetry.pollRttMs,
          gcCount: liveTelemetry.gcCount,
          gcTimeMs: liveTelemetry.gcTimeMs,
          wakeTransport: liveTelemetry.wakeTransport,
          isLive: true,
        })
      }
    }
    return list
  }, [points, liveTelemetry])

  const series = useMemo<SeriesPoint[]>(() => {
    if (metric === 'rss') {
      return mergedPoints.map((pt) => ({
        ts: pt.sampledAt || pt.bucketAt,
        primary: pt.agentRssBytes !== undefined ? round1(pt.agentRssBytes / (1024 * 1024)) : undefined,
        secondary: pt.agentHeapUsedBytes !== undefined ? round1(pt.agentHeapUsedBytes / (1024 * 1024)) : undefined,
        extra: pt.agentThreads !== undefined ? `${pt.agentThreads} 线程` : undefined,
        isLive: pt.isLive,
      }))
    }
    if (metric === 'rtt') {
      return mergedPoints.map((pt) => ({
        ts: pt.sampledAt || pt.bucketAt,
        primary: pt.pollRttMs,
        extra: pt.wakeTransport === 'websocket' ? 'WebSocket' : pt.wakeTransport ? 'Long-Poll' : undefined,
        isLive: pt.isLive,
      }))
    }
    if (metric === 'host') {
      return mergedPoints.map((pt) => {
        const memPct = (
          pt.memoryUsedBytes !== undefined
          && pt.memoryTotalBytes !== undefined
          && pt.memoryTotalBytes > 0
        )
          ? round1((pt.memoryUsedBytes / pt.memoryTotalBytes) * 100)
          : undefined
        return {
          ts: pt.sampledAt || pt.bucketAt,
          primary: pt.cpuPercent !== undefined ? round1(pt.cpuPercent) : undefined,
          secondary: memPct,
          extra: pt.hostLoad1m !== undefined ? `load1m ${pt.hostLoad1m.toFixed(2)}` : undefined,
          isLive: pt.isLive,
        }
      })
    }
    // metric === 'gc': compute per-bucket GC pause delta (handles Agent restart counter reset)
    return mergedPoints.map((pt, idx) => {
      if (idx === 0) {
        return {
          ts: pt.sampledAt || pt.bucketAt,
          primary: 0,
          secondary: 0,
          extra: pt.gcCount !== undefined ? `累计 ${pt.gcCount} 次` : undefined,
          isLive: pt.isLive,
        }
      }
      const prev = mergedPoints[idx - 1]
      const deltaMs = (pt.gcTimeMs !== undefined && prev.gcTimeMs !== undefined)
        ? (pt.gcTimeMs >= prev.gcTimeMs ? pt.gcTimeMs - prev.gcTimeMs : pt.gcTimeMs)
        : undefined
      const deltaCount = (pt.gcCount !== undefined && prev.gcCount !== undefined)
        ? (pt.gcCount >= prev.gcCount ? pt.gcCount - prev.gcCount : pt.gcCount)
        : undefined
      return {
        ts: pt.sampledAt || pt.bucketAt,
        primary: deltaMs,
        secondary: deltaCount,
        extra: deltaCount !== undefined ? `+${deltaCount} 次` : undefined,
        isLive: pt.isLive,
      }
    })
  }, [mergedPoints, metric])

  const validPrimary = useMemo(
    () => series.map((item) => item.primary).filter((v): v is number => v !== undefined && Number.isFinite(v)),
    [series],
  )

  const summary = useMemo(() => {
    if (validPrimary.length === 0) return null
    const min = Math.min(...validPrimary)
    const max = Math.max(...validPrimary)
    const sum = validPrimary.reduce((acc, v) => acc + v, 0)
    const avg = sum / validPrimary.length
    const latest = validPrimary[validPrimary.length - 1]
    const totalGcCount = metric === 'gc'
      ? series.reduce((acc, item) => acc + (item.secondary ?? 0), 0)
      : undefined
    return { min, max, avg, latest, sum, totalGcCount }
  }, [validPrimary, metric, series])

  const meta = useMemo(() => {
    switch (metric) {
      case 'rss':
        return {
          label: 'Agent RSS',
          secondaryLabel: '活跃堆',
          unit: 'MiB',
          color: 'var(--accent-primary)',
          secondaryColor: 'var(--accent-emerald)',
          minFloor: 0,
          fixedMax: undefined as number | undefined,
        }
      case 'rtt':
        return {
          label: 'Poll RTT',
          secondaryLabel: '',
          unit: 'ms',
          color: 'var(--accent-amber)',
          secondaryColor: '',
          minFloor: 0,
          fixedMax: undefined as number | undefined,
        }
      case 'host':
        return {
          label: '宿主机 CPU',
          secondaryLabel: '宿主机内存',
          unit: '%',
          color: 'var(--accent-primary)',
          secondaryColor: 'var(--accent-emerald)',
          minFloor: 0,
          fixedMax: 100 as number | undefined,
        }
      case 'gc':
        return {
          label: '桶内 GC 停顿',
          secondaryLabel: 'GC 次数',
          unit: 'ms',
          color: 'var(--accent-rose)',
          secondaryColor: 'var(--accent-amber)',
          minFloor: 0,
          fixedMax: undefined as number | undefined,
        }
    }
  }, [metric])

  const plotW = CHART_W - PAD_L - PAD_R
  const plotH = CHART_H - PAD_T - PAD_B
  const baselineY = PAD_T + plotH

  const yBounds = useMemo(() => {
    if (meta.fixedMax !== undefined) return { min: 0, max: meta.fixedMax }
    const allVals: number[] = []
    for (const pt of series) {
      if (pt.primary !== undefined) allVals.push(pt.primary)
      if (metric === 'rss' && pt.secondary !== undefined) allVals.push(pt.secondary)
    }
    if (allVals.length === 0) return { min: 0, max: 100 }
    const rawMax = Math.max(...allVals)
    const max = rawMax <= 0 ? 10 : Math.ceil(rawMax * 1.18)
    return { min: meta.minFloor, max }
  }, [series, meta, metric])

  const coords = useMemo(() => {
    const count = series.length
    const toX = (idx: number) => (count <= 1 ? PAD_L + plotW / 2 : PAD_L + (idx / (count - 1)) * plotW)
    const span = Math.max(1, yBounds.max - yBounds.min)
    const toY = (val: number) => PAD_T + plotH - ((val - yBounds.min) / span) * plotH

    const primaryCoords: Array<{ x: number; y: number; idx: number }> = []
    const secondaryCoords: Array<{ x: number; y: number; idx: number }> = []
    series.forEach((pt, idx) => {
      const x = toX(idx)
      if (pt.primary !== undefined) primaryCoords.push({ x, y: toY(pt.primary), idx })
      if (pt.secondary !== undefined && (metric === 'rss' || metric === 'host')) {
        secondaryCoords.push({ x, y: toY(pt.secondary), idx })
      }
    })
    return { primaryCoords, secondaryCoords, toX, toY }
  }, [series, yBounds, plotW, plotH, metric])

  const hovered = hoverIdx !== null && hoverIdx >= 0 && hoverIdx < series.length ? series[hoverIdx] : null
  const hoveredPrimaryCoord = hoverIdx !== null
    ? coords.primaryCoords.find((c) => c.idx === hoverIdx) ?? null
    : null

  const formatVal = (val: number | undefined) => {
    if (val === undefined || !Number.isFinite(val)) return '—'
    if (meta.unit === 'ms') return `${Math.round(val)} ms`
    if (meta.unit === '%') return `${val.toFixed(1)}%`
    return `${val.toFixed(1)} ${meta.unit}`
  }

  if (telemetryEnabled === false) {
    return null
  }

  return (
    <div className="machine-modal-section trend-card" aria-label="遥测趋势图表">
      <div className="trend-card-head">
        <div className="trend-head-left">
          <span className="machine-modal-section-title">历史遥测趋势</span>
          <span className="pane-subtitle tabular">
            5m 降采样 · {points.length} 历史点
          </span>
        </div>

        <div className="trend-controls">
          <div className="segmented-group" role="tablist" aria-label="趋势指标切换">
            {([
              { id: 'rss', label: 'Agent RSS' },
              { id: 'rtt', label: 'Poll RTT' },
              { id: 'host', label: '宿主机 CPU/内存' },
              { id: 'gc', label: 'GC 停顿' },
            ] as Array<{ id: TrendMetric; label: string }>).map((item) => (
              <button
                key={item.id}
                type="button"
                role="tab"
                aria-selected={metric === item.id}
                className={`segmented-btn ${metric === item.id ? 'active' : ''}`}
                onClick={() => {
                  setMetric(item.id)
                  setHoverIdx(null)
                }}
              >
                {item.label}
              </button>
            ))}
          </div>

          <div className="segmented-group" role="group" aria-label="趋势时间范围">
            {([1, 6, 24] as TrendHours[]).map((h) => (
              <button
                key={h}
                type="button"
                aria-pressed={hours === h}
                className={`segmented-btn ${hours === h ? 'active' : ''}`}
                onClick={() => setHours(h)}
              >
                {h}h
              </button>
            ))}
          </div>

          <button
            type="button"
            className="btn btn-ghost btn-xs"
            disabled={loading}
            onClick={() => setReloadTick((v) => v + 1)}
            title="刷新趋势采样"
            aria-label="刷新趋势采样"
          >
            <RefreshCwIcon size={11} />
          </button>
        </div>
      </div>

      {error ? (
        <div className="pane-subtitle" style={{ color: 'var(--accent-rose)', padding: '6px 0' }}>
          {error}
        </div>
      ) : series.length === 0 ? (
        <div className="pane-subtitle" style={{ padding: '10px 0' }}>
          {loading ? '正在加载趋势数据…' : '暂无历史采样点；Center 每 5 分钟自动落盘 1 个降采样桶，稍后即可查看曲线。'}
        </div>
      ) : (
        <>
          <div
            className="trend-svg-wrap"
            onMouseLeave={() => setHoverIdx(null)}
          >
            {hovered && (
              <div className="trend-hover-bar tabular">
                <span className="trend-hover-time">
                  {formatDateTime(hovered.ts)}{hovered.isLive ? ' · 实时' : ''}
                </span>
                <span style={{ color: meta.color, fontWeight: 600 }}>
                  {meta.label} {formatVal(hovered.primary)}
                </span>
                {meta.secondaryLabel && hovered.secondary !== undefined && (
                  <span style={{ color: meta.secondaryColor }}>
                    {meta.secondaryLabel}{' '}
                    {metric === 'gc' ? `${Math.round(hovered.secondary)} 次` : formatVal(hovered.secondary)}
                  </span>
                )}
                {hovered.extra && <span className="pane-subtitle">{hovered.extra}</span>}
              </div>
            )}

            <svg
              className="trend-svg"
              viewBox={`0 0 ${CHART_W} ${CHART_H}`}
              role="img"
              aria-label={`${meta.label} ${hours}小时趋势图`}
              onMouseMove={(event) => {
                if (series.length === 0) return
                const rect = event.currentTarget.getBoundingClientRect()
                if (rect.width <= 0) return
                const relX = ((event.clientX - rect.left) / rect.width) * CHART_W
                const ratio = Math.max(0, Math.min(1, (relX - PAD_L) / plotW))
                const nearest = Math.round(ratio * Math.max(0, series.length - 1))
                setHoverIdx(nearest)
              }}
            >
              <defs>
                <linearGradient id={`trend-fill-${gradientId}`} x1="0" y1="0" x2="0" y2="1">
                  <stop offset="0%" stopColor={meta.color} stopOpacity="0.28" />
                  <stop offset="100%" stopColor={meta.color} stopOpacity="0.02" />
                </linearGradient>
              </defs>

              {[0, 0.5, 1].map((frac) => {
                const y = PAD_T + plotH * (1 - frac)
                const val = yBounds.min + (yBounds.max - yBounds.min) * frac
                const label = meta.unit === '%' ? `${Math.round(val)}%`
                  : meta.unit === 'ms' ? `${Math.round(val)}`
                    : `${round1(val)}`
                return (
                  <g key={frac}>
                    <line
                      x1={PAD_L}
                      y1={y}
                      x2={CHART_W - PAD_R}
                      y2={y}
                      className="trend-grid-line"
                    />
                    <text x={PAD_L - 6} y={y + 3} textAnchor="end" className="trend-axis-label">
                      {label}
                    </text>
                  </g>
                )
              })}

              {coords.primaryCoords.length >= 2 && (
                <path
                  d={buildAreaPath(coords.primaryCoords, baselineY)}
                  fill={`url(#trend-fill-${gradientId})`}
                />
              )}

              {coords.secondaryCoords.length >= 2 && (
                <polyline
                  points={buildPolyline(coords.secondaryCoords)}
                  fill="none"
                  stroke={meta.secondaryColor}
                  strokeWidth="1.5"
                  strokeDasharray="4 3"
                  strokeLinecap="round"
                  strokeLinejoin="round"
                />
              )}

              {coords.primaryCoords.length >= 2 ? (
                <polyline
                  points={buildPolyline(coords.primaryCoords)}
                  fill="none"
                  stroke={meta.color}
                  strokeWidth="2"
                  strokeLinecap="round"
                  strokeLinejoin="round"
                />
              ) : coords.primaryCoords.length === 1 ? (
                <circle
                  cx={coords.primaryCoords[0].x}
                  cy={coords.primaryCoords[0].y}
                  r="4"
                  fill={meta.color}
                />
              ) : null}

              {hoveredPrimaryCoord && (
                <g>
                  <line
                    x1={hoveredPrimaryCoord.x}
                    y1={PAD_T}
                    x2={hoveredPrimaryCoord.x}
                    y2={baselineY}
                    className="trend-crosshair"
                  />
                  <circle
                    cx={hoveredPrimaryCoord.x}
                    cy={hoveredPrimaryCoord.y}
                    r="4"
                    fill={meta.color}
                    stroke="var(--glass-bg-elevated)"
                    strokeWidth="2"
                  />
                </g>
              )}

              {/* X-axis labels */}
              {series.length >= 1 && (
                <>
                  <text x={PAD_L} y={CHART_H - 6} textAnchor="start" className="trend-axis-label">
                    {formatClockShort(series[0].ts)}
                  </text>
                  {series.length >= 3 && (
                    <text x={PAD_L + plotW / 2} y={CHART_H - 6} textAnchor="middle" className="trend-axis-label">
                      {formatClockShort(series[Math.floor(series.length / 2)].ts)}
                    </text>
                  )}
                  {series.length >= 2 && (
                    <text x={CHART_W - PAD_R} y={CHART_H - 6} textAnchor="end" className="trend-axis-label">
                      {formatClockShort(series[series.length - 1].ts)}
                    </text>
                  )}
                </>
              )}
            </svg>
          </div>

          {summary && (
            <div className="trend-stat-strip tabular">
              {metric === 'gc' ? (
                <>
                  <div className="trend-stat-cell">
                    <span className="kv-label">窗口内 GC 次数</span>
                    <strong>{summary.totalGcCount ?? 0} 次</strong>
                  </div>
                  <div className="trend-stat-cell">
                    <span className="kv-label">窗口累计停顿</span>
                    <strong>{Math.round(summary.sum)} ms</strong>
                  </div>
                  <div className="trend-stat-cell">
                    <span className="kv-label">单次平均停顿</span>
                    <strong>
                      {summary.totalGcCount && summary.totalGcCount > 0
                        ? `${(summary.sum / summary.totalGcCount).toFixed(1)} ms`
                        : '0 ms'}
                    </strong>
                  </div>
                  <div className="trend-stat-cell">
                    <span className="kv-label">单桶峰值停顿</span>
                    <strong>{Math.round(summary.max)} ms</strong>
                  </div>
                </>
              ) : (
                <>
                  <div className="trend-stat-cell">
                    <span className="kv-label">当前</span>
                    <strong>{formatVal(summary.latest)}</strong>
                  </div>
                  <div className="trend-stat-cell">
                    <span className="kv-label">最小</span>
                    <strong>{formatVal(summary.min)}</strong>
                  </div>
                  <div className="trend-stat-cell">
                    <span className="kv-label">平均</span>
                    <strong>{formatVal(summary.avg)}</strong>
                  </div>
                  <div className="trend-stat-cell">
                    <span className="kv-label">峰值</span>
                    <strong>{formatVal(summary.max)}</strong>
                  </div>
                </>
              )}
            </div>
          )}
        </>
      )}
    </div>
  )
}
