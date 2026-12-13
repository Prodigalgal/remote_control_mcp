export type Machine = {
  id: string
  name: string
  hostId: string
  hostname?: string
  os?: string
  arch?: string
  version?: string
  defaultCwd?: string
  capabilities: string[]
  tags: string[]
  description: string
  runtime?: AgentRuntimeDescriptor
  telemetry?: AgentTelemetry
  telemetryEnabled?: boolean
  createdAt?: string
  lastSeen?: string
  online: boolean
}

export type AgentTelemetry = {
  cpuPercent?: number
  memoryUsedBytes?: number
  memoryTotalBytes?: number
  diskFreeBytes?: number
  diskTotalBytes?: number
  sampledAt?: string
  agentRssBytes?: number
  agentHeapUsedBytes?: number
  agentHeapCommittedBytes?: number
  agentCpuPercent?: number
  agentUptimeSeconds?: number
  agentThreads?: number
  hostLoad1m?: number
  hostCpuCores?: number
  hostUptimeSeconds?: number
  activeTasks?: number
  shellSessions?: number
  wakeTransport?: 'websocket' | 'long_poll' | string
  pollRttMs?: number
  gcCount?: number
  gcTimeMs?: number
}

export type TelemetryHistoryPoint = {
  bucketAt: string
  sampledAt: string
  cpuPercent?: number
  memoryUsedBytes?: number
  memoryTotalBytes?: number
  agentRssBytes?: number
  agentHeapUsedBytes?: number
  agentCpuPercent?: number
  agentThreads?: number
  hostLoad1m?: number
  pollRttMs?: number
  gcCount?: number
  gcTimeMs?: number
  wakeTransport?: string
}

export type TelemetryHistoryResponse = {
  machineId: string
  hours: number
  bucketSeconds: number
  points: TelemetryHistoryPoint[]
}

export type AgentRuntimeDescriptor = {
  schemaVersion: number
  configGeneration: number
  maxConcurrency: number
  maxBrowserWorkers: number
  maxOutputBytes: number
  maxAggregateOutputBytes: number
  maxChildProcesses: number
  maxTotalChildProcesses: number
  maxTaskDurationSeconds: number
  maxRssBytes: number
  maxCpuSeconds: number
  desktopEnabled: boolean
  browserAdapterConfigured: boolean
  resourceEnforcement: string
  desktopSessionAvailable: boolean
  browserSessionAvailable: boolean
}

export type AuditEvent = {
  id: string
  eventType: string
  actor: string
  agentId?: string
  taskId?: string
  risk?: string
  outcome?: string
  detail?: string
  createdAt?: string
}

export type AgentConfig = {
  generation: number
  pollIntervalMs: number
  maxConcurrency: number
  telemetryEnabled: boolean
  telemetryIntervalSeconds: number
}

export type Task = {
  id: string
  machineId: string
  kind: string
  requiredCapability?: string
  command?: string
  cwd?: string
  timeoutSeconds: number
  status: string
  attempt: number
  exitCode?: number
  error?: string
  outputBytes: number
  outputTruncated: boolean
  createdAt?: string
  dispatchedAt?: string
  startedAt?: string
  finishedAt?: string
  artifactBytes: number
  artifactMime?: string
  artifactSha256?: string
  changeSeq?: number
  progressPhase?: string
  progressPercent?: number
  progressMessage?: string
  progressCurrent?: number
  progressTotal?: number
  progressUnit?: string
  progressUpdatedAt?: string
  laneMode?: string
  risk?: string
  contractExpiresAt?: string
  executionSessionId?: string
  resultChannel?: string
  env?: Record<string, string>
  desktop?: Record<string, unknown>
  fileTransfer?: Record<string, unknown>
}

export type TaskOutputPage = {
  text: string
  dataBase64?: string
  encoding?: string
  sourceEncoding?: string
  decodingError?: boolean
  pendingBytes?: number
  cursor: number
  nextCursor: number
  more: boolean
  task?: Task
}

export type UpgradeTarget = {
  machineId: string
  status: string
  error?: string
  attempts: number
  updatedAt?: string
  finishedAt?: string
  leaseUntil?: string
  retryAt?: string
  componentStatuses?: Record<string, string>
}

export type UpgradeSummary = {
  selected: number
  eligible: number
  completed: number
  failed: number
  deferred: number
  retrying: number
  canaryVerified: boolean
  maxAutoAttempts: number
  fullyUpdated: boolean
}

export type UpgradeCampaign = {
  id: string
  version: string
  status: string
  canaryCount: number
  batchSize: number
  activeLimit: number
  componentPlans?: Record<string, Array<{ component: string; version: string; os: string; arch: string; restartPolicy?: string }>>
  targets: UpgradeTarget[]
  summary?: UpgradeSummary
  createdAt?: string
  updatedAt?: string
  finishedAt?: string
}

export type UpgradeComponentPlan = {
  component: string
  version: string
  os: string
  arch: string
  url: string
  sha256: string
  bytes?: number
  restartPolicy?: string
}

export type UpgradeComponentCatalog = {
  version: string
  components: Record<string, UpgradeComponentPlan[]>
}

export type ReleaseAsset = {
  os: string
  arch: string
  fileName: string
  available: boolean
  checksumAvailable: boolean
}

export type Release = {
  version: string
  tag: string
  name: string
  publishedAt?: string
  prerelease: boolean
  assets: ReleaseAsset[]
}

export type ReleaseCatalog = {
  items: Release[]
  refreshedAt?: string
  stale: boolean
  available: boolean
  warning?: string
}

/** Bounded list metadata returned by Center admin projections. */
export type PageResult<T> = {
  items: T[]
  offset: number
  limit: number
  total: number
  hasMore: boolean
}



export class AdminApiError extends Error {
  readonly status: number

  constructor(status: number, message: string) {
    super(message)
    this.status = status
  }
}

const apiBase = (import.meta.env.VITE_RCM_API_BASE ?? '').replace(/\/$/, '')

async function request<T>(path: string, token: string, init?: RequestInit, timeoutMs = 8000, externalSignal?: AbortSignal): Promise<T> {
  if (!token.trim()) {
    throw new AdminApiError(0, '请输入 Admin Token')
  }
  const controller = new AbortController()
  const abortFromOutside = () => controller.abort()
  externalSignal?.addEventListener('abort', abortFromOutside, { once: true })
  if (externalSignal?.aborted) controller.abort()
  const timeout = window.setTimeout(() => controller.abort(), timeoutMs)
  try {
    const response = await fetch(`${apiBase}${path}`, {
      ...init,
      signal: controller.signal,
      headers: {
        Accept: 'application/json',
        Authorization: `Bearer ${token.trim()}`,
        ...(init?.headers ?? {}),
      },
    })
    // An aborted or malformed successful response is not an empty result.
    // Let it fail so refresh keeps the last valid task list on screen.
    const body = response.status === 204 || response.status === 205
      ? {}
      : response.ok ? await response.json() : await response.json().catch(() => ({}))
    if (!response.ok) {
      throw new AdminApiError(response.status, body.error ?? `请求失败（${response.status}）`)
    }
    return body as T
  } catch (error) {
    if (error instanceof DOMException && error.name === 'AbortError') {
      throw new AdminApiError(0, 'Center 请求超时')
    }
    if (error instanceof SyntaxError) {
      throw new AdminApiError(0, 'Center 返回的数据不完整，请重试')
    }
    throw error
  } finally {
    window.clearTimeout(timeout)
    externalSignal?.removeEventListener('abort', abortFromOutside)
  }
}

export async function waitForAdminChange(token: string, cursor = 0, waitMs = 25_000, signal?: AbortSignal): Promise<{ cursor: number; changed: boolean }> {
  const boundedWait = Math.min(25_000, Math.max(0, Math.trunc(waitMs)))
  const body = await request<Record<string, unknown>>(
    `/api/v1/admin/events?cursor=${Math.max(0, Math.trunc(cursor))}&wait_ms=${boundedWait}`,
    token,
    undefined,
    boundedWait + 5000,
    signal,
  )
  return {
    cursor: Number(body.cursor ?? cursor),
    changed: Boolean(body.changed),
  }
}

export async function listMachines(token: string): Promise<Machine[]> {
  return (await listMachinesPage(token, 0, 200)).items
}

function mapMachine(item: Record<string, unknown>): Machine {
  return {
    id: String(item.id ?? ''),
    name: String(item.name ?? ''),
    hostId: String(item.host_id ?? ''),
    hostname: item.hostname as string | undefined,
    os: item.os as string | undefined,
    arch: item.arch as string | undefined,
    version: item.version as string | undefined,
    defaultCwd: item.default_cwd as string | undefined,
    capabilities: Array.isArray(item.capabilities) ? item.capabilities.map(String) : [],
    tags: Array.isArray(item.tags) ? item.tags.map(String).filter(Boolean) : [],
    description: typeof item.description === 'string' ? item.description : '',
    runtime: mapRuntime(item.runtime),
    telemetry: mapTelemetry(item.telemetry),
    telemetryEnabled: item.telemetry_enabled === undefined ? undefined : Boolean(item.telemetry_enabled),
    createdAt: item.created_at as string | undefined,
    lastSeen: item.last_seen as string | undefined,
    online: Boolean(item.online),
  }
}

export async function listMachinesPage(token: string, offset = 0, limit = 200): Promise<PageResult<Machine>> {
  const boundedOffset = Math.max(0, Math.trunc(offset))
  const boundedLimit = Math.min(200, Math.max(1, Math.trunc(limit)))
  const response = await request<{ items: Array<Record<string, unknown>>; offset?: number; limit?: number; total?: number; has_more?: boolean }>(`/api/v1/admin/machines?offset=${boundedOffset}&limit=${boundedLimit}`, token)
  const items = (response.items ?? []).map(mapMachine)
  return pageResult(items, response, boundedOffset, boundedLimit)
}

export async function updateMachineMetadata(
  token: string,
  machineId: string,
  payload: { tags: string[]; description: string },
): Promise<Machine> {
  const body = await request<Record<string, unknown>>(
    `/api/v1/admin/machines/${encodeURIComponent(machineId)}/metadata`,
    token,
    {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
    },
  )
  return mapMachine(body)
}

function pageResult<T>(items: T[], response: { offset?: number; limit?: number; total?: number; has_more?: boolean }, offset: number, limit: number): PageResult<T> {
  const actualOffset = Number.isFinite(Number(response.offset)) ? Math.max(0, Number(response.offset)) : offset
  const actualLimit = Number.isFinite(Number(response.limit)) ? Math.max(1, Number(response.limit)) : limit
  const total = Number.isFinite(Number(response.total)) ? Math.max(0, Number(response.total)) : actualOffset + items.length
  return {
    items,
    offset: actualOffset,
    limit: actualLimit,
    total,
    hasMore: response.has_more === undefined ? actualOffset + items.length < total : Boolean(response.has_more),
  }
}

function mapRuntime(value: unknown): AgentRuntimeDescriptor | undefined {
  if (!value || typeof value !== 'object') return undefined
  const item = value as Record<string, unknown>
  const maxConcurrency = Number(item.max_concurrency ?? 1)
  return {
    schemaVersion: Number(item.schema_version ?? 1),
    configGeneration: Number(item.config_generation ?? 0),
    maxConcurrency,
    maxBrowserWorkers: Number(item.max_browser_workers ?? 1),
    maxOutputBytes: Number(item.max_output_bytes ?? 0),
    maxAggregateOutputBytes: Number(item.max_aggregate_output_bytes ?? 0),
    maxChildProcesses: Number(item.max_child_processes ?? 0),
    maxTotalChildProcesses: Number(item.max_total_child_processes ?? 0),
    maxTaskDurationSeconds: Number(item.max_task_duration_seconds ?? 0),
    maxRssBytes: Number(item.max_rss_bytes ?? 0),
    maxCpuSeconds: Number(item.max_cpu_seconds ?? 0),
    desktopEnabled: Boolean(item.desktop_enabled),
    browserAdapterConfigured: Boolean(item.browser_adapter_configured),
    resourceEnforcement: String(item.resource_enforcement ?? 'process-tree'),
    desktopSessionAvailable: Boolean(item.desktop_session_available),
    browserSessionAvailable: Boolean(item.browser_session_available),
  }
}

function mapTelemetry(value: unknown): AgentTelemetry | undefined {
  if (!value || typeof value !== 'object') return undefined
  const item = value as Record<string, unknown>
  const readNum = (raw: unknown): number | undefined => {
    if (raw === null || raw === undefined || raw === '') return undefined
    const parsed = Number(raw)
    return Number.isFinite(parsed) ? parsed : undefined
  }
  const cpuPercent = readNum(item.cpu_percent)
  const memoryUsedBytes = readNum(item.memory_used_bytes)
  const memoryTotalBytes = readNum(item.memory_total_bytes)
  const diskFreeBytes = readNum(item.disk_free_bytes)
  const diskTotalBytes = readNum(item.disk_total_bytes)
  const agentRssBytes = readNum(item.agent_rss_bytes)
  const agentHeapUsedBytes = readNum(item.agent_heap_used_bytes)
  const agentHeapCommittedBytes = readNum(item.agent_heap_committed_bytes)
  const agentCpuPercent = readNum(item.agent_cpu_percent)
  const agentUptimeSeconds = readNum(item.agent_uptime_seconds)
  const agentThreads = readNum(item.agent_threads)
  const hostLoad1m = readNum(item.host_load_1m)
  const hostCpuCores = readNum(item.host_cpu_cores)
  const hostUptimeSeconds = readNum(item.host_uptime_seconds)
  const activeTasks = readNum(item.active_tasks)
  const shellSessions = readNum(item.shell_sessions)
  const wakeTransport = typeof item.wake_transport === 'string' && item.wake_transport.trim()
    ? item.wake_transport.trim()
    : undefined
  const pollRttMs = readNum(item.poll_rtt_ms)
  const gcCount = readNum(item.gc_count)
  const gcTimeMs = readNum(item.gc_time_ms)
  const sampledAt = typeof item.sampled_at === 'string' && item.sampled_at.trim()
    ? item.sampled_at
    : undefined
  if (
    cpuPercent === undefined
    && memoryUsedBytes === undefined
    && memoryTotalBytes === undefined
    && diskFreeBytes === undefined
    && diskTotalBytes === undefined
    && agentRssBytes === undefined
  ) {
    return undefined
  }
  return {
    cpuPercent,
    memoryUsedBytes,
    memoryTotalBytes,
    diskFreeBytes,
    diskTotalBytes,
    sampledAt,
    agentRssBytes,
    agentHeapUsedBytes,
    agentHeapCommittedBytes,
    agentCpuPercent,
    agentUptimeSeconds,
    agentThreads,
    hostLoad1m,
    hostCpuCores,
    hostUptimeSeconds,
    activeTasks,
    shellSessions,
    wakeTransport,
    pollRttMs,
    gcCount,
    gcTimeMs,
  }
}

export async function listAudit(token: string): Promise<AuditEvent[]> {
  return (await listAuditPage(token, 0, 200)).items
}

export async function listAuditPage(token: string, offset = 0, limit = 200): Promise<PageResult<AuditEvent>> {
  const boundedOffset = Math.max(0, Math.trunc(offset))
  const boundedLimit = Math.min(200, Math.max(1, Math.trunc(limit)))
  const response = await request<{ items: Array<Record<string, unknown>>; offset?: number; limit?: number; total?: number; has_more?: boolean }>(`/api/v1/admin/audit?offset=${boundedOffset}&limit=${boundedLimit}`, token)
  const items = (response.items ?? []).map((item) => ({
    id: String(item.id ?? ''),
    eventType: String(item.event_type ?? ''),
    actor: String(item.actor ?? ''),
    agentId: item.agent_id as string | undefined,
    taskId: item.task_id as string | undefined,
    risk: item.risk as string | undefined,
    outcome: item.outcome as string | undefined,
    detail: item.detail as string | undefined,
    createdAt: item.created_at as string | undefined,
  }))
  return pageResult(items, response, boundedOffset, boundedLimit)
}

export async function purgeAudit(token: string, retentionDays = 365, limit = 500): Promise<{ deleted: number }> {
  const body = await request<Record<string, unknown>>(
    `/api/v1/admin/audit/gc?retentionDays=${Math.max(1, Math.trunc(retentionDays))}&limit=${Math.min(5000, Math.max(1, Math.trunc(limit)))}`,
    token,
    { method: 'POST' },
  )
  return { deleted: Number(body.deleted ?? 0) }
}

function mapAgentConfig(body: Record<string, unknown>): AgentConfig {
  const generation = Number(body.generation ?? 0)
  const configuredPoll = Number(body.poll_interval_ms ?? 5000)
  const configuredConcurrency = Number(body.max_concurrency ?? 1)
  const configuredInterval = Number(body.telemetry_interval_seconds ?? 30)
  return {
    generation,
    pollIntervalMs: configuredPoll >= 250 ? configuredPoll : 5000,
    maxConcurrency: configuredConcurrency >= 1 ? configuredConcurrency : 1,
    telemetryEnabled: body.telemetry_enabled === undefined ? true : Boolean(body.telemetry_enabled),
    telemetryIntervalSeconds: Number.isFinite(configuredInterval) && configuredInterval >= 15 && configuredInterval <= 300
      ? Math.trunc(configuredInterval)
      : 30,
  }
}

export async function getMachineConfig(token: string, machineId: string): Promise<AgentConfig> {
  const body = await request<Record<string, unknown>>(`/api/v1/admin/machines/${encodeURIComponent(machineId)}/config`, token)
  return mapAgentConfig(body)
}

export async function updateMachineConfig(
  token: string,
  machineId: string,
  payload: {
    poll_interval_ms?: number
    max_concurrency?: number
    expected_generation?: number
    telemetry_enabled?: boolean
    telemetry_interval_seconds?: number
  },
): Promise<AgentConfig> {
  const body = await request<Record<string, unknown>>(`/api/v1/admin/machines/${encodeURIComponent(machineId)}/config`, token, {
    method: 'PUT',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(payload),
  })
  return mapAgentConfig(body)
}

export async function rollbackMachineConfig(token: string, machineId: string): Promise<AgentConfig> {
  const body = await request<Record<string, unknown>>(`/api/v1/admin/machines/${encodeURIComponent(machineId)}/config/rollback`, token, { method: 'POST' })
  return mapAgentConfig(body)
}

export async function getTelemetrySettings(token: string): Promise<{ enabled: boolean }> {
  const body = await request<Record<string, unknown>>('/api/v1/admin/telemetry/settings', token)
  return { enabled: body.enabled === undefined ? true : Boolean(body.enabled) }
}

export async function updateTelemetrySettings(token: string, enabled: boolean): Promise<{ enabled: boolean }> {
  const body = await request<Record<string, unknown>>('/api/v1/admin/telemetry/settings', token, {
    method: 'PUT',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ enabled }),
  })
  return { enabled: body.enabled === undefined ? enabled : Boolean(body.enabled) }
}

export async function getMachineTelemetryHistory(
  token: string,
  machineId: string,
  hours = 24,
): Promise<TelemetryHistoryResponse> {
  const safeHours = Math.max(1, Math.min(48, Math.round(hours)))
  const body = await request<Record<string, unknown>>(
    `/api/v1/admin/machines/${encodeURIComponent(machineId)}/telemetry/history?hours=${safeHours}`,
    token,
  )
  const readNum = (raw: unknown): number | undefined => {
    if (raw === null || raw === undefined || raw === '') return undefined
    const parsed = Number(raw)
    return Number.isFinite(parsed) ? parsed : undefined
  }
  const rawPoints = Array.isArray(body.points) ? body.points : []
  const points: TelemetryHistoryPoint[] = rawPoints
    .filter((item): item is Record<string, unknown> => Boolean(item && typeof item === 'object'))
    .map((item) => ({
      bucketAt: String(item.bucket_at ?? ''),
      sampledAt: String(item.sampled_at ?? item.bucket_at ?? ''),
      cpuPercent: readNum(item.cpu_percent),
      memoryUsedBytes: readNum(item.memory_used_bytes),
      memoryTotalBytes: readNum(item.memory_total_bytes),
      agentRssBytes: readNum(item.agent_rss_bytes),
      agentHeapUsedBytes: readNum(item.agent_heap_used_bytes),
      agentCpuPercent: readNum(item.agent_cpu_percent),
      agentThreads: readNum(item.agent_threads),
      hostLoad1m: readNum(item.host_load_1m),
      pollRttMs: readNum(item.poll_rtt_ms),
      gcCount: readNum(item.gc_count),
      gcTimeMs: readNum(item.gc_time_ms),
      wakeTransport: typeof item.wake_transport === 'string' ? item.wake_transport : undefined,
    }))
    .filter((point) => Boolean(point.bucketAt))
  return {
    machineId: String(body.machine_id ?? machineId),
    hours: Number(body.hours ?? safeHours),
    bucketSeconds: Number(body.bucket_seconds ?? 300),
    points,
  }
}

export async function listTasks(token: string): Promise<Task[]> {
  return (await listTasksPage(token, 0, 50)).items
}

export async function listTasksPage(token: string, offset = 0, limit = 50): Promise<PageResult<Task>> {
  const boundedOffset = Math.max(0, Math.trunc(offset))
  const boundedLimit = Math.min(200, Math.max(1, Math.trunc(limit)))
  const response = await request<{ items: Array<Record<string, unknown>>; offset?: number; limit?: number; total?: number; has_more?: boolean }>(`/api/v1/admin/tasks?offset=${boundedOffset}&limit=${boundedLimit}`, token, undefined, 15000)
  const items = (response.items ?? []).map(mapTask)
  return pageResult(items, response, boundedOffset, boundedLimit)
}

function mapTask(item: Record<string, unknown>): Task {
  return {
    id: String(item.id ?? ''),
    machineId: String(item.machine_id ?? ''),
    kind: String(item.kind ?? ''),
    requiredCapability: item.required_capability as string | undefined,
    command: item.command as string | undefined,
    cwd: item.cwd as string | undefined,
    timeoutSeconds: Number(item.timeout_seconds ?? 0),
    status: String(item.status ?? ''),
    attempt: Number(item.attempt ?? 0),
    exitCode: item.exit_code == null ? undefined : Number(item.exit_code),
    error: item.error as string | undefined,
    outputBytes: Number(item.output_bytes ?? 0),
    outputTruncated: Boolean(item.output_truncated),
    createdAt: item.created_at as string | undefined,
    dispatchedAt: item.dispatched_at as string | undefined,
    startedAt: item.started_at as string | undefined,
    finishedAt: item.finished_at as string | undefined,
    artifactBytes: Number(item.artifact_bytes ?? 0),
    artifactMime: item.artifact_mime as string | undefined,
    artifactSha256: item.artifact_sha256 as string | undefined,
    changeSeq: Number(item.change_seq ?? item.change_sequence ?? 0),
    progressPhase: item.progress_phase as string | undefined,
    progressPercent: item.progress_percent == null ? undefined : Number(item.progress_percent),
    progressMessage: item.progress_message as string | undefined,
    progressCurrent: item.progress_current == null ? undefined : Number(item.progress_current),
    progressTotal: item.progress_total == null ? undefined : Number(item.progress_total),
    progressUnit: item.progress_unit as string | undefined,
    progressUpdatedAt: item.progress_updated_at as string | undefined,
    laneMode: item.lane_mode as string | undefined,
    risk: item.risk as string | undefined,
    contractExpiresAt: item.contract_expires_at as string | undefined,
    executionSessionId: item.execution_session_id as string | undefined,
    resultChannel: item.result_channel as string | undefined,
    env: item.env && typeof item.env === 'object' && !Array.isArray(item.env)
      ? Object.fromEntries(Object.entries(item.env as Record<string, unknown>).map(([k, v]) => [k, String(v ?? '')]))
      : undefined,
    desktop: item.desktop && typeof item.desktop === 'object' && !Array.isArray(item.desktop)
      ? item.desktop as Record<string, unknown>
      : undefined,
    fileTransfer: item.file_transfer && typeof item.file_transfer === 'object' && !Array.isArray(item.file_transfer)
      ? item.file_transfer as Record<string, unknown>
      : undefined,
  }
}

export async function createTask(token: string, payload: unknown): Promise<Task> {
  const body = await request<Record<string, unknown>>('/api/v1/admin/tasks', token, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(payload),
  })
  return mapTask(body)
}

export type FileEntry = { name: string; path: string; type: 'file' | 'directory' | 'symlink' | 'other'; bytes: number; modified_at: string; readable: boolean; writable: boolean; link_target?: string }
export type NativeFileRequest = {
  operation: 'roots' | 'list' | 'search' | 'stat' | 'read' | 'write' | 'mkdir' | 'copy' | 'move' | 'delete' | 'archive' | 'extract'
  path?: string; destination_path?: string; pattern?: string; content?: string; encoding?: string
  offset?: number; limit?: number; recursive?: boolean; overwrite?: boolean; expected_sha256?: string; bom?: boolean
  max_depth?: number; max_entries?: number; max_bytes?: number
}
export type NativeFileResult = {
  operation: string; path?: string; cwd?: string; roots?: string[]; entries?: FileEntry[] | number; entry?: FileEntry
  pattern?: string; max_depth?: number
  offset?: number; next_offset?: number; has_more?: boolean; scanned?: number; scan_truncated?: boolean; depth_limited?: boolean
  text?: string; encoding?: string; bom?: boolean; bytes?: number; cursor?: number; next_cursor?: number; sha256?: string
}
export type FileTaskResponse = { task: Task; result?: NativeFileResult; file?: { file_name: string; mime_type: string; bytes: number; sha256: string; download_url: string } }
const fileTaskResponse = (body: Record<string, unknown>): FileTaskResponse => ({ task: mapTask(body.task as Record<string, unknown>), result: body.result as NativeFileResult | undefined, file: body.file as FileTaskResponse['file'] })

export async function operateFiles(token: string, machineId: string, action: NativeFileRequest, key: string, signal?: AbortSignal): Promise<FileTaskResponse> {
  return fileTaskResponse(await request<Record<string, unknown>>(`/api/v1/admin/machines/${encodeURIComponent(machineId)}/files`, token,
    { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ request: action, idempotency_key: key, wait_ms: 2000 }) }, 12000, signal))
}
export async function readFileTask(token: string, task: Task, signal?: AbortSignal): Promise<FileTaskResponse> {
  return fileTaskResponse(await request<Record<string, unknown>>(`/api/v1/admin/tasks/${encodeURIComponent(task.id)}/files?wait_ms=20000&change_seq=${task.changeSeq ?? 0}`, token, undefined, 28000, signal))
}
export async function recoverFileRequest(token: string, machineId: string, key: string, signal?: AbortSignal): Promise<FileTaskResponse> {
  return fileTaskResponse(await request<Record<string, unknown>>(`/api/v1/admin/machines/${encodeURIComponent(machineId)}/files/requests/${encodeURIComponent(key)}`, token, undefined, 12000, signal))
}
export async function downloadMachineFile(token: string, machineId: string, path: string, key: string, signal?: AbortSignal): Promise<FileTaskResponse> {
  return fileTaskResponse(await request<Record<string, unknown>>(`/api/v1/admin/machines/${encodeURIComponent(machineId)}/files/download`, token,
    { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ source_path: path, idempotency_key: key }) }, 12000, signal))
}
export async function uploadMachineFile(token: string, machineId: string, path: string, file: File, overwrite: boolean, key: string, signal?: AbortSignal): Promise<FileTaskResponse> {
  const body = new FormData(); body.set('file', file); body.set('destination_path', path); body.set('overwrite', String(overwrite)); body.set('idempotency_key', key)
  return fileTaskResponse(await request<Record<string, unknown>>(`/api/v1/admin/machines/${encodeURIComponent(machineId)}/files/upload`, token,
    { method: 'POST', body }, 120000, signal))
}

export async function cancelTask(token: string, taskId: string): Promise<Task> {
  const body = await request<Record<string, unknown>>(`/api/v1/admin/tasks/${encodeURIComponent(taskId)}/cancel`, token, { method: 'POST' })
  return mapTask(body)
}

export async function readTaskOutput(
  token: string, taskId: string, cursor = 0, limit = 16 * 1024,
  options: { waitMs?: number; changeSeq?: number; sourceEncoding?: string; signal?: AbortSignal } = {},
): Promise<TaskOutputPage> {
  const waitMs = Math.min(25_000, Math.max(0, Math.trunc(options.waitMs ?? 0)))
  const params = new URLSearchParams({ cursor: String(Math.max(0, cursor)), limit: String(Math.min(64 * 1024, Math.max(1, limit))) })
  if (waitMs > 0) params.set('wait_ms', String(waitMs))
  if (options.sourceEncoding) params.set('source_encoding', options.sourceEncoding)
  if (options.changeSeq != null) params.set('change_seq', String(Math.max(0, Math.trunc(options.changeSeq))))
  const body = await request<Record<string, unknown>>(
    `/api/v1/admin/tasks/${encodeURIComponent(taskId)}/output?${params}`,
    token,
    undefined,
    Math.max(15000, waitMs + 5000),
    options.signal,
  )
  return {
    text: String(body.text ?? ''),
    dataBase64: typeof body.data_base64 === 'string' ? body.data_base64 : undefined,
    encoding: typeof body.encoding === 'string' ? body.encoding : undefined,
    sourceEncoding: typeof body.source_encoding === 'string' ? body.source_encoding : undefined,
    decodingError: body.decoding_error === true,
    pendingBytes: Number(body.pending_bytes ?? 0),
    cursor: Number(body.cursor ?? cursor),
    nextCursor: Number(body.next_cursor ?? cursor),
    more: Boolean(body.more),
    task: body.task && typeof body.task === 'object' ? mapTask(body.task as Record<string, unknown>) : undefined,
  }
}

export async function readTaskArtifact(token: string, taskId: string): Promise<{ blob: Blob; mimeType: string; sha256: string }> {
  if (!token.trim()) throw new AdminApiError(0, '请输入 Admin Token')
  const controller = new AbortController()
  const timeout = window.setTimeout(() => controller.abort(), 15000)
  try {
    const response = await fetch(`${apiBase}/api/v1/admin/tasks/${encodeURIComponent(taskId)}/artifact`, {
      signal: controller.signal,
      headers: { Authorization: `Bearer ${token.trim()}` },
    })
    if (!response.ok) {
      const body = await response.text().catch(() => '')
      throw new AdminApiError(response.status, body || (response.status === 404 ? '任务尚未生成工件' : `工件读取失败（${response.status}）`))
    }
    return {
      blob: await response.blob(),
      mimeType: response.headers.get('Content-Type') ?? 'application/octet-stream',
      sha256: response.headers.get('X-Artifact-SHA256') ?? '',
    }
  } catch (error) {
    if (error instanceof DOMException && error.name === 'AbortError') throw new AdminApiError(0, '工件读取超时')
    throw error
  } finally {
    window.clearTimeout(timeout)
  }
}

function mapUpgradeTarget(item: Record<string, unknown>): UpgradeTarget {
  return {
    machineId: String(item.machine_id ?? ''),
    status: String(item.status ?? ''),
    error: item.error as string | undefined,
    attempts: Number(item.attempts ?? 0),
    updatedAt: item.updated_at as string | undefined,
    finishedAt: item.finished_at as string | undefined,
    leaseUntil: item.lease_until as string | undefined,
    retryAt: item.retry_at as string | undefined,
    componentStatuses: item.component_statuses && typeof item.component_statuses === 'object' ? item.component_statuses as Record<string, string> : undefined,
  }
}

function mapUpgrade(item: Record<string, unknown>): UpgradeCampaign {
  const summary = item.summary as Record<string, unknown> | undefined
  return {
    id: String(item.id ?? ''),
    version: String(item.version ?? ''),
    status: String(item.status ?? ''),
    canaryCount: Number(item.canary_count ?? 0),
    batchSize: Number(item.batch_size ?? 0),
    activeLimit: Number(item.active_limit ?? 0),
    componentPlans: (item.component_plans && typeof item.component_plans === 'object') ? item.component_plans as UpgradeCampaign['componentPlans'] : undefined,
    targets: Array.isArray(item.targets) ? item.targets.map((target) => mapUpgradeTarget(target as Record<string, unknown>)) : [],
    summary: summary ? {
      selected: Number(summary.selected ?? 0), eligible: Number(summary.eligible ?? 0),
      completed: Number(summary.completed ?? 0), failed: Number(summary.failed ?? 0),
      deferred: Number(summary.deferred ?? 0), retrying: Number(summary.retrying ?? 0),
      canaryVerified: summary.canary_verified === true, maxAutoAttempts: Number(summary.max_auto_attempts ?? 3),
      fullyUpdated: summary.fully_updated === true,
    } : undefined,
    createdAt: item.created_at as string | undefined,
    updatedAt: item.updated_at as string | undefined,
    finishedAt: item.finished_at as string | undefined,
  }
}

export async function listUpgrades(token: string): Promise<UpgradeCampaign[]> {
  return (await listUpgradesPage(token, 0, 100)).items
}

export async function listUpgradesPage(token: string, offset = 0, limit = 100): Promise<PageResult<UpgradeCampaign>> {
  const boundedOffset = Math.max(0, Math.trunc(offset))
  const boundedLimit = Math.min(100, Math.max(1, Math.trunc(limit)))
  const response = await request<{ items: Array<Record<string, unknown>>; offset?: number; limit?: number; total?: number; has_more?: boolean }>(`/api/v1/admin/upgrades?offset=${boundedOffset}&limit=${boundedLimit}`, token)
  const items = (response.items ?? []).map(mapUpgrade)
  return pageResult(items, response, boundedOffset, boundedLimit)
}

function mapReleaseAsset(item: Record<string, unknown>): ReleaseAsset {
  return {
    os: String(item.os ?? ''),
    arch: String(item.arch ?? ''),
    fileName: String(item.file_name ?? ''),
    available: Boolean(item.available),
    checksumAvailable: Boolean(item.checksum_available),
  }
}

function mapRelease(item: Record<string, unknown>): Release {
  return {
    version: String(item.version ?? ''),
    tag: String(item.tag ?? ''),
    name: String(item.name ?? ''),
    publishedAt: item.published_at as string | undefined,
    prerelease: Boolean(item.prerelease),
    assets: Array.isArray(item.assets) ? item.assets.map((value) => mapReleaseAsset(value as Record<string, unknown>)) : [],
  }
}

export async function listReleases(token: string, includePrerelease = true, refresh = false): Promise<ReleaseCatalog> {
  const response = await request<Record<string, unknown>>(
    `/api/v1/admin/releases?limit=50&include_prerelease=${includePrerelease ? 'true' : 'false'}&refresh=${refresh ? 'true' : 'false'}`,
    token,
  )
  return {
    items: Array.isArray(response.items) ? response.items.map((item) => mapRelease(item as Record<string, unknown>)) : [],
    refreshedAt: response.refreshed_at as string | undefined,
    stale: Boolean(response.stale),
    available: Boolean(response.available),
    warning: response.warning as string | undefined,
  }
}


export async function createUpgrade(token: string, payload: unknown): Promise<UpgradeCampaign> {
  const body = await request<Record<string, unknown>>('/api/v1/admin/upgrades', token, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(payload),
  }, 120000)
  return mapUpgrade(body)
}

export async function listReleaseComponents(token: string, version: string): Promise<UpgradeComponentCatalog> {
  const body = await request<Record<string, unknown>>(`/api/v1/admin/releases/${encodeURIComponent(version)}/components`, token)
  const raw = body.components && typeof body.components === 'object' ? body.components as Record<string, unknown> : {}
  const components: Record<string, UpgradeComponentPlan[]> = {}
  Object.entries(raw).forEach(([platform, value]) => {
    if (!Array.isArray(value)) return
    components[platform] = value
      .filter((item): item is Record<string, unknown> => Boolean(item && typeof item === 'object'))
      .map((item) => ({
        component: String(item.component ?? ''),
        version: String(item.version ?? ''),
        os: String(item.os ?? ''),
        arch: String(item.arch ?? ''),
        url: String(item.url ?? ''),
        sha256: String(item.sha256 ?? ''),
        bytes: item.bytes == null ? undefined : Number(item.bytes),
        restartPolicy: item.restart_policy as string | undefined,
      }))
  })
  return { version: String(body.version ?? version), components }
}

export async function controlUpgrade(token: string, campaignId: string, action: 'resume' | 'cancel'): Promise<UpgradeCampaign> {
  const body = await request<Record<string, unknown>>(`/api/v1/admin/upgrades/${encodeURIComponent(campaignId)}/${action}`, token, { method: 'POST' })
  return mapUpgrade(body)
}

export async function retryUpgradeTarget(token: string, campaignId: string, machineId: string): Promise<UpgradeCampaign> {
  const body = await request<Record<string, unknown>>(`/api/v1/admin/upgrades/${encodeURIComponent(campaignId)}/targets/${encodeURIComponent(machineId)}/retry`, token, { method: 'POST' })
  return mapUpgrade(body)
}

export async function issueEnrollment(token: string, requestedName: string, expiresInSeconds = 86400): Promise<{ tokenId: string; token: string; requestedName: string; expiresAt: string }> {
  const body = await request<Record<string, unknown>>('/api/v1/admin/enrollment-tokens', token, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ requested_name: requestedName, expires_in_seconds: expiresInSeconds }),
  })
  return {
    tokenId: String(body.token_id ?? ''),
    token: String(body.token ?? ''),
    requestedName: String(body.requested_name ?? requestedName),
    expiresAt: String(body.expires_at ?? ''),
  }
}

export type McpToken = {
  tokenId: string
  principalId: string
  displayName: string
  scopes: string[]
  machinePermissions: Record<string, string[]>
  expiresAt?: string
  revokedAt?: string
  createdAt?: string
}

export type ExecutionSession = {
  principalId: string
  sessionId: string
  conversationId: string
  machineId: string
  status: string
  lastSeenAt?: string
  expiresAt?: string
  capability?: string
  laneMode?: string
}

export type Quota = {
  principalId: string
  activeTasks: number
  maxActiveTasks: number
  queuedTasks: number
  maxQueuedTasks: number
  activeSessions: number
  maxSessions: number
  transferBytes: number
  maxTransferBytes: number
  reservedTransferBytes: number
  transferredTransferBytes: number
}

export type ArtifactAdmin = {
  artifactId: string
  transferId?: string
  taskId?: string
  principalId: string
  machineId?: string
  fileName: string
  mimeType?: string
  bytes: number
  bytesTransferred: number
  status: string
  transferStatus: string
  createdAt?: string
  expiresAt?: string
  sha256?: string
  sessionId?: string
  retentionPolicy?: string
  pinned: boolean
}

function mapArtifactAdmin(item: Record<string, unknown>): ArtifactAdmin {
  return {
    artifactId: String(item.artifact_id ?? ''), transferId: item.transfer_id as string | undefined,
    taskId: item.task_id as string | undefined, principalId: String(item.principal_id ?? ''),
    machineId: item.machine_id as string | undefined, fileName: String(item.file_name ?? ''),
    mimeType: item.mime_type as string | undefined, bytes: Number(item.bytes ?? 0),
    bytesTransferred: Number(item.bytes_transferred ?? 0), status: String(item.status ?? ''),
    transferStatus: String(item.transfer_status ?? item.status ?? ''), createdAt: item.created_at as string | undefined,
    expiresAt: item.expires_at as string | undefined, sha256: item.sha256 as string | undefined,
    sessionId: item.session_id as string | undefined, retentionPolicy: item.retention_policy as string | undefined,
    pinned: Boolean(item.pinned),
  }
}

export async function listArtifacts(token: string, filters: { principalId?: string; machineId?: string; sessionId?: string } = {}, offset = 0, limit = 50): Promise<PageResult<ArtifactAdmin>> {
  const params = new URLSearchParams({ offset: String(Math.max(0, Math.trunc(offset))), limit: String(Math.min(200, Math.max(1, Math.trunc(limit)))) })
  if (filters.principalId?.trim()) params.set('principalId', filters.principalId.trim())
  if (filters.machineId?.trim()) params.set('machineId', filters.machineId.trim())
  if (filters.sessionId?.trim()) params.set('sessionId', filters.sessionId.trim())
  const body = await request<{ items?: Array<Record<string, unknown>>; offset?: number; limit?: number; total?: number; has_more?: boolean }>(`/api/v1/admin/artifacts?${params.toString()}`, token)
  return pageResult((body.items ?? []).map(mapArtifactAdmin), body, offset, limit)
}

export async function deleteArtifact(token: string, artifactId: string, principalId = ''): Promise<void> {
  const suffix = principalId.trim() ? `?principalId=${encodeURIComponent(principalId.trim())}` : ''
  await request(`/api/v1/admin/artifacts/${encodeURIComponent(artifactId)}${suffix}`, token, { method: 'DELETE' })
}

export async function extendArtifactRetention(token: string, artifactId: string, extensionSeconds: number, principalId = '', policy = 'task-bound', pinned = false): Promise<void> {
  const params = new URLSearchParams({ extensionSeconds: String(Math.max(1, Math.trunc(extensionSeconds))) })
  if (principalId.trim()) params.set('principalId', principalId.trim())
  params.set('policy', policy)
  params.set('pinned', String(pinned))
  await request(`/api/v1/admin/artifacts/${encodeURIComponent(artifactId)}/retention?${params.toString()}`, token, { method: 'POST' })
}

function mapToken(item: Record<string, unknown>): McpToken {
  const rawPermissions = item.machine_permissions ?? item.machinePermissions
  const machinePermissions = rawPermissions && typeof rawPermissions === 'object' && !Array.isArray(rawPermissions)
    ? Object.fromEntries(Object.entries(rawPermissions as Record<string, unknown>)
      .map(([machineId, values]) => [machineId, Array.isArray(values) ? values.map(String) : []]))
    : {}
  return { tokenId: String(item.token_id ?? ''), principalId: String(item.principal_id ?? ''), displayName: String(item.display_name ?? ''), scopes: Array.isArray(item.scopes) ? item.scopes.map(String) : [], machinePermissions, expiresAt: item.expires_at as string | undefined, revokedAt: item.revoked_at as string | undefined, createdAt: item.created_at as string | undefined }
}

export async function listMcpTokens(token: string, offset = 0, limit = 200): Promise<PageResult<McpToken>> {
  const boundedOffset = Math.max(0, Math.trunc(offset)); const boundedLimit = Math.min(200, Math.max(1, Math.trunc(limit)))
  const body = await request<{ items?: Array<Record<string, unknown>>; offset?: number; limit?: number; total?: number; has_more?: boolean }>(`/api/v1/admin/mcp-tokens?offset=${boundedOffset}&limit=${boundedLimit}`, token)
  return pageResult((body.items ?? []).map(mapToken), body, boundedOffset, boundedLimit)
}

export async function issueMcpToken(token: string, payload: { principal_id?: string; display_name?: string; expires_in_seconds?: number; scopes?: string[]; machine_permissions: Record<string, string[]> }): Promise<McpToken & { token: string }> {
  const body = await request<Record<string, unknown>>('/api/v1/admin/mcp-tokens', token, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(payload) })
  return { ...mapToken(body), token: String(body.token ?? '') }
}

export async function revokeMcpToken(token: string, tokenId: string): Promise<void> {
  await request(`/api/v1/admin/mcp-tokens/${encodeURIComponent(tokenId)}/revoke`, token, { method: 'POST' })
}

export type GeminiOAuthConfig = {
  oauthEnabled: boolean
  configured: boolean
  source: 'console' | 'env' | 'none'
  consoleConfigured: boolean
  envConfigured: boolean
  clientId: string
  secretHint: string
  redirectUris: string[]
  createdAt?: string
  updatedAt?: string
  envClientId: string
  envRedirectUris: string[]
  issuer: string
  mcpUrl: string
  authorizeUrl: string
  tokenUrl: string
  scopes: string[]
  clientSecret?: string
  created?: boolean
  secretRotated?: boolean
  disabled?: boolean
}

function mapGeminiOAuthConfig(body: Record<string, unknown>): GeminiOAuthConfig {
  const rawSource = String(body.source ?? 'none')
  const source: 'console' | 'env' | 'none' = rawSource === 'console' || rawSource === 'env' ? rawSource : 'none'
  return {
    oauthEnabled: body.oauth_enabled === undefined ? true : Boolean(body.oauth_enabled),
    configured: Boolean(body.configured),
    source,
    consoleConfigured: Boolean(body.console_configured),
    envConfigured: Boolean(body.env_configured),
    clientId: String(body.client_id ?? ''),
    secretHint: String(body.secret_hint ?? ''),
    redirectUris: Array.isArray(body.redirect_uris) ? body.redirect_uris.map(String) : [],
    createdAt: body.created_at ? String(body.created_at) : undefined,
    updatedAt: body.updated_at ? String(body.updated_at) : undefined,
    envClientId: String(body.env_client_id ?? ''),
    envRedirectUris: Array.isArray(body.env_redirect_uris) ? body.env_redirect_uris.map(String) : [],
    issuer: String(body.issuer ?? ''),
    mcpUrl: String(body.mcp_url ?? ''),
    authorizeUrl: String(body.authorize_url ?? ''),
    tokenUrl: String(body.token_url ?? ''),
    scopes: Array.isArray(body.scopes) && body.scopes.length > 0
      ? body.scopes.map(String)
      : ['mcp:read', 'mcp:execute', 'offline_access'],
    clientSecret: body.client_secret ? String(body.client_secret) : undefined,
    created: body.created === undefined ? undefined : Boolean(body.created),
    secretRotated: body.secret_rotated === undefined ? undefined : Boolean(body.secret_rotated),
    disabled: body.disabled === undefined ? undefined : Boolean(body.disabled),
  }
}

export async function getGeminiOAuthConfig(token: string): Promise<GeminiOAuthConfig> {
  const body = await request<Record<string, unknown>>('/api/v1/admin/oauth/gemini', token)
  return mapGeminiOAuthConfig(body)
}

export async function configureGeminiOAuth(
  token: string,
  payload: { redirect_uris: string[]; rotate_secret?: boolean },
): Promise<GeminiOAuthConfig> {
  const body = await request<Record<string, unknown>>('/api/v1/admin/oauth/gemini', token, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(payload),
  })
  return mapGeminiOAuthConfig(body)
}

export async function disableGeminiOAuth(token: string): Promise<GeminiOAuthConfig> {
  const body = await request<Record<string, unknown>>('/api/v1/admin/oauth/gemini', token, {
    method: 'DELETE',
  })
  return mapGeminiOAuthConfig(body)
}

export type OAuthClient = {
  clientId: string
  displayName: string
  clientType: 'confidential' | 'public'
  registrationSource: 'console' | 'dcr' | 'env'
  secretHint: string
  redirectUris: string[]
  extraFormOrigins: string[]
  refreshTokenPolicy: 'reuse' | 'rotate'
  enabled: boolean
  createdAt?: string
  updatedAt?: string
}

export type OAuthClientInventory = {
  oauthEnabled: boolean
  dcrEnabled: boolean
  issuer: string
  mcpUrl: string
  authorizeUrl: string
  tokenUrl: string
  registrationUrl: string
  scopes: string[]
  clients: OAuthClient[]
}

export type OAuthClientMutation = OAuthClient & {
  clientSecret?: string
}

function mapOAuthClient(item: Record<string, unknown>): OAuthClient {
  const rawType = String(item.client_type ?? 'confidential').toLowerCase()
  const rawSource = String(item.registration_source ?? 'console').toLowerCase()
  const rawPolicy = String(item.refresh_token_policy ?? 'reuse').toLowerCase()
  return {
    clientId: String(item.client_id ?? ''),
    displayName: String(item.display_name ?? ''),
    clientType: rawType === 'public' ? 'public' : 'confidential',
    registrationSource: rawSource === 'dcr' ? 'dcr' : rawSource === 'env' ? 'env' : 'console',
    secretHint: String(item.secret_hint ?? ''),
    redirectUris: Array.isArray(item.redirect_uris) ? item.redirect_uris.map(String) : [],
    extraFormOrigins: Array.isArray(item.extra_form_origins) ? item.extra_form_origins.map(String) : [],
    refreshTokenPolicy: rawPolicy === 'rotate' ? 'rotate' : 'reuse',
    enabled: item.enabled === undefined ? true : Boolean(item.enabled),
    createdAt: item.created_at ? String(item.created_at) : undefined,
    updatedAt: item.updated_at ? String(item.updated_at) : undefined,
  }
}

function mapOAuthInventory(body: Record<string, unknown>): OAuthClientInventory {
  return {
    oauthEnabled: body.oauth_enabled === undefined ? true : Boolean(body.oauth_enabled),
    dcrEnabled: body.dcr_enabled === undefined ? true : Boolean(body.dcr_enabled),
    issuer: String(body.issuer ?? ''),
    mcpUrl: String(body.mcp_url ?? ''),
    authorizeUrl: String(body.authorize_url ?? ''),
    tokenUrl: String(body.token_url ?? ''),
    registrationUrl: String(body.registration_url ?? ''),
    scopes: Array.isArray(body.scopes) && body.scopes.length > 0
      ? body.scopes.map(String)
      : ['mcp:read', 'mcp:execute', 'offline_access'],
    clients: Array.isArray(body.clients)
      ? body.clients.map((entry) => mapOAuthClient(entry as Record<string, unknown>))
      : [],
  }
}

export async function listOAuthClients(token: string): Promise<OAuthClientInventory> {
  const body = await request<Record<string, unknown>>('/api/v1/admin/oauth/clients', token)
  return mapOAuthInventory(body)
}

export async function createOAuthClient(
  token: string,
  payload: {
    display_name: string
    client_type: 'confidential' | 'public'
    redirect_uris: string[]
    extra_form_origins?: string[]
    refresh_token_policy?: 'reuse' | 'rotate'
  },
): Promise<OAuthClientMutation> {
  const body = await request<Record<string, unknown>>('/api/v1/admin/oauth/clients', token, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(payload),
  })
  return {
    ...mapOAuthClient(body),
    clientSecret: body.client_secret ? String(body.client_secret) : undefined,
  }
}

export async function updateOAuthClient(
  token: string,
  clientId: string,
  payload: {
    display_name?: string
    redirect_uris?: string[]
    extra_form_origins?: string[]
    refresh_token_policy?: 'reuse' | 'rotate'
    enabled?: boolean
  },
): Promise<OAuthClient> {
  const body = await request<Record<string, unknown>>(
    `/api/v1/admin/oauth/clients/${encodeURIComponent(clientId)}`,
    token,
    {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
    },
  )
  return mapOAuthClient(body)
}

export async function rotateOAuthClientSecret(token: string, clientId: string): Promise<OAuthClientMutation> {
  const body = await request<Record<string, unknown>>(
    `/api/v1/admin/oauth/clients/${encodeURIComponent(clientId)}/rotate-secret`,
    token,
    { method: 'POST' },
  )
  return {
    ...mapOAuthClient(body),
    clientSecret: body.client_secret ? String(body.client_secret) : undefined,
  }
}

export async function deleteOAuthClient(token: string, clientId: string): Promise<{ clientId: string; deleted: boolean }> {
  const body = await request<Record<string, unknown>>(
    `/api/v1/admin/oauth/clients/${encodeURIComponent(clientId)}`,
    token,
    { method: 'DELETE' },
  )
  return { clientId: String(body.client_id ?? clientId), deleted: Boolean(body.deleted) }
}

export async function updateOAuthSettings(
  token: string,
  payload: { dcr_enabled: boolean },
): Promise<OAuthClientInventory> {
  const body = await request<Record<string, unknown>>('/api/v1/admin/oauth/settings', token, {
    method: 'PUT',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(payload),
  })
  return mapOAuthInventory(body)
}

function mapSession(item: Record<string, unknown>): ExecutionSession { return { principalId: String(item.principal_id ?? ''), sessionId: String(item.session_id ?? ''), conversationId: String(item.conversation_id ?? ''), machineId: String(item.machine_id ?? ''), status: String(item.status ?? ''), lastSeenAt: item.last_seen_at as string | undefined, expiresAt: item.expires_at as string | undefined, capability: item.capability as string | undefined, laneMode: item.lane_mode as string | undefined } }

export async function listExecutionSessions(token: string, principalId = ''): Promise<ExecutionSession[]> { const suffix = principalId.trim() ? `&principalId=${encodeURIComponent(principalId.trim())}` : ''; const body = await request<{ items?: Array<Record<string, unknown>> }>(`/api/v1/admin/execution-sessions?offset=0&limit=200${suffix}`, token); return (body.items ?? []).map(mapSession) }
export async function closeExecutionSession(token: string, principalId: string, sessionId: string): Promise<void> { await request('/api/v1/admin/execution-sessions/close', token, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ principal_id: principalId, session_id: sessionId }) }) }
export async function getQuota(token: string, principalId: string): Promise<Quota> { const body = await request<Record<string, unknown>>(`/api/v1/admin/quotas/${encodeURIComponent(principalId)}`, token); return { principalId: String(body.principal_id ?? principalId), activeTasks: Number(body.active_tasks ?? 0), maxActiveTasks: Number(body.max_active_tasks ?? 0), queuedTasks: Number(body.queued_tasks ?? 0), maxQueuedTasks: Number(body.max_queued_tasks ?? 0), activeSessions: Number(body.active_sessions ?? 0), maxSessions: Number(body.max_sessions ?? 0), transferBytes: Number(body.transfer_bytes ?? body.reserved_transfer_bytes ?? 0), maxTransferBytes: Number(body.max_transfer_bytes ?? 0), reservedTransferBytes: Number(body.reserved_transfer_bytes ?? body.transfer_bytes ?? 0), transferredTransferBytes: Number(body.transferred_transfer_bytes ?? 0) } }
