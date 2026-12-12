import React from 'react'
import {
  FileCodeIcon,
  HomeIcon,
  KeyIcon,
  LockIcon,
  RocketIcon,
  ServerIcon,
  SettingsIcon,
  ShieldIcon,
  TerminalIcon,
} from '../icons/Icons'

export type PageId =
  | 'overview'
  | 'machines'
  | 'tasks'
  | 'artifacts'
  | 'audit'
  | 'enrollment'
  | 'access'
  | 'upgrades'
  | 'settings'

export interface NavItem {
  id: PageId
  label: string
  group: string
  icon: (props: { size?: number }) => React.JSX.Element
}

export const NAV_ITEMS: NavItem[] = [
  { id: 'overview', label: '总览', group: '工作台', icon: HomeIcon },
  { id: 'machines', label: '机器', group: '节点与运维', icon: ServerIcon },
  { id: 'upgrades', label: '更新', group: '节点与运维', icon: RocketIcon },
  { id: 'enrollment', label: '添加机器', group: '节点与运维', icon: KeyIcon },
  { id: 'tasks', label: '任务记录', group: '执行与文件', icon: TerminalIcon },
  { id: 'artifacts', label: '文件与工件', group: '执行与文件', icon: FileCodeIcon },
  { id: 'access', label: '连接凭证', group: '安全与系统', icon: LockIcon },
  { id: 'audit', label: '审计日志', group: '安全与系统', icon: ShieldIcon },
  { id: 'settings', label: '系统设置', group: '安全与系统', icon: SettingsIcon },
]

export interface SidebarBadges {
  machinesOnline?: number
  machinesTotal?: number
  activeTasks?: number
  activeUpgrades?: number
}

interface SidebarProps {
  currentPage: PageId
  onNavigate: (page: PageId) => void
  onOpenPalette: () => void
  isOpen: boolean
  onCloseMobile: () => void
  connectionState: 'online' | 'connecting' | 'offline' | 'idle'
  connectionLabel: string
  badges?: SidebarBadges
}

export function Sidebar({
  currentPage,
  onNavigate,
  onOpenPalette,
  isOpen,
  onCloseMobile,
  connectionState,
  connectionLabel,
  badges,
}: SidebarProps) {
  const groups = Array.from(new Set(NAV_ITEMS.map((item) => item.group)))

  const renderBadge = (id: PageId) => {
    if (!badges) return null
    if (id === 'machines' && badges.machinesTotal != null && badges.machinesTotal > 0) {
      return (
        <span className="nav-item-badge tabular" aria-hidden="true">
          {badges.machinesOnline ?? 0}/{badges.machinesTotal}
        </span>
      )
    }
    if (id === 'tasks' && badges.activeTasks != null && badges.activeTasks > 0) {
      return (
        <span className="nav-item-badge live tabular" aria-hidden="true">
          {badges.activeTasks}
        </span>
      )
    }
    if (id === 'upgrades' && badges.activeUpgrades != null && badges.activeUpgrades > 0) {
      return (
        <span className="nav-item-badge live tabular" aria-hidden="true">
          {badges.activeUpgrades}
        </span>
      )
    }
    return null
  }

  return (
    <>
      {isOpen && (
        <button
          type="button"
          className="mobile-scrim"
          aria-label="关闭侧边栏"
          onClick={onCloseMobile}
        />
      )}

      <aside className={`sidebar glass-shell ${isOpen ? 'open' : ''}`}>
        <div className="brand-header">
          <div className="brand-logo-wrap" aria-hidden="true">
            RC
          </div>
          <div className="brand-title-wrap">
            <strong>Remote Control</strong>
            <span>MCP Control Center</span>
          </div>
        </div>

        <nav className="sidebar-nav" aria-label="主导航">
          {groups.map((group) => {
            const items = NAV_ITEMS.filter((item) => item.group === group)
            return (
              <div key={group} className="nav-group">
                <div className="nav-group-title">{group}</div>
                <div className="nav-group-items">
                  {items.map((item) => {
                    const isActive = item.id === currentPage
                    const IconComponent = item.icon
                    return (
                      <button
                        key={item.id}
                        type="button"
                        className={`nav-item-btn ${isActive ? 'active' : ''}`}
                        aria-label={item.label}
                        onClick={() => {
                          onNavigate(item.id)
                          onCloseMobile()
                        }}
                        aria-current={isActive ? 'page' : undefined}
                      >
                        <span className="nav-item-icon" aria-hidden="true">
                          <IconComponent size={16} />
                        </span>
                        <span className="nav-item-label">{item.label}</span>
                        {renderBadge(item.id)}
                      </button>
                    )
                  })}
                </div>
              </div>
            )
          })}
        </nav>

        <div className="sidebar-footer">
          <div className="connection-indicator">
            <span
              className="pulse-dot"
              aria-hidden="true"
              style={{
                color:
                  connectionState === 'online'
                    ? 'var(--accent-emerald)'
                    : connectionState === 'connecting'
                    ? 'var(--accent-amber)'
                    : connectionState === 'offline'
                    ? 'var(--accent-rose)'
                    : 'var(--text-muted)',
              }}
            />
            <span>{connectionLabel}</span>
          </div>
          <button
            type="button"
            className="kbd-chip"
            onClick={onOpenPalette}
            title="打开全局命令面板 (⌘K)"
            aria-label="打开全局命令面板"
          >
            ⌘K
          </button>
        </div>
      </aside>
    </>
  )
}
