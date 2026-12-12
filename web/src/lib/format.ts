import type { StatusTone } from '../components/StatusBadge'

/** Format byte sizes compactly with tabular readability. */
export function formatBytes(bytes: number): string {
  if (!Number.isFinite(bytes) || bytes < 0) return '0 B'
  if (bytes < 1024) return `${Math.round(bytes)} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`
  if (bytes < 1024 * 1024 * 1024) return `${(bytes / 1024 / 1024).toFixed(1)} MB`
  return `${(bytes / 1024 / 1024 / 1024).toFixed(2)} GB`
}

export function formatTime(iso?: string): string {
  if (!iso) return '—'
  const date = new Date(iso)
  if (Number.isNaN(date.getTime())) return '—'
  return date.toLocaleTimeString('zh-CN', { hour12: false })
}

export function formatDateTime(iso?: string): string {
  if (!iso) return '—'
  const date = new Date(iso)
  if (Number.isNaN(date.getTime())) return '—'
  return date.toLocaleString('zh-CN', { hour12: false })
}

export function formatDate(iso?: string): string {
  if (!iso) return '—'
  const date = new Date(iso)
  if (Number.isNaN(date.getTime())) return '—'
  return date.toLocaleDateString('zh-CN')
}

export function isTaskTerminal(status: string): boolean {
  return ['completed', 'failed', 'canceled', 'succeeded'].includes(status)
}

export function isTaskActive(status: string): boolean {
  return ['queued', 'dispatching', 'running', 'cancel_requested'].includes(status)
}

export function getTaskTone(status: string): StatusTone {
  if (status === 'completed' || status === 'succeeded') return 'good'
  if (status === 'failed') return 'danger'
  if (isTaskActive(status)) return 'info'
  return 'muted'
}

export function getTaskStatusLabel(status: string): string {
  const map: Record<string, string> = {
    queued: '排队中',
    dispatching: '派发中',
    running: '运行中',
    cancel_requested: '取消中',
    completed: '已完成',
    succeeded: '已成功',
    failed: '失败',
    canceled: '已取消',
  }
  return map[status] ?? status
}

export function getArtifactTone(status: string): StatusTone {
  const s = status.toLowerCase()
  if (s === 'completed' || s === 'succeeded' || s === 'ready') return 'good'
  if (s === 'failed' || s === 'error') return 'danger'
  if (s === 'transferring' || s === 'in_progress' || s === 'running') return 'info'
  if (s === 'pending' || s === 'queued') return 'warning'
  return 'muted'
}

export function getUpgradeTone(status: string): StatusTone {
  if (status === 'completed') return 'good'
  if (status === 'failed') return 'danger'
  if (status === 'paused') return 'warning'
  if (status === 'running') return 'info'
  return 'muted'
}

export function getUpgradeStatusLabel(status: string): string {
  const map: Record<string, string> = {
    running: '进行中',
    paused: '首批失败 · 已暂停',
    completed: '已验证完成',
    canceled: '已取消',
    failed: '失败',
    deferred: '离线待补更',
    pending: '待执行',
    offered: '已派发',
    downloading: '下载中',
    installing: '安装中',
    verifying: '核验中',
    retrying: '等待重试',
    'already-current': '已是目标版本',
  }
  return map[status] ?? status
}

export function getComponentLabel(component: string): string {
  const map: Record<string, string> = {
    'agent-updater': '升级器',
    'desktop-companion': '桌面',
    'browser-agent': '浏览器',
  }
  return map[component] ?? component
}
