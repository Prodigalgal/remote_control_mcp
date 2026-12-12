import { useEffect, useMemo, useRef, useState } from 'react'
import {
  KeyIcon,
  MoonIcon,
  RefreshCwIcon,
  SearchIcon,
  ServerIcon,
  SlidersIcon,
  SunIcon,
  TerminalIcon,
} from '../icons/Icons'
import { NAV_ITEMS, type PageId } from './Sidebar'
import { useTheme } from '../context/ThemeContext'
import type { Machine, Task } from '../api'

interface CommandEntry {
  id: string
  group: string
  title: string
  hint: string
  keywords: string
  icon: React.ReactNode
  run: () => void
}

interface CommandPaletteProps {
  open: boolean
  onClose: () => void
  onNavigate: (page: PageId) => void
  onEnroll: () => void
  onRefresh: () => void
  onQuickFilter: (text: string) => void
  machines: Machine[]
  tasks: Task[]
}

/** Apple Spotlight-style Liquid Glass Command Palette (⌘K / Ctrl+K). */
export function CommandPalette({
  open,
  onClose,
  onNavigate,
  onEnroll,
  onRefresh,
  onQuickFilter,
  machines,
  tasks,
}: CommandPaletteProps) {
  const { themes, activeTheme, setTheme, resolvedMode, toggleMode, highContrast, setHighContrast } = useTheme()
  const dialogRef = useRef<HTMLDialogElement>(null)
  const inputRef = useRef<HTMLInputElement>(null)
  const [query, setQuery] = useState('')
  const [activeIndex, setActiveIndex] = useState(0)

  useEffect(() => {
    const el = dialogRef.current
    if (!el) return
    if (open && !el.open) {
      setQuery('')
      setActiveIndex(0)
      el.showModal()
      window.requestAnimationFrame(() => inputRef.current?.focus())
    } else if (!open && el.open) {
      el.close()
    }
  }, [open])

  const entries = useMemo<CommandEntry[]>(() => {
    const list: CommandEntry[] = []

    for (const item of NAV_ITEMS) {
      const Icon = item.icon
      list.push({
        id: `nav:${item.id}`,
        group: '视图导航',
        title: item.label,
        hint: item.group,
        keywords: `${item.label} ${item.group} ${item.id}`,
        icon: <Icon size={15} />,
        run: () => {
          onNavigate(item.id)
          onClose()
        },
      })
    }

    list.push(
      {
        id: 'act:enroll',
        group: '快捷操作',
        title: '接入新机器（生成安装令牌与脚本）',
        hint: '原地弹窗',
        keywords: 'enroll add machine 添加机器 接入 令牌 安装',
        icon: <KeyIcon size={15} />,
        run: () => {
          onClose()
          onEnroll()
        },
      },
      {
        id: 'act:refresh',
        group: '快捷操作',
        title: '刷新全部数据与版本目录',
        hint: '同步 Center',
        keywords: 'refresh reload 刷新 同步',
        icon: <RefreshCwIcon size={15} />,
        run: () => {
          onRefresh()
          onClose()
        },
      },
      {
        id: 'act:mode',
        group: '快捷操作',
        title: resolvedMode === 'dark' ? '切换为浅色模式' : '切换为深色模式',
        hint: '明暗外观',
        keywords: 'mode dark light 明暗 深色 浅色 昼夜',
        icon: resolvedMode === 'dark' ? <SunIcon size={15} /> : <MoonIcon size={15} />,
        run: () => {
          toggleMode()
          onClose()
        },
      },
      {
        id: 'act:contrast',
        group: '快捷操作',
        title: highContrast ? '关闭高对比度模式' : '开启高对比度（降低透明度）模式',
        hint: '无障碍显示',
        keywords: 'accessibility contrast reduced transparency 对比度 透明度 无障碍',
        icon: <SlidersIcon size={15} />,
        run: () => {
          setHighContrast(!highContrast)
          onClose()
        },
      },
    )

    for (const item of themes) {
      list.push({
        id: `theme:${item.id}`,
        group: '视觉主题',
        title: `切换主题：${item.name}`,
        hint: activeTheme.id === item.id ? '当前使用' : `${item.materialBadge} · ${item.englishName}`,
        keywords: `theme style 主题 风格 ${item.name} ${item.englishName} ${item.materialBadge} ${item.tagline} ${item.id}`,
        icon: <SlidersIcon size={15} />,
        run: () => {
          setTheme(item.id)
          onClose()
        },
      })
    }

    for (const machine of machines.slice(0, 8)) {
      list.push({
        id: `machine:${machine.id}`,
        group: '在线与注册节点',
        title: machine.name,
        hint: `${machine.online ? '在线' : '离线'} · ${machine.os ?? 'unknown'}`,
        keywords: `${machine.name} ${machine.id} ${machine.hostId} ${machine.os ?? ''}`,
        icon: <ServerIcon size={15} />,
        run: () => {
          onQuickFilter(machine.name)
          onNavigate('machines')
          onClose()
        },
      })
    }

    for (const task of tasks.slice(0, 6)) {
      list.push({
        id: `task:${task.id}`,
        group: '最近任务',
        title: `${task.kind} · ${task.id.slice(0, 14)}`,
        hint: task.status,
        keywords: `${task.id} ${task.kind} ${task.command ?? ''} ${task.machineId}`,
        icon: <TerminalIcon size={15} />,
        run: () => {
          onQuickFilter(task.id)
          onNavigate('tasks')
          onClose()
        },
      })
    }

    return list
  }, [machines, tasks, themes, activeTheme.id, resolvedMode, toggleMode, highContrast, setHighContrast, onNavigate, onEnroll, onClose, onRefresh, onQuickFilter, setTheme])

  const filtered = useMemo(() => {
    const q = query.trim().toLowerCase()
    if (!q) return entries.slice(0, 14)
    return entries.filter((item) => item.keywords.toLowerCase().includes(q) || item.title.toLowerCase().includes(q)).slice(0, 16)
  }, [entries, query])

  useEffect(() => {
    if (activeIndex >= filtered.length) setActiveIndex(0)
  }, [filtered.length, activeIndex])

  if (!open) return null

  const groups = Array.from(new Set(filtered.map((item) => item.group)))

  return (
    <dialog
      ref={dialogRef}
      className="glass-dialog palette-dialog"
      aria-label="全局命令面板"
      onCancel={(event) => {
        event.preventDefault()
        onClose()
      }}
      onClick={(event) => {
        if (event.target === dialogRef.current) onClose()
      }}
    >
      <div className="palette-search-row">
        <SearchIcon size={16} style={{ color: 'var(--text-tertiary)' }} />
        <input
          ref={inputRef}
          type="search"
          aria-label="搜索视图、节点或快捷操作"
          placeholder="输入视图名称、节点、任务 ID 或快捷操作…"
          value={query}
          onChange={(event) => {
            setQuery(event.target.value)
            setActiveIndex(0)
          }}
          onKeyDown={(event) => {
            if (event.key === 'ArrowDown') {
              event.preventDefault()
              setActiveIndex((prev) => (filtered.length ? (prev + 1) % filtered.length : 0))
            } else if (event.key === 'ArrowUp') {
              event.preventDefault()
              setActiveIndex((prev) => (filtered.length ? (prev - 1 + filtered.length) % filtered.length : 0))
            } else if (event.key === 'Enter' && filtered[activeIndex]) {
              event.preventDefault()
              filtered[activeIndex].run()
            }
          }}
        />
        <span className="kbd-chip">ESC</span>
      </div>

      <div className="palette-list" role="listbox" aria-label="匹配结果">
        {filtered.length === 0 ? (
          <div className="empty-state" style={{ padding: '24px 12px' }}>
            <div className="empty-title">无匹配指令</div>
            <p className="empty-desc">尝试输入“机器”、“文件”、“更新”或“主题”</p>
          </div>
        ) : (
          groups.map((group) => (
            <div key={group}>
              <div className="palette-group-label">{group}</div>
              {filtered
                .filter((item) => item.group === group)
                .map((item) => {
                  const index = filtered.indexOf(item)
                  const isActive = index === activeIndex
                  return (
                    <button
                      key={item.id}
                      type="button"
                      role="option"
                      aria-selected={isActive}
                      className={`palette-item ${isActive ? 'active' : ''}`}
                      onMouseEnter={() => setActiveIndex(index)}
                      onClick={() => item.run()}
                    >
                      <span className="palette-item-left">
                        <span style={{ color: isActive ? 'var(--accent-primary)' : 'var(--text-tertiary)', display: 'inline-flex' }}>
                          {item.icon}
                        </span>
                        <span className="palette-item-title">{item.title}</span>
                      </span>
                      <span className="palette-item-hint">{item.hint}</span>
                    </button>
                  )
                })}
            </div>
          ))
        )}
      </div>

      <div className="palette-footer">
        <span>↑↓ 选择 · Enter 执行 · Esc 关闭</span>
        <span>Remote Control MCP</span>
      </div>
    </dialog>
  )
}
