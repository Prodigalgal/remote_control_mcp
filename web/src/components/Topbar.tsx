import { useEffect, useRef, useState } from 'react'
import {
  CheckIcon,
  MenuIcon,
  MoonIcon,
  RefreshCwIcon,
  SearchIcon,
  SunIcon,
  XIcon,
} from '../icons/Icons'
import { useTheme } from '../context/ThemeContext'
import { NAV_ITEMS, type PageId } from './Sidebar'

interface TopbarProps {
  currentPage: PageId
  search: string
  onSearchChange: (value: string) => void
  onOpenPalette: () => void
  onToggleMobileNav: () => void
  connectionState: 'online' | 'connecting' | 'offline' | 'idle'
  connectionLabel: string
  loading: boolean
  onRefresh: () => void
}

export function Topbar({
  currentPage,
  search,
  onSearchChange,
  onOpenPalette,
  onToggleMobileNav,
  connectionState,
  connectionLabel,
  loading,
  onRefresh,
}: TopbarProps) {
  const { themes, theme, activeTheme, setTheme, resolvedMode, toggleMode } = useTheme()
  const [themeMenuOpen, setThemeMenuOpen] = useState(false)
  const themeMenuRef = useRef<HTMLDivElement>(null)
  const currentItem = NAV_ITEMS.find((item) => item.id === currentPage) ?? NAV_ITEMS[0]

  useEffect(() => {
    if (!themeMenuOpen) return
    const handlePointerDown = (event: MouseEvent) => {
      if (themeMenuRef.current && !themeMenuRef.current.contains(event.target as Node)) {
        setThemeMenuOpen(false)
      }
    }
    const handleKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape') setThemeMenuOpen(false)
    }
    window.addEventListener('mousedown', handlePointerDown)
    window.addEventListener('keydown', handleKeyDown)
    return () => {
      window.removeEventListener('mousedown', handlePointerDown)
      window.removeEventListener('keydown', handleKeyDown)
    }
  }, [themeMenuOpen])

  const activeDot = activeTheme.preview[resolvedMode].dot

  return (
    <header className="topbar glass-shell">
      <div className="topbar-left">
        <button
          type="button"
          className="mobile-menu-trigger"
          aria-label="切换菜单"
          onClick={onToggleMobileNav}
        >
          <MenuIcon size={17} />
        </button>

        <div className="topbar-heading">
          <span className="topbar-breadcrumb">{currentItem.group}</span>
          <span className="topbar-sep" aria-hidden="true">/</span>
          <h1 className="topbar-title">{currentItem.label}</h1>
        </div>
      </div>

      <div className="topbar-right">
        <div className="search-box">
          <SearchIcon size={14} style={{ color: 'var(--text-tertiary)', flexShrink: 0 }} />
          <input
            type="search"
            aria-label="全局快速过滤"
            placeholder="过滤当前页（/）…"
            value={search}
            onChange={(event) => onSearchChange(event.target.value)}
          />
          {search ? (
            <button
              type="button"
              className="search-clear-btn"
              onClick={() => onSearchChange('')}
              aria-label="清空搜索"
            >
              <XIcon size={13} />
            </button>
          ) : (
            <button
              type="button"
              className="search-palette-trigger"
              onClick={onOpenPalette}
              aria-label="打开命令面板"
              title="打开命令面板 (⌘K / Ctrl+K)"
            >
              ⌘K
            </button>
          )}
        </div>

        <div className={`connection-pill ${connectionState}`} role="status" aria-live="polite">
          <span className="pulse-dot" aria-hidden="true" />
          <span>{connectionLabel}</span>
        </div>

        {/* Axis 1: Quick Visual Theme Picker (Liquid Glass / Swiss Minimal / Jade / Titanium) */}
        <div className="theme-popover-wrap" ref={themeMenuRef}>
          <button
            type="button"
            className="icon-btn"
            onClick={() => setThemeMenuOpen((open) => !open)}
            title={`当前视觉主题：${activeTheme.name}（点击切换风格）`}
            aria-label="切换视觉主题"
            aria-haspopup="menu"
            aria-expanded={themeMenuOpen}
          >
            <span className="theme-dot" style={{ background: activeDot }} aria-hidden="true" />
          </button>

          {themeMenuOpen && (
            <div className="theme-popover-menu" role="menu" aria-label="视觉主题菜单">
              {themes.map((item) => {
                const selected = theme === item.id
                return (
                  <button
                    key={item.id}
                    type="button"
                    role="menuitemradio"
                    aria-checked={selected}
                    className={`theme-popover-item ${selected ? 'active' : ''}`}
                    onClick={() => {
                      setTheme(item.id)
                      setThemeMenuOpen(false)
                    }}
                  >
                    <span className="theme-dot-group">
                      <span
                        className="theme-dot"
                        style={{ background: item.preview[resolvedMode].dot }}
                        aria-hidden="true"
                      />
                      <span>{item.name}</span>
                    </span>
                    <span style={{ display: 'inline-flex', alignItems: 'center', gap: 5, fontSize: 10.5, color: 'var(--text-tertiary)' }}>
                      <span>{item.materialBadge}</span>
                      {selected && <CheckIcon size={12} style={{ color: 'var(--accent-primary)' }} />}
                    </span>
                  </button>
                )
              })}
            </div>
          )}
        </div>

        {/* Axis 2: Independent Dark / Light Mode Toggle */}
        <button
          type="button"
          className="icon-btn"
          onClick={toggleMode}
          title={resolvedMode === 'dark' ? '切换为浅色模式' : '切换为深色模式'}
          aria-label={resolvedMode === 'dark' ? '切换为浅色模式' : '切换为深色模式'}
        >
          {resolvedMode === 'dark' ? <SunIcon size={15} /> : <MoonIcon size={15} />}
        </button>

        <button
          type="button"
          className="icon-btn"
          onClick={onRefresh}
          disabled={loading}
          title="刷新数据与版本目录"
          aria-label="刷新数据"
        >
          <RefreshCwIcon size={15} className={loading ? 'is-spinning' : ''} />
        </button>
      </div>
    </header>
  )
}
