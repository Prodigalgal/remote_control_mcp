export type StatusTone =
  | 'good'
  | 'success'
  | 'online'
  | 'warning'
  | 'amber'
  | 'paused'
  | 'danger'
  | 'failed'
  | 'error'
  | 'info'
  | 'running'
  | 'dispatching'
  | 'cyan'
  | 'purple'
  | 'muted'
  | 'offline'
  | 'queued'

interface StatusBadgeProps {
  label: string
  tone?: StatusTone
  pulse?: boolean
  className?: string
}

export function StatusBadge({ label, tone = 'muted', pulse = false, className = '' }: StatusBadgeProps) {
  return (
    <span className={`status-pill ${tone} ${className}`}>
      {pulse ? <span className="pulse-dot" aria-hidden="true" /> : <i aria-hidden="true" />}
      <span>{label}</span>
    </span>
  )
}
