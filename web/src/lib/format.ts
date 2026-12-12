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

export type AuditDomain = 'task' | 'credential' | 'upgrade' | 'config'

export interface AuditBehaviorMeta {
  domain: AuditDomain
  category: string
  tone: StatusTone
  accentColor: string
}

/** Classifies audit event behaviors so different operations get distinct visual colors. */
export function getAuditBehaviorMeta(eventType: string): AuditBehaviorMeta {
  const type = eventType.toLowerCase()

  if (type === 'oauth.client.delete' || (type.startsWith('oauth.') && type.includes('delete'))) {
    return { domain: 'credential', category: 'OAuth 删除', tone: 'danger', accentColor: 'var(--accent-rose)' }
  }
  if (type === 'oauth.gemini.disable' || (type.startsWith('oauth.') && type.includes('disable'))) {
    return { domain: 'credential', category: 'OAuth 停用', tone: 'danger', accentColor: 'var(--accent-rose)' }
  }
  if (type === 'oauth.client.rotate' || (type.startsWith('oauth.') && type.includes('rotate'))) {
    return { domain: 'credential', category: 'OAuth 轮换', tone: 'warning', accentColor: 'var(--accent-amber)' }
  }
  if (type === 'oauth.gemini.configure' || type.startsWith('oauth.')) {
    return { domain: 'credential', category: 'OAuth 配置', tone: 'cyan', accentColor: 'var(--accent-cyan)' }
  }
  if (type.includes('revoke')) {
    return { domain: 'credential', category: '凭证撤销', tone: 'danger', accentColor: 'var(--accent-rose)' }
  }
  if (type.startsWith('mcp-token') || type.startsWith('mcp.token') || type.startsWith('enrollment') || type.startsWith('auth')) {
    return { domain: 'credential', category: '凭证签发', tone: 'good', accentColor: 'var(--accent-emerald)' }
  }
  if (type === 'task.cancel' || type.includes('.cancel')) {
    return { domain: 'task', category: '任务取消', tone: 'warning', accentColor: 'var(--accent-amber)' }
  }
  if (type.includes('artifact') || type.includes('file')) {
    return { domain: 'task', category: '工件流转', tone: 'cyan', accentColor: 'var(--accent-cyan)' }
  }
  if (type.startsWith('task.')) {
    return { domain: 'task', category: '任务执行', tone: 'info', accentColor: 'var(--accent-primary)' }
  }
  if (type.startsWith('upgrade.')) {
    return { domain: 'upgrade', category: '升级编排', tone: 'purple', accentColor: 'var(--accent-purple)' }
  }
  if (type.includes('rollback') || type.includes('gc') || type.includes('purge')) {
    return { domain: 'config', category: '治理 / 回滚', tone: 'warning', accentColor: 'var(--accent-amber)' }
  }
  if (type.startsWith('agent.config') || type.startsWith('agent.metadata') || type.startsWith('config.')) {
    return { domain: 'config', category: '配置变更', tone: 'cyan', accentColor: 'var(--accent-cyan)' }
  }
  return { domain: 'config', category: '系统事件', tone: 'muted', accentColor: 'var(--text-tertiary)' }
}

/** Maps real Java Center audit outcomes (accepted/completed/running/paused/failed/...) accurately. */
export function getAuditOutcomeMeta(outcome?: string): { tone: StatusTone; label: string } {
  const value = (outcome ?? '').trim().toLowerCase()
  if (!value) return { tone: 'muted', label: '已记录' }

  const positive: Record<string, string> = {
    accepted: '已接受',
    completed: '已完成',
    succeeded: '已成功',
    success: '成功',
    allow: '已允许',
    allowed: '已允许',
    ok: '正常',
    verified: '已核验',
    'already-current': '已是最新',
    executed: '已执行',
  }
  if (value in positive) return { tone: 'good', label: positive[value] }

  const inProgress: Record<string, string> = {
    running: '运行中',
    queued: '排队中',
    dispatching: '派发中',
    downloading: '下载中',
    installing: '安装中',
    verifying: '核验中',
    offered: '已派发',
    pending: '待执行',
    in_progress: '进行中',
    started: '已启动',
  }
  if (value in inProgress) return { tone: 'info', label: inProgress[value] }

  const warning: Record<string, string> = {
    paused: '已暂停',
    retrying: '重试中',
    deferred: '待补更',
    cancel_requested: '取消中',
    canceled: '已取消',
    cancelled: '已取消',
    not_found: '未找到',
    skipped: '已跳过',
    partial: '部分完成',
  }
  if (value in warning) return { tone: 'warning', label: warning[value] }

  const failure: Record<string, string> = {
    failed: '失败',
    error: '错误',
    denied: '已拒绝',
    rejected: '已驳回',
    forbidden: '无权限',
    unauthorized: '未授权',
    expired: '已过期',
    revoked: '已撤销',
  }
  if (value in failure) return { tone: 'danger', label: failure[value] }

  return { tone: 'muted', label: outcome ?? value }
}

export function getAuditRiskMeta(risk?: string): { tone: StatusTone; label: string } {
  const value = (risk ?? '').trim().toLowerCase()
  if (value === 'critical') return { tone: 'danger', label: '严重' }
  if (value === 'high') return { tone: 'danger', label: '高危' }
  if (value === 'medium') return { tone: 'warning', label: '中危' }
  if (value === 'low') return { tone: 'cyan', label: '低危' }
  return { tone: 'muted', label: risk || '常规' }
}
