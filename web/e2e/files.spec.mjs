import { test, expect } from '@playwright/test'

const baseMachines = Array.from({ length: 50 }, (_, i) => ({ id: `machine-${i}`, name: `机器 ${String(i).padStart(2, '0')}`,
  hostname: `host-${i}`, os: 'linux', arch: 'amd64', version: 'test', default_cwd: '/srv', capabilities: ['files', 'file_transfer'],
  tags: i === 0 ? ['主力开发机'] : [], description: i === 0 ? '默认测试开发节点' : '', online: true,
  telemetry_enabled: true,
  telemetry: i === 0 ? {
    cpu_percent: 23.4,
    memory_used_bytes: 4 * 1024 * 1024 * 1024,
    memory_total_bytes: 16 * 1024 * 1024 * 1024,
    disk_free_bytes: 150 * 1024 * 1024 * 1024,
    disk_total_bytes: 500 * 1024 * 1024 * 1024,
    agent_rss_bytes: 24 * 1024 * 1024,
    agent_heap_used_bytes: 6 * 1024 * 1024,
    agent_heap_committed_bytes: 16 * 1024 * 1024,
    agent_cpu_percent: 0.2,
    agent_uptime_seconds: 3665,
    agent_threads: 14,
    host_load_1m: 0.42,
    host_cpu_cores: 8,
    host_uptime_seconds: 86400,
    active_tasks: 1,
    shell_sessions: 2,
    wake_transport: 'websocket',
    poll_rtt_ms: 18,
    gc_count: 4,
    gc_time_ms: 9,
    sampled_at: '2026-10-06T05:00:00Z',
  } : undefined }))
const entries = Array.from({ length: 55 }, (_, i) => ({ name: `中文${String(i).padStart(2, '0')}.txt`, path: `/srv/中文${String(i).padStart(2, '0')}.txt`,
  type: 'file', bytes: 100, modified_at: '2026-10-06T05:00:00Z', readable: true, writable: true }))

async function setup(page) {
  const machines = baseMachines.map(m => ({ ...m, tags: [...m.tags] }))
  const calls = [], credentials = [], metadataUpdates = [], tasks = new Map(), requests = new Map(); let sequence = 0, loseResponse = false
  let oauthDcrEnabled = true
  let globalTelemetryEnabled = true
  let oauthClientSeq = 0
  let oauthSecretSeq = 0
  const oauthClients = []
  const oauthInventory = () => ({
    oauth_enabled: true,
    dcr_enabled: oauthDcrEnabled,
    issuer: 'https://remote-control-mcp-center.example.com',
    mcp_url: 'https://remote-control-mcp-center.example.com/mcp',
    authorize_url: 'https://remote-control-mcp-center.example.com/oauth/authorize',
    token_url: 'https://remote-control-mcp-center.example.com/oauth/token',
    registration_url: 'https://remote-control-mcp-center.example.com/oauth/register',
    scopes: ['mcp:read', 'mcp:execute', 'offline_access'],
    clients: oauthClients,
  })
  const complete = (id, result) => ({ task: { id, machine_id: 'machine-0', kind: 'files', status: 'completed', change_sequence: 2, attempt: 1, output_bytes: 0 }, result })
  await page.route('**/api/v1/**', async route => {
    const request = route.request(), url = new URL(request.url()), path = url.pathname
    const json = (body, status = 200) => route.fulfill({ status, json: body }).catch(() => {})
    if (path.endsWith('/events')) { await new Promise(resolve => setTimeout(resolve, 1000)); return json({ cursor: 1, changed: false }) }
    if (path === '/api/v1/admin/machines') return json({ items: machines, has_more: false, total: 50 })
    const metadataMatch = path.match(/^\/api\/v1\/admin\/machines\/([^/]+)\/metadata$/)
    if (metadataMatch && request.method() === 'PUT') {
      const target = machines.find(item => item.id === decodeURIComponent(metadataMatch[1]))
      if (!target) return json({ error: 'machine not found' }, 404)
      const body = request.postDataJSON()
      target.tags = Array.isArray(body.tags) ? body.tags : []
      target.description = typeof body.description === 'string' ? body.description : ''
      metadataUpdates.push({ machineId: target.id, tags: [...target.tags], description: target.description })
      return json(target)
    }
    const configMatch = path.match(/^\/api\/v1\/admin\/machines\/([^/]+)\/config$/)
    if (configMatch) {
      if (request.method() === 'PUT') {
        const body = request.postDataJSON()
        const target = machines.find(item => item.id === decodeURIComponent(configMatch[1]))
        if (target && body.telemetry_enabled !== undefined) target.telemetry_enabled = Boolean(body.telemetry_enabled)
        return json({
          generation: (body.expected_generation ?? 1) + 1,
          poll_interval_ms: body.poll_interval_ms ?? 2000,
          max_concurrency: body.max_concurrency ?? 4,
          telemetry_enabled: body.telemetry_enabled ?? true,
          telemetry_interval_seconds: body.telemetry_interval_seconds ?? 30,
        })
      }
      return json({
        generation: 2,
        poll_interval_ms: 1500,
        max_concurrency: 4,
        telemetry_enabled: true,
        telemetry_interval_seconds: 30,
      })
    }
    const telemetryHistoryMatch = path.match(/^\/api\/v1\/admin\/machines\/([^/]+)\/telemetry\/history$/)
    if (telemetryHistoryMatch && request.method() === 'GET') {
      const targetId = decodeURIComponent(telemetryHistoryMatch[1])
      const hoursParam = Number(url.searchParams.get('hours') ?? 24)
      return json({
        machine_id: targetId,
        hours: hoursParam,
        bucket_seconds: 300,
        points: [
          {
            bucket_at: '2026-10-06T04:50:00Z',
            sampled_at: '2026-10-06T04:50:12Z',
            cpu_percent: 18.2,
            memory_used_bytes: 3.8 * 1024 * 1024 * 1024,
            memory_total_bytes: 16 * 1024 * 1024 * 1024,
            agent_rss_bytes: 22 * 1024 * 1024,
            agent_heap_used_bytes: 5 * 1024 * 1024,
            agent_threads: 8,
            host_load_1m: 0.35,
            poll_rtt_ms: 92,
            gc_count: 2,
            gc_time_ms: 4,
            wake_transport: 'websocket',
          },
          {
            bucket_at: '2026-10-06T04:55:00Z',
            sampled_at: '2026-10-06T04:55:12Z',
            cpu_percent: 23.4,
            memory_used_bytes: 4 * 1024 * 1024 * 1024,
            memory_total_bytes: 16 * 1024 * 1024 * 1024,
            agent_rss_bytes: 24 * 1024 * 1024,
            agent_heap_used_bytes: 6 * 1024 * 1024,
            agent_threads: 8,
            host_load_1m: 0.42,
            poll_rtt_ms: 108,
            gc_count: 4,
            gc_time_ms: 9,
            wake_transport: 'websocket',
          },
        ],
      })
    }
    if (path === '/api/v1/admin/telemetry/settings') {
      if (request.method() === 'PUT') {
        const body = request.postDataJSON()
        globalTelemetryEnabled = Boolean(body.enabled)
      }
      return json({ enabled: globalTelemetryEnabled })
    }
    if (path === '/api/v1/admin/releases') return json({ items: [], available: true })
    if (path === '/api/v1/admin/oauth/clients') {
      if (request.method() === 'GET') return json(oauthInventory())
      if (request.method() === 'POST') {
        const body = request.postDataJSON()
        oauthClientSeq += 1
        const clientId = `rcm-oauth-client-${oauthClientSeq}`
        const isPublic = body.client_type === 'public'
        let secret = undefined
        let hint = ''
        if (!isPublic) {
          oauthSecretSeq += 1
          secret = `rcm_os_test_secret_${oauthSecretSeq}`
          hint = `rcm_os_****000${oauthSecretSeq}`
        }
        const created = {
          client_id: clientId,
          display_name: body.display_name,
          client_type: isPublic ? 'public' : 'confidential',
          registration_source: 'console',
          secret_hint: hint,
          redirect_uris: body.redirect_uris ?? [],
          extra_form_origins: body.extra_form_origins ?? [],
          refresh_token_policy: body.refresh_token_policy ?? 'reuse',
          enabled: true,
          created_at: '2026-10-06T05:00:00Z',
          updated_at: '2026-10-06T05:00:00Z',
        }
        oauthClients.push(created)
        return json(secret ? { ...created, client_secret: secret } : created, 201)
      }
    }
    const rotateMatch = path.match(/^\/api\/v1\/admin\/oauth\/clients\/([^/]+)\/rotate-secret$/)
    if (rotateMatch && request.method() === 'POST') {
      const target = oauthClients.find(item => item.client_id === decodeURIComponent(rotateMatch[1]))
      if (!target) return json({ error: 'OAuth client not found' }, 404)
      oauthSecretSeq += 1
      const secret = `rcm_os_test_secret_${oauthSecretSeq}`
      target.secret_hint = `rcm_os_****000${oauthSecretSeq}`
      return json({ ...target, client_secret: secret })
    }
    const clientMatch = path.match(/^\/api\/v1\/admin\/oauth\/clients\/([^/]+)$/)
    if (clientMatch) {
      const targetId = decodeURIComponent(clientMatch[1])
      const idx = oauthClients.findIndex(item => item.client_id === targetId)
      if (idx < 0) return json({ error: 'OAuth client not found' }, 404)
      if (request.method() === 'PUT') {
        const body = request.postDataJSON()
        if (body.display_name) oauthClients[idx].display_name = body.display_name
        if (Array.isArray(body.redirect_uris)) oauthClients[idx].redirect_uris = body.redirect_uris
        if (body.refresh_token_policy) oauthClients[idx].refresh_token_policy = body.refresh_token_policy
        if (body.enabled !== undefined) oauthClients[idx].enabled = Boolean(body.enabled)
        return json(oauthClients[idx])
      }
      if (request.method() === 'DELETE') {
        oauthClients.splice(idx, 1)
        return json({ client_id: targetId, deleted: true })
      }
    }
    if (path === '/api/v1/admin/oauth/settings' && request.method() === 'PUT') {
      const body = request.postDataJSON()
      oauthDcrEnabled = Boolean(body.dcr_enabled)
      return json(oauthInventory())
    }
    if (path === '/api/v1/admin/mcp-tokens' && request.method() === 'POST') {
      const body = request.postDataJSON(); credentials.push(body)
      return json({ ...body, token_id: 'ui-test-credential', token: 'ui-test-issued' })
    }
    if (/^\/api\/v1\/admin\/(tasks|upgrades|audit)$/.test(path)) return json({ items: [], has_more: false })
    const recovered = path.match(/\/files\/requests\/([^/]+)$/)
    if (recovered) return requests.has(recovered[1]) ? json(tasks.get(requests.get(recovered[1]))) : json({ error: 'task not found' }, 404)
    const observed = path.match(/\/tasks\/([^/]+)\/files$/)
    if (observed) return json(tasks.get(observed[1]))
    if (path.endsWith('/files') && request.method() === 'POST') {
      const body = request.postDataJSON(), action = body.request; calls.push(action)
      const id = `task-${++sequence}`; let result = { operation: action.operation, path: action.path }
      if (action.operation === 'list' || action.operation === 'search') {
        const offset = action.offset ?? 0, limit = action.limit ?? 25
        result = { ...result, entries: entries.slice(offset, offset + limit), offset, next_offset: Math.min(entries.length, offset + limit),
          has_more: offset + limit < entries.length, scanned: entries.length, pattern: action.pattern }
      } else if (action.operation === 'read') result = { ...result, text: '中文内容😀', encoding: 'UTF-16LE', bom: true, has_more: false, next_cursor: 20, sha256: 'a'.repeat(64) }
      else if (action.operation === 'stat') result = { ...result, entry: entries.find(item => item.path === action.path) }
      const response = complete(id, result); tasks.set(id, response); requests.set(body.idempotency_key, id)
      if (loseResponse && action.operation === 'mkdir') { loseResponse = false; return route.abort('failed') }
      return json(response)
    }
    return json({ items: [] })
  })
  const login = async () => {
    await page.locator('#admin-token').fill('ui-test')
    await page.getByRole('button', { name: '登录并连接 Center' }).click()
    await page.getByRole('button', { name: '文件与工件', exact: true }).click()
  }
  await page.goto('/'); await login(); await expect(page.locator('.file-table tbody tr')).toHaveCount(25)
  return { calls, credentials, metadataUpdates, tasks, login, loseNextCreation() { loseResponse = true } }
}

test('Chinese directory pagination, machine selection and batch copy stay compact', async ({ page }, testInfo) => {
  const fixture = await setup(page)
  await expect(page.getByLabel('选择文件管理机器').locator('option')).toHaveCount(51)
  await page.getByRole('button', { name: '下一页', exact: true }).click()
  await expect(page.getByRole('button', { name: '中文25.txt', exact: true })).toBeVisible()
  await page.getByLabel('选择 中文25.txt', { exact: true }).check()
  await page.getByLabel('选择 中文26.txt', { exact: true }).check()
  await page.getByRole('button', { name: '复制', exact: true }).click()
  await page.getByLabel('目标目录', { exact: true }).fill('/srv/备份')
  await page.getByRole('button', { name: '执行', exact: true }).click()
  await expect(page.locator('dialog')).toHaveCount(0)
  const copies = fixture.calls.filter(item => item.operation === 'copy')
  expect(copies.map(item => item.destination_path)).toEqual(['/srv/备份/中文25.txt', '/srv/备份/中文26.txt'])
  await page.screenshot({ path: testInfo.outputPath('files-desktop.png'), fullPage: true })
  await page.setViewportSize({ width: 390, height: 844 })
  await expect(page.locator('.sidebar')).not.toBeInViewport()
  await expect(page.getByRole('button', { name: '上一级', exact: true })).toBeInViewport()
  await page.screenshot({ path: testInfo.outputPath('files-mobile.png'), fullPage: true })
})

test('text editor preserves BOM, encoding and the version conflict guard', async ({ page }) => {
  const fixture = await setup(page)
  await page.locator('.file-table tbody tr').filter({ hasText: '中文00.txt' }).getByRole('button', { name: '文本', exact: true }).click()
  await expect(page.getByLabel('保留 BOM')).toBeChecked()
  await expect(page.getByLabel('文件内容')).toHaveValue('中文内容😀')
  await page.getByLabel('文件内容').fill('编辑完成😀')
  page.once('dialog', dialog => dialog.accept())
  await page.getByRole('button', { name: '保存文件' }).click()
  await expect(page.locator('dialog')).toHaveCount(0)
  const write = fixture.calls.find(item => item.operation === 'write')
  expect(write).toMatchObject({ encoding: 'UTF-16LE', bom: true, expected_sha256: 'a'.repeat(64), content: '编辑完成😀', overwrite: true })
})

test('lost creation response is recovered after reload without repeating the mutation', async ({ page }) => {
  const fixture = await setup(page); fixture.loseNextCreation()
  await page.getByRole('button', { name: '新建目录', exact: true }).click()
  await page.getByLabel('完整目标路径', { exact: true }).fill('/srv/新建目录')
  await page.getByRole('button', { name: '执行', exact: true }).click()
  await expect(page.getByRole('button', { name: '核对原任务' })).toBeVisible()
  await page.reload(); await fixture.login()
  await expect(page.locator('.file-table tbody tr')).toHaveCount(25)
  expect(fixture.calls.filter(item => item.operation === 'mkdir')).toHaveLength(1)
  await expect(page.getByRole('button', { name: '核对原任务' })).toHaveCount(0)
})

test('credential file-management grants remain separate from transfers across machine pages', async ({ page }) => {
  const fixture = await setup(page)
  await page.getByRole('button', { name: '连接凭证', exact: true }).click()
  await page.getByLabel('为当前筛选机器批量选择文件管理', { exact: true }).check()
  await expect(page.locator('.permission-selection')).toContainText('50 台 · 50 项权限')
  await page.getByRole('button', { name: '创建连接凭证', exact: true }).click()
  await expect(page.getByText('ui-test-issued', { exact: true })).toBeVisible()
  expect(fixture.credentials).toHaveLength(1)
  const grants = Object.values(fixture.credentials[0].machine_permissions)
  expect(grants).toHaveLength(50)
  expect(grants.every(tools => tools.length === 1 && tools[0] === 'files')).toBe(true)
})

test('multiple OAuth clients and RFC 7591 DCR toggle can be managed independently from Console', async ({ page }) => {
  await setup(page)
  await page.getByRole('button', { name: '连接凭证', exact: true }).click()
  await page.getByRole('tab', { name: '接入与 OAuth 客户端' }).click()

  // Toggle DCR off then back on.
  const dcrSwitch = page.getByRole('switch', { name: '切换动态客户端注册开关' })
  await expect(dcrSwitch).toHaveAttribute('aria-checked', 'true')
  await dcrSwitch.click()
  await expect(dcrSwitch).toHaveAttribute('aria-checked', 'false')
  await dcrSwitch.click()
  await expect(dcrSwitch).toHaveAttribute('aria-checked', 'true')

  // Create two separate Google/Gemini account clients independently.
  await page.getByRole('button', { name: '新增客户端' }).click()
  await page.locator('#oauth-client-name').fill('Gemini 个人号')
  await page.locator('#oauth-client-redirects').fill('https://oauth-redirect.googleusercontent.com/r/user_bound_custom-mcp-personal')
  await page.getByRole('button', { name: '保存并生成凭据' }).click()
  await expect(page.getByText(/rcm-oauth-client-1/).first()).toBeVisible()
  await expect(page.getByText(/rcm_os_test_secret_1/)).toBeVisible()

  await page.getByRole('button', { name: '新增客户端' }).click()
  await page.locator('#oauth-client-name').fill('Gemini 工作号')
  await page.locator('#oauth-client-redirects').fill('https://oauth-redirect.googleusercontent.com/r/user_bound_custom-mcp-work')
  await page.getByRole('button', { name: '保存并生成凭据' }).click()
  await expect(page.getByText('Gemini 个人号', { exact: true })).toBeVisible()
  await expect(page.getByText('Gemini 工作号', { exact: true })).toBeVisible()

  // Edit callbacks and rotate secret for client 1 without touching client 2.
  const row1 = page.locator('[data-client-id="rcm-oauth-client-1"]')
  await row1.getByRole('button', { name: '编辑' }).click()
  await page.locator('#oauth-client-redirects').fill('https://oauth-redirect.googleusercontent.com/r/user_bound_custom-mcp-personal\nhttps://app.custom.example/cb')
  await page.getByRole('button', { name: '保存修改' }).click()
  await expect(row1).toContainText('2 条回调')

  page.once('dialog', dialog => dialog.accept())
  await row1.getByRole('button', { name: '轮换 Secret' }).click()
  await expect(page.getByText(/rcm_os_test_secret_3/)).toBeVisible()

  // Delete client 1; client 2 remains intact.
  page.once('dialog', dialog => dialog.accept())
  await row1.getByRole('button', { name: '删除' }).click()
  await expect(page.locator('[data-client-id="rcm-oauth-client-1"]')).toHaveCount(0)
  await expect(page.locator('[data-client-id="rcm-oauth-client-2"]')).toBeVisible()
})

test('machine workbench modal switches overview, files, tasks, and runtime tabs in place without leaving MachinesView', async ({ page }) => {
  const fixture = await setup(page)
  await page.getByRole('button', { name: '机器', exact: true }).click()
  await expect(page.locator('aside[aria-label="机器节点详情"]')).toHaveCount(0)
  await expect(page.locator('dialog')).toHaveCount(0)

  await expect(page.locator('.data-table tbody tr').first().getByLabel('实时资源水位摘要')).toContainText('RSS')
  await page.locator('.data-table tbody tr').first().getByRole('button', { name: '详情', exact: true }).click()
  const dialog = page.locator('dialog')
  await expect(dialog).toBeVisible()
  await expect(dialog.getByLabel('实时资源水位')).toContainText('23.4%')
  await expect(dialog.getByLabel('Agent 进程诊断遥测')).toContainText('24.0 MB')
  await expect(dialog.getByLabel('遥测趋势图表')).toBeVisible()
  await expect(dialog.getByLabel('遥测趋势图表')).toContainText('2 历史点')
  await dialog.getByLabel('趋势指标切换').getByRole('tab', { name: 'Poll RTT' }).click()
  await expect(dialog.getByLabel('遥测趋势图表')).toContainText('108 ms')
  await dialog.getByLabel('趋势指标切换').getByRole('tab', { name: 'GC 停顿' }).click()
  await expect(dialog.getByLabel('遥测趋势图表')).toContainText('5 ms')
  await expect(dialog.getByLabel('AI 语义名片')).toBeVisible()
  await expect(dialog.getByLabel('机器语义标签')).toHaveValue('主力开发机')
  await expect(dialog.getByLabel('机器用途备注')).toHaveValue('默认测试开发节点')

  await dialog.getByRole('button', { name: '+ 个人电脑' }).click()
  await dialog.getByLabel('机器用途备注').fill('主力 Windows 个人电脑，桌面存有月度财务报表')
  await dialog.getByRole('button', { name: '保存语义名片' }).click()

  // Switch to Files, Tasks, and Runtime tabs inside the same modal without navigating away.
  await dialog.getByRole('tab', { name: /浏览文件/ }).click()
  await expect(dialog.locator('.file-table tbody tr')).toHaveCount(25)
  await expect(dialog.getByLabel('选择文件管理机器')).toHaveCount(0)

  await dialog.getByRole('tab', { name: /下发任务/ }).click()
  await expect(dialog.getByLabel('机器任务执行工作台')).toBeVisible()

  await dialog.getByRole('tab', { name: /运行时参数/ }).click()
  await expect(dialog.getByLabel('机器运行时参数')).toBeVisible()
  await expect(dialog.locator('#wb-poll-interval')).toHaveValue('1500')
  await expect(dialog.getByRole('switch', { name: '切换单机遥测上报' })).toHaveAttribute('aria-checked', 'true')
  await expect(dialog.locator('#wb-telemetry-interval')).toHaveValue('30')

  await dialog.getByRole('button', { name: '关闭', exact: true }).click()
  await expect(page.locator('dialog')).toHaveCount(0)

  // Still on MachinesView with updated metadata visible.
  await expect(page.locator('section[aria-label="已注册机器列表"]')).toBeVisible()
  await expect(page.locator('.data-table tbody tr').first()).toContainText('个人电脑')
  await expect(page.locator('.data-table tbody tr').first()).toContainText('主力 Windows 个人电脑')
  expect(fixture.metadataUpdates).toHaveLength(1)
  expect(fixture.metadataUpdates[0]).toEqual({
    machineId: 'machine-0',
    tags: ['主力开发机', '个人电脑'],
    description: '主力 Windows 个人电脑，桌面存有月度财务报表',
  })
})

test('orthogonal themes, dark mode switch, high contrast switch, and clean file banner work independently', async ({ page }) => {
  await setup(page)
  // FilesView should not keep a persistent "最近任务已完成" banner after directory listing completes.
  await expect(page.locator('.file-task')).toHaveCount(0)

  // Enrollment is now an in-place modal, not a sidebar navigation tab.
  await expect(page.locator('.sidebar').getByRole('button', { name: '添加机器', exact: true })).toHaveCount(0)

  await page.locator('.sidebar').getByRole('button', { name: '系统设置', exact: true }).click()
  await expect(page.locator('section[aria-label="Agent 动态运行时参数"]')).toHaveCount(0)
  await expect(page.locator('.theme-gallery .theme-card')).toHaveCount(4)

  // Switch visual theme independently of dark/light mode.
  await page.locator('.theme-gallery').getByRole('radio', { name: /极简瑞士/ }).click()
  await expect(page.locator('html')).toHaveAttribute('data-theme', 'minimal')
  await expect(page.locator('html')).toHaveAttribute('data-mode', 'dark')

  // Toggle Dark Mode switch independently -> keeps minimal theme in light mode.
  await page.getByRole('switch', { name: '切换深色模式' }).click()
  await expect(page.locator('html')).toHaveAttribute('data-theme', 'minimal')
  await expect(page.locator('html')).toHaveAttribute('data-mode', 'light')

  // Toggle High Contrast switch independently.
  await page.getByRole('switch', { name: '切换高对比度模式' }).click()
  await expect(page.locator('html')).toHaveAttribute('data-high-contrast', 'true')

  // Toggle Global Telemetry switch remotely.
  const globalTelemetrySwitch = page.getByRole('switch', { name: '切换全局遥测总开关' })
  await expect(globalTelemetrySwitch).toHaveAttribute('aria-checked', 'true')
  await globalTelemetrySwitch.click()
  await expect(globalTelemetrySwitch).toHaveAttribute('aria-checked', 'false')
  await globalTelemetrySwitch.click()
  await expect(globalTelemetrySwitch).toHaveAttribute('aria-checked', 'true')
})
