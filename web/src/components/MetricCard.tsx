import React from 'react'

export type MetricTone = 'blue' | 'emerald' | 'amber' | 'purple'

interface MetricCardProps {
  label: string
  value: string | number
  meta: string
  tone?: MetricTone
  icon: React.ReactNode
  onClick?: () => void
}

export function MetricCard({ label, value, meta, tone = 'blue', icon, onClick }: MetricCardProps) {
  const content = (
    <>
      <div className="metric-card-top">
        <span className="metric-card-label">{label}</span>
        <div className="metric-icon-box" aria-hidden="true">{icon}</div>
      </div>
      <div className="metric-card-bottom">
        <div className="metric-card-val">{value}</div>
        <div className="metric-card-meta">{meta}</div>
      </div>
    </>
  )

  if (onClick) {
    return (
      <button type="button" className={`glass-card metric-card clickable ${tone}`} onClick={onClick}>
        {content}
      </button>
    )
  }

  return (
    <div className={`glass-card metric-card ${tone}`}>
      {content}
    </div>
  )
}
