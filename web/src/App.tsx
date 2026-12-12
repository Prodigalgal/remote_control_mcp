import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import {
  AdminApiError,
  listAudit,
  listMachines,
  listReleases,
  listTasks,
  listUpgrades,
  waitForAdminChange,
  type AuditEvent,
  type Machine,
  type ReleaseCatalog,
  type Task,
  type UpgradeCampaign,
} from './api'
import { Sidebar, type PageId } from './components/Sidebar'
import { Topbar } from './components/Topbar'
import { AuthGate } from './components/AuthGate'
import { CommandPalette } from './components/CommandPalette'
import { EnrollMachineModal } from './components/EnrollMachineModal'
import { useToast } from './components/ToastProvider'
import { isTaskActive } from './lib/format'
import { OverviewView } from './views/OverviewView'
import { MachinesView } from './views/MachinesView'
import { TasksView } from './views/TasksView'
import { ArtifactsView } from './views/ArtifactsView'
import { AuditView } from './views/AuditView'
import { AccessControlView } from './views/AccessControlView'
import { UpgradesView } from './views/UpgradesView'
import { SettingsView } from './views/SettingsView'

export default function App() {
  const notify = useToast()
  const [page, setPage] = useState<PageId>('overview')
  const [mobileNavOpen, setMobileNavOpen] = useState(false)
  const [paletteOpen, setPaletteOpen] = useState(false)
  const [enrollOpen, setEnrollOpen] = useState(false)
  const [search, setSearch] = useState('')
  const [focusedMachineId, setFocusedMachineId] = useState('')
  const [inspectMachineId, setInspectMachineId] = useState('')
  const [adminToken, setAdminToken] = useState('')
  const [authenticated, setAuthenticated] = useState(false)
  const [centerReachable, setCenterReachable] = useState(false)
  const [liveMachines, setLiveMachines] = useState<Machine[] | null>(null)
  const [liveTasks, setLiveTasks] = useState<Task[] | null>(null)
  const [liveAudit, setLiveAudit] = useState<AuditEvent[] | null>(null)
  const [liveUpgrades, setLiveUpgrades] = useState<UpgradeCampaign[] | null>(null)
  const [liveReleases, setLiveReleases] = useState<ReleaseCatalog | null>(null)
  const [loading, setLoading] = useState(false)
  const refreshInFlight = useRef<{ key: string; promise: Promise<void> } | null>(null)
  const authenticatedRef = useRef(false)
  const centerReachableRef = useRef(false)
  const lastConnectionError = useRef('')

  const markAuthenticated = useCallback((value: boolean) => {
    authenticatedRef.current = value
    setAuthenticated(value)
  }, [])

  const navigate = useCallback((next: PageId, machineId?: string) => {
    if (machineId !== undefined) setFocusedMachineId(machineId)
    setInspectMachineId(next === 'machines' && machineId ? machineId : '')
    setPage(next)
    setMobileNavOpen(false)
  }, [])

  const connectionState: 'online' | 'connecting' | 'offline' | 'idle' = loading
    ? 'connecting'
    : authenticated && centerReachable && liveMachines
    ? 'online'
    : authenticated
    ? 'offline'
    : 'idle'

  const connectionLabel = loading
    ? '正在验证 Center…'
    : authenticated && centerReachable && liveMachines
    ? 'Center 实时在线'
    : authenticated
    ? 'Center 暂时离线'
    : '需要 Admin Token 登录'

  useEffect(() => {
    window.scrollTo({ top: 0, left: 0, behavior: 'auto' })
  }, [page])

  const refresh = useCallback(
    (token = adminToken, forceReleases = false, announceSuccess = false): Promise<void> => {
      const normalizedToken = token.trim()
      const key = `${normalizedToken}\u0000${forceReleases ? 'refresh' : 'cached'}`
      const announceRefresh = () => {
        if (announceSuccess && centerReachableRef.current) {
          notify(forceReleases ? '数据已刷新，版本目录已重新检查' : '数据已刷新', 'success')
        }
      }
      if (refreshInFlight.current?.key === key) return refreshInFlight.current.promise.then(announceRefresh)

      const operation = (async () => {
        if (!normalizedToken) {
          markAuthenticated(false)
          setCenterReachable(false)
          setLiveMachines(null)
          setLiveTasks(null)
          setLiveAudit(null)
          setLiveUpgrades(null)
          setLiveReleases(null)
          centerReachableRef.current = false
          lastConnectionError.current = ''
          return
        }

        setLoading(true)
        try {
          const [machines, tasks, upgrades, releases, audit] = await Promise.all([
            listMachines(normalizedToken),
            listTasks(normalizedToken),
            listUpgrades(normalizedToken),
            listReleases(normalizedToken, true, forceReleases).catch(
              (): ReleaseCatalog => ({
                items: [],
                stale: true,
                available: false,
                warning: '版本目录暂不可用',
              }),
            ),
            listAudit(normalizedToken).catch(() => []),
          ])
          setLiveMachines(machines)
          setLiveTasks(tasks)
          setLiveUpgrades(upgrades)
          setLiveReleases(releases)
          setLiveAudit(audit)
          if (!centerReachableRef.current) notify(authenticatedRef.current ? 'Center 连接已恢复' : '已连接 Center', 'success')
          centerReachableRef.current = true
          lastConnectionError.current = ''
          markAuthenticated(true)
          setCenterReachable(true)
        } catch (error) {
          const message = error instanceof AdminApiError ? error.message : 'Center 暂时不可达'
          const authRejected = error instanceof AdminApiError && (error.status === 401 || error.status === 403)
          setCenterReachable(false)
          centerReachableRef.current = false
          if (authRejected || !authenticatedRef.current) {
            markAuthenticated(false)
            setLiveMachines(null)
            setLiveTasks(null)
            setLiveUpgrades(null)
            setLiveReleases(null)
            setLiveAudit(null)
          }
          const feedback = authRejected ? 'Admin Token 无效或已过期，请重新登录' : message
          if (announceSuccess || lastConnectionError.current !== feedback) notify(feedback, 'error')
          lastConnectionError.current = feedback
        } finally {
          setLoading(false)
        }
      })()

      const tracked = operation.finally(() => {
        if (refreshInFlight.current?.promise === tracked) refreshInFlight.current = null
      })
      refreshInFlight.current = { key, promise: tracked }
      return tracked.then(announceRefresh)
    },
    [adminToken, markAuthenticated, notify],
  )

  useEffect(() => {
    if (!adminToken.trim()) {
      centerReachableRef.current = false
      lastConnectionError.current = ''
      markAuthenticated(false)
      setCenterReachable(false)
      setLiveMachines(null)
      setLiveTasks(null)
      setLiveAudit(null)
      setLiveUpgrades(null)
      setLiveReleases(null)
      return
    }
    void refresh(adminToken)
  }, [adminToken, markAuthenticated, refresh])

  // Event-driven long-poll watch loop (zero fixed-interval timers).
  useEffect(() => {
    if (!adminToken.trim() || !authenticated) return
    const controller = new AbortController()
    let stopped = false
    let retryTimer: number | undefined

    const watch = async () => {
      let cursor = 0
      while (!stopped) {
        try {
          const change = await waitForAdminChange(adminToken, cursor, 25_000, controller.signal)
          if (stopped) return
          cursor = change.cursor
          if (change.changed) await refresh(adminToken)
        } catch {
          if (stopped) return
          await new Promise<void>((resolve) => {
            retryTimer = window.setTimeout(resolve, 2000)
          })
        }
      }
    }

    void watch()

    return () => {
      stopped = true
      controller.abort()
      if (retryTimer !== undefined) window.clearTimeout(retryTimer)
    }
  }, [adminToken, authenticated, refresh])

  // Keyboard shortcuts: ⌘K / Ctrl+K opens Spotlight Command Palette, / focuses quick filter.
  useEffect(() => {
    if (!authenticated) return
    const handleKeyDown = (event: KeyboardEvent) => {
      const target = document.activeElement as HTMLElement | null
      const inEditable = target && ['INPUT', 'TEXTAREA', 'SELECT'].includes(target.tagName)

      if ((event.metaKey || event.ctrlKey) && event.key.toLowerCase() === 'k') {
        event.preventDefault()
        setPaletteOpen((open) => !open)
        return
      }
      if (event.key === '/' && !inEditable) {
        event.preventDefault()
        document.querySelector<HTMLInputElement>('.search-box input')?.focus()
      }
    }
    window.addEventListener('keydown', handleKeyDown)
    return () => window.removeEventListener('keydown', handleKeyDown)
  }, [authenticated])

  const badges = useMemo(() => ({
    machinesTotal: liveMachines?.length ?? 0,
    machinesOnline: liveMachines?.filter((m) => m.online).length ?? 0,
    activeTasks: liveTasks?.filter((t) => isTaskActive(t.status)).length ?? 0,
    activeUpgrades: liveUpgrades?.filter((u) => ['running', 'paused'].includes(u.status)).length ?? 0,
  }), [liveMachines, liveTasks, liveUpgrades])

  if (!authenticated) {
    return (
      <AuthGate
        initialToken={adminToken}
        loading={loading}
        onSubmit={(token) => {
          if (token === adminToken) void refresh(token, false, true)
          else setAdminToken(token)
        }}
      />
    )
  }

  return (
    <>
      <a href="#main-content" className="skip-link">跳至主内容</a>

      <div className="app-shell">
        <Sidebar
          currentPage={page}
          onNavigate={navigate}
          onOpenPalette={() => setPaletteOpen(true)}
          isOpen={mobileNavOpen}
          onCloseMobile={() => setMobileNavOpen(false)}
          connectionState={connectionState}
          connectionLabel={connectionLabel}
          badges={badges}
        />

        <main id="main-content" className="main-content" tabIndex={-1}>
          <Topbar
            currentPage={page}
            search={search}
            onSearchChange={setSearch}
            onOpenPalette={() => setPaletteOpen(true)}
            onToggleMobileNav={() => setMobileNavOpen((open) => !open)}
            connectionState={connectionState}
            connectionLabel={connectionLabel}
            loading={loading}
            onRefresh={() => void refresh(adminToken, true, true)}
          />

          <div className="page-container">
            {page === 'overview' && (
              <OverviewView
                onNavigate={navigate}
                onEnroll={() => setEnrollOpen(true)}
                token={adminToken}
                rows={liveMachines}
                tasks={liveTasks}
                upgrades={liveUpgrades}
                onRefresh={() => void refresh()}
                onMachineUpdated={(updated) => {
                  setLiveMachines((current) =>
                    current ? current.map((item) => (item.id === updated.id ? updated : item)) : current,
                  )
                }}
                query={search}
              />
            )}

            {page === 'machines' && (
              <MachinesView
                rows={liveMachines}
                tasks={liveTasks}
                token={adminToken}
                onEnroll={() => setEnrollOpen(true)}
                onRefresh={() => void refresh()}
                onMachineUpdated={(updated) => {
                  setLiveMachines((current) =>
                    current ? current.map((item) => (item.id === updated.id ? updated : item)) : current,
                  )
                }}
                initialInspectMachineId={inspectMachineId}
                onConsumeInitialInspect={() => setInspectMachineId('')}
                query={search}
              />
            )}

            {page === 'tasks' && (
              <TasksView
                rows={liveTasks}
                machines={liveMachines ?? []}
                adminToken={adminToken}
                onRefresh={() => void refresh()}
                onMachineUpdated={(updated) => {
                  setLiveMachines((current) =>
                    current ? current.map((item) => (item.id === updated.id ? updated : item)) : current,
                  )
                }}
                query={search}
                initialMachineId={focusedMachineId}
              />
            )}

            {page === 'artifacts' && (
              <ArtifactsView
                token={adminToken}
                machines={liveMachines ?? []}
                query={search}
                initialMachineId={focusedMachineId}
              />
            )}

            {page === 'audit' && (
              <AuditView
                rows={liveAudit}
                machines={liveMachines ?? []}
                tasks={liveTasks}
                token={adminToken}
                onRefresh={() => void refresh()}
                onMachineUpdated={(updated) => {
                  setLiveMachines((current) =>
                    current ? current.map((item) => (item.id === updated.id ? updated : item)) : current,
                  )
                }}
                query={search}
              />
            )}

            {page === 'access' && (
              <AccessControlView
                token={adminToken}
                machines={liveMachines ?? []}
              />
            )}

            {page === 'upgrades' && (
              <UpgradesView
                token={adminToken}
                rows={liveUpgrades}
                releases={liveReleases}
                machines={liveMachines ?? []}
                tasks={liveTasks}
                onRefresh={() => void refresh()}
                onRefreshReleases={() => void refresh(adminToken, true, true)}
                onMachineUpdated={(updated) => {
                  setLiveMachines((current) =>
                    current ? current.map((item) => (item.id === updated.id ? updated : item)) : current,
                  )
                }}
                query={search}
              />
            )}

            {page === 'settings' && (
              <SettingsView
                token={adminToken}
                onTokenChange={setAdminToken}
                onRefresh={() => void refresh()}
              />
            )}
          </div>
        </main>
      </div>

      <EnrollMachineModal
        open={enrollOpen}
        adminToken={adminToken}
        releases={liveReleases}
        onClose={() => setEnrollOpen(false)}
      />

      <CommandPalette
        open={paletteOpen}
        onClose={() => setPaletteOpen(false)}
        onNavigate={(next) => navigate(next)}
        onEnroll={() => setEnrollOpen(true)}
        onRefresh={() => void refresh(adminToken, true, true)}
        onQuickFilter={(text) => setSearch(text)}
        machines={liveMachines ?? []}
        tasks={liveTasks ?? []}
      />
    </>
  )
}
