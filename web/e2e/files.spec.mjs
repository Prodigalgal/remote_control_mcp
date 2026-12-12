import { test, expect } from '@playwright/test'

const baseMachines = Array.from({ length: 50 }, (_, i) => ({ id: `machine-${i}`, name: `机器 ${String(i).padStart(2, '0')}`,
  hostname: `host-${i}`, os: 'linux', arch: 'amd64', version: 'test', default_cwd: '/srv', capabilities: ['files', 'file_transfer'],
  tags: i === 0 ? ['主力开发机'] : [], description: i === 0 ? '默认测试开发节点' : '', online: true }))
const entries = Array.from({ length: 55 }, (_, i) => ({ name: `中文${String(i).padStart(2, '0')}.txt`, path: `/srv/中文${String(i).padStart(2, '0')}.txt`,
  type: 'file', bytes: 100, modified_at: '2026-10-06T05:00:00Z', readable: true, writable: true }))

async function setup(page) {
  const machines = baseMachines.map(m => ({ ...m, tags: [...m.tags] }))
  const calls = [], credentials = [], metadataUpdates = [], tasks = new Map(), requests = new Map(); let sequence = 0, loseResponse = false
  let geminiState = {
    oauth_enabled: true, configured: false, source: 'none', console_configured: false, env_configured: false,
    client_id: '', secret_hint: '', redirect_uris: [], env_client_id: '', env_redirect_uris: [],
    issuer: 'https://remote-control-mcp-center.example.com',
    mcp_url: 'https://remote-control-mcp-center.example.com/mcp',
    authorize_url: 'https://remote-control-mcp-center.example.com/oauth/authorize',
    token_url: 'https://remote-control-mcp-center.example.com/oauth/token',
    scopes: ['mcp:read', 'mcp:execute', 'offline_access'],
  }
  let geminiSecretSeq = 0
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
    if (path === '/api/v1/admin/releases') return json({ items: [], available: true })
    if (path === '/api/v1/admin/oauth/gemini') {
      if (request.method() === 'GET') return json(geminiState)
      if (request.method() === 'POST') {
        const body = request.postDataJSON()
        const redirects = body.redirect_uris?.length ? body.redirect_uris : geminiState.redirect_uris
        const created = !geminiState.console_configured
        const rotated = Boolean(body.rotate_secret)
        const clientId = created ? 'rcm-gemini-fixed123456' : geminiState.client_id
        let secret = undefined
        if (created || rotated) {
          geminiSecretSeq += 1
          secret = `rcm_gs_test_secret_${geminiSecretSeq}`
        }
        geminiState = {
          ...geminiState,
          configured: true, source: 'console', console_configured: true,
          client_id: clientId,
          secret_hint: `rcm_gs_****000${geminiSecretSeq}`,
          redirect_uris: redirects,
        }
        return json(secret ? { ...geminiState, client_secret: secret, created, secret_rotated: created || rotated } : geminiState, created ? 201 : 200)
      }
      if (request.method() === 'DELETE') {
        geminiState = { ...geminiState, configured: false, source: 'none', console_configured: false, client_id: '', secret_hint: '', redirect_uris: [] }
        return json({ ...geminiState, disabled: true })
      }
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

test('Gemini OAuth client can be configured, updated, rotated and disabled from Console', async ({ page }) => {
  await setup(page)
  await page.getByRole('button', { name: '连接凭证', exact: true }).click()
  await page.getByRole('tab', { name: '接入指引' }).click()
  await page.getByRole('button', { name: 'Gemini 网页端 (免终端配置)' }).click()

  const redirectBox = page.getByLabel(/Google 回调地址/)
  await redirectBox.fill('https://oauth-redirect.googleusercontent.com/r/user_bound_custom-mcp-d286d82b275a70f8f5282480')
  await page.getByRole('button', { name: '保存并生成 Client ID / Secret' }).click()
  await expect(page.getByText('rcm-gemini-fixed123456', { exact: true })).toBeVisible()
  await expect(page.getByText('rcm_gs_test_secret_1', { exact: true })).toBeVisible()

  await redirectBox.fill('https://oauth-redirect.googleusercontent.com/r/user_bound_custom-mcp-d286d82b275a70f8f5282480\nhttps://oauth-redirect-test.googleusercontent.com/r/app-2')
  await page.getByRole('button', { name: '更新回调地址' }).click()
  await expect(page.getByText('rcm-gemini-fixed123456', { exact: true })).toBeVisible()

  page.once('dialog', dialog => dialog.accept())
  await page.getByRole('button', { name: '轮换 Secret' }).click()
  await expect(page.getByText('rcm_gs_test_secret_2', { exact: true })).toBeVisible()

  page.once('dialog', dialog => dialog.accept())
  await page.getByRole('button', { name: '停用', exact: true }).click()
  await expect(page.getByRole('button', { name: '保存并生成 Client ID / Secret' })).toBeVisible()
})

test('machine semantic tags and description can be edited and searched in MachinesView', async ({ page }) => {
  const fixture = await setup(page)
  await page.getByRole('button', { name: '机器', exact: true }).click()
  await expect(page.getByLabel('AI 语义名片')).toBeVisible()
  await expect(page.getByLabel('机器语义标签')).toHaveValue('主力开发机')
  await expect(page.getByLabel('机器用途备注')).toHaveValue('默认测试开发节点')

  await page.getByRole('button', { name: '+ 个人电脑' }).click()
  await page.getByLabel('机器用途备注').fill('主力 Windows 个人电脑，桌面存有月度财务报表')
  await page.getByRole('button', { name: '保存语义名片' }).click()

  await expect(page.locator('.data-table tbody tr').first()).toContainText('个人电脑')
  expect(fixture.metadataUpdates).toHaveLength(1)
  expect(fixture.metadataUpdates[0]).toEqual({
    machineId: 'machine-0',
    tags: ['主力开发机', '个人电脑'],
    description: '主力 Windows 个人电脑，桌面存有月度财务报表',
  })
})
