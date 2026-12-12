import { useEffect, useRef, type ReactNode } from 'react'
import { XIcon } from '../icons/Icons'

interface GlassDialogProps {
  open: boolean
  title: string
  subtitle?: string
  wide?: boolean
  busy?: boolean
  onClose: () => void
  children: ReactNode
  footer?: ReactNode
}

/** Accessible native <dialog> Liquid Glass sheet with Escape handling and backdrop click dismiss. */
export function GlassDialog({
  open,
  title,
  subtitle,
  wide = false,
  busy = false,
  onClose,
  children,
  footer,
}: GlassDialogProps) {
  const ref = useRef<HTMLDialogElement>(null)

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
      className={`glass-dialog ${wide ? 'wide' : ''}`}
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
          <div style={{ minWidth: 0 }}>
            <h3>{title}</h3>
            {subtitle && <div className="pane-subtitle" style={{ marginTop: 2 }}>{subtitle}</div>}
          </div>
          <button
            type="button"
            className="icon-btn"
            aria-label="关闭窗口"
            disabled={busy}
            onClick={onClose}
          >
            <XIcon size={15} aria-hidden="true" />
          </button>
        </header>
        <div className="glass-dialog-body">{children}</div>
        {footer && <footer className="glass-dialog-footer">{footer}</footer>}
      </div>
    </dialog>
  )
}
