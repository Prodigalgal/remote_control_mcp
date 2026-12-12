import { useEffect, useRef, type ReactNode } from 'react'
import { XIcon } from '../icons/Icons'

export type GlassDialogSize = 'md' | 'wide' | 'xl'

interface GlassDialogProps {
  open: boolean
  title: string
  subtitle?: string
  wide?: boolean
  size?: GlassDialogSize
  fillBody?: boolean
  busy?: boolean
  headerExtra?: ReactNode
  tabs?: ReactNode
  onClose: () => void
  children: ReactNode
  footer?: ReactNode
}

/** Accessible native <dialog> Liquid Glass sheet with Escape handling, optional tab bar, and backdrop click dismiss. */
export function GlassDialog({
  open,
  title,
  subtitle,
  wide = false,
  size,
  fillBody = false,
  busy = false,
  headerExtra,
  tabs,
  onClose,
  children,
  footer,
}: GlassDialogProps) {
  const ref = useRef<HTMLDialogElement>(null)
  const resolvedSize: GlassDialogSize = size ?? (wide ? 'wide' : 'md')

  useEffect(() => {
    const el = ref.current
    if (!el) return
    if (open && !el.open) {
      el.showModal()
    } else if (!open && el.open) {
      el.close()
    }
  }, [open])

  if (!open) return null

  return (
    <dialog
      ref={ref}
      className={`glass-dialog ${resolvedSize !== 'md' ? resolvedSize : ''} ${fillBody ? 'fill-body' : ''}`.trim()}
      onCancel={(event) => {
        if (busy) event.preventDefault()
        else onClose()
      }}
      onClick={(event) => {
        if (!busy && event.target === ref.current) onClose()
      }}
    >
      <div className="glass-dialog-inner">
        <header className="glass-dialog-header">
          <div style={{ minWidth: 0, flex: 1 }}>
            <h3>{title}</h3>
            {subtitle && <div className="pane-subtitle" style={{ marginTop: 2 }}>{subtitle}</div>}
          </div>
          <div className="glass-dialog-header-right">
            {headerExtra}
            <button
              type="button"
              className="icon-btn"
              aria-label="关闭窗口"
              disabled={busy}
              onClick={onClose}
            >
              <XIcon size={15} aria-hidden="true" />
            </button>
          </div>
        </header>
        {tabs && <div className="glass-dialog-tabs">{tabs}</div>}
        <div className={`glass-dialog-body ${fillBody ? 'fill' : ''}`.trim()}>{children}</div>
        {footer && <footer className="glass-dialog-footer">{footer}</footer>}
      </div>
    </dialog>
  )
}
