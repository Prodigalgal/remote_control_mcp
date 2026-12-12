import {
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
  const { resolvedTheme, toggleTheme } = useTheme()
  const currentItem = NAV_ITEMS.find((item) => item.id === currentPage) ?? NAV_ITEMS[0]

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

        <button
          type="button"
          className="icon-btn"
          onClick={toggleTheme}
          title={resolvedTheme === 'dark' ? '切换浅色凝霜液态玻璃' : '切换深色琉璃液态玻璃'}
          aria-label={resolvedTheme === 'dark' ? '切换浅色凝霜主题' : '切换深色琉璃主题'}
        >
          {resolvedTheme === 'dark' ? <SunIcon size={15} /> : <MoonIcon size={15} />}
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
