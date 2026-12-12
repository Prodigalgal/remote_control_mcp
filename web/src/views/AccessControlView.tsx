import { useCallback, useEffect, useMemo, useState } from 'react'
import { InfoIcon, KeyIcon, LockIcon, PlusIcon, RefreshCwIcon } from '../icons/Icons'
import { CopyButton } from '../components/CopyButton'
import { StatusBadge } from '../components/StatusBadge'
import { EmptyState } from '../components/EmptyState'
import { useToast } from '../components/ToastProvider'
import { MachinePermissionPicker, TOOL_OPTIONS } from '../components/MachinePermissionPicker'
import {
  AdminApiError,
  createOAuthClient,
  deleteOAuthClient,
  issueMcpToken,
  listMcpTokens,
  listOAuthClients,
  revokeMcpToken,
  rotateOAuthClientSecret,
  updateOAuthClient,
  updateOAuthSettings,
  type Machine,
  type McpToken,
  type OAuthClient,
  type OAuthClientInventory,
} from '../api'
import { formatDate } from '../lib/format'

interface AccessControlViewProps {
  token: string
  machines: Machine[]
}

const TOOL_LABELS = Object.fromEntries(TOOL_OPTIONS.map((tool) => [tool.id, tool.label])) as Record<string, string>
const LOOPBACK_HOSTS = new Set(['127.0.0.1', 'localhost', '::1', '[::1]'])

function defaultCenterOrigin(): string {
  const configured = import.meta.env.VITE_RCM_CENTER_URL?.trim()
  if (configured) return configured.replace(/\/+$/, '')
  return window.location.origin.replace(/-console(?=\.)/, '-center').replace(/\/+$/, '')
}

function validateGenericRedirectUri(raw: string): string | null {
  if (raw.length > 2048) return '地址过长（上限 2048 字符）'
  if (raw.includes('*')) return '不能包含通配符 *，请填写精确回调地址'
  let parsed: URL
  try {
    parsed = new URL(raw)
  } catch {
    return '不是合法的 URL'
  }
  if (parsed.username || parsed.password || parsed.search || parsed.hash) {
    return '不能包含账号信息、查询参数或 # 片段'
  }
  const host = parsed.hostname.toLowerCase()
  if (parsed.protocol === 'https:') {
    return host ? null : '缺少有效域名'
  }
  if (parsed.protocol === 'http:') {
    return LOOPBACK_HOSTS.has(host)
      ? null
      : '非 https:// 回调仅允许本机环回地址（http://127.0.0.1 或 http://localhost）'
  }
  return '仅支持 https:// 或本机环回 http://127.0.0.1 / http://localhost'
}

function parseRedirectUris(raw: string): { valid: string[]; invalid: Array<{ value: string; reason: string }> } {
  const items = raw.split(/[\s,]+/).map((item) => item.trim()).filter(Boolean)
  const seen = new Set<string>()
  const valid: string[] = []
  const invalid: Array<{ value: string; reason: string }> = []
  for (const item of items) {
    if (seen.has(item)) continue
    seen.add(item)
    const reason = validateGenericRedirectUri(item)
    if (reason) invalid.push({ value: item, reason })
    else valid.push(item)
  }
  return { valid, invalid }
}

function sourceBadgeMeta(source: OAuthClient['registrationSource']): { label: string; tone: 'cyan' | 'purple' | 'muted' } {
  if (source === 'dcr') return { label: 'DCR 自动', tone: 'purple' }
  if (source === 'env') return { label: '环境变量', tone: 'muted' }
  return { label: 'Console', tone: 'cyan' }
}

export function AccessControlView({ token, machines }: AccessControlViewProps) {
  const notify = useToast()
  const [displayName, setDisplayName] = useState('AI 客户端')
  const [expires, setExpires] = useState('2592000')
  const [tokens, setTokens] = useState<McpToken[]>([])
  const [rightTab, setRightTab] = useState<'tokens' | 'guide'>('tokens')
  const [authGuideMode, setAuthGuideMode] = useState<'oauth' | 'bearer'>('oauth')
  const [centerBase, setCenterBase] = useState(defaultCenterOrigin)
  const [centerBaseEdited, setCenterBaseEdited] = useState(false)
  const [tokenFilter, setTokenFilter] = useState<'all' | 'active' | 'revoked'>('all')
  const [permissions, setPermissions] = useState<Record<string, string[]>>({})
  const [issued, setIssued] = useState('')
  const [issuedName, setIssuedName] = useState('')
  const [busy, setBusy] = useState(false)

  // Vendor-agnostic OAuth clients inventory & editor state
  const [oauthInventory, setOauthInventory] = useState<OAuthClientInventory | null>(null)
  const [oauthApiSupported, setOauthApiSupported] = useState(true)
  const [oauthBusy, setOauthBusy] = useState(false)
  const [editorMode, setEditorMode] = useState<'closed' | 'create' | 'edit'>('closed')
  const [editingClientId, setEditingClientId] = useState('')
  const [clientNameInput, setClientNameInput] = useState('')
  const [clientTypeInput, setClientTypeInput] = useState<'confidential' | 'public'>('confidential')
  const [clientRedirectsInput, setClientRedirectsInput] = useState('')
  const [clientRefreshPolicy, setClientRefreshPolicy] = useState<'reuse' | 'rotate'>('reuse')
  const [redirectPlaceholder, setRedirectPlaceholder] = useState(
    'https://oauth-redirect.googleusercontent.com/r/user_bound_custom-mcp-...',
  )
  const [revealedSecret, setRevealedSecret] = useState<{
    clientId: string
    displayName: string
    secret: string
    reason: 'created' | 'rotated'
  } | null>(null)

  const refreshOAuthClients = useCallback(async (announceError = false) => {
    if (!token.trim()) return
    try {
      const inventory = await listOAuthClients(token)
      setOauthApiSupported(true)
      setOauthInventory(inventory)
      if (inventory.issuer && !centerBaseEdited) {
        setCenterBase(inventory.issuer.replace(/\/+$/, ''))
      }
    } catch (error) {
      if (error instanceof AdminApiError && (error.status === 404 || error.status === 405 || error.status === 501)) {
        setOauthApiSupported(false)
        return
      }
      if (announceError) {
        notify(error instanceof Error ? error.message : '读取 OAuth 客户端列表失败', 'error')
      }
    }
  }, [token, centerBaseEdited, notify])

  const refresh = useCallback(async (announceSuccess = false) => {
    if (!token.trim()) return
    try {
      setTokens((await listMcpTokens(token)).items)
      if (announceSuccess) notify('连接凭证已刷新', 'success')
    } catch (error) {
      notify(error instanceof Error ? error.message : '读取连接凭证失败', 'error')
    }
  }, [token, notify])

  useEffect(() => {
    void refresh()
    void refreshOAuthClients(false)
  }, [refresh, refreshOAuthClients])

  const selected = useMemo(
    () => Object.fromEntries(Object.entries(permissions).filter(([, tools]) => tools.length > 0)),
    [permissions],
  )
  const selectedCount = Object.values(selected).reduce((count, tools) => count + tools.length, 0)

  const filteredTokens = useMemo(() => tokens.filter((item) => {
    if (tokenFilter === 'active') return !item.revokedAt
    if (tokenFilter === 'revoked') return Boolean(item.revokedAt)
    return true
  }), [tokens, tokenFilter])

  const normalizedCenter = (centerBase.trim() || oauthInventory?.issuer || defaultCenterOrigin()).replace(/\/+$/, '')
  const mcpUrl = `${normalizedCenter}/mcp`
  const authorizeUrl = `${normalizedCenter}/oauth/authorize`
  const tokenUrl = `${normalizedCenter}/oauth/token`
  const registerUrl = `${normalizedCenter}/oauth/register`
  const oauthScopesText = (oauthInventory?.scopes?.length ? oauthInventory.scopes : ['mcp:read', 'mcp:execute', 'offline_access']).join(' ')
  const parsedRedirects = useMemo(() => parseRedirectUris(clientRedirectsInput), [clientRedirectsInput])
  const tokenPlaceholder = issued || '<粘贴刚复制的 RCM 连接凭证>'

  const bearerHeader = `Authorization: Bearer ${tokenPlaceholder}`
  const genericJsonConfig = JSON.stringify(
    {
      mcpServers: {
        'remote-control-mcp': {
          url: mcpUrl,
          headers: {
            Authorization: `Bearer ${tokenPlaceholder}`,
          },
        },
      },
    },
    null,
    2,
  )
  const codexTomlConfig = `[mcp_servers.remote_control_mcp]
url = "${mcpUrl}"
bearer_token_env_var = "RCM_MCP_TOKEN"`

  const issue = async (event: React.FormEvent) => {
    event.preventDefault()
    if (!token.trim() || !displayName.trim() || selectedCount === 0) {
      notify('至少为一台机器选择一个工具。', 'warning')
      return
    }
    setBusy(true)
    setIssued('')
    try {
      const trimmedName = displayName.trim()
      const result = await issueMcpToken(token, {
        principal_id: 'owner',
        display_name: trimmedName,
        expires_in_seconds: Number(expires),
        scopes: ['mcp:read', 'mcp:execute'],
        machine_permissions: selected,
      })
      setIssued(result.token)
      setIssuedName(trimmedName)
      const lower = trimmedName.toLowerCase()
      if (lower.includes('codex') || lower.includes('cli') || lower.includes('bearer') || lower.includes('script')) {
        setAuthGuideMode('bearer')
      } else {
        setAuthGuideMode('oauth')
      }
      setRightTab('guide')
      notify(`凭证已创建：授权 ${Object.keys(selected).length} 台机器、${selectedCount} 项工具权限。明文仅显示一次，右侧已切换至接入指引。`, 'success')
      setPermissions({})
      await refresh()
    } catch (error) {
      notify(error instanceof Error ? error.message : '创建连接凭证失败', 'error')
    } finally {
      setBusy(false)
    }
  }

  const revoke = async (tokenId: string) => {
    if (!window.confirm('撤销后，使用此凭证（含关联的 OAuth 会话）的连接都将立即失效。确定撤销吗？')) return
    setBusy(true)
    try {
      await revokeMcpToken(token, tokenId)
      await refresh()
      notify('凭证已撤销。', 'success')
    } catch (error) {
      notify(error instanceof Error ? error.message : '撤销凭证失败', 'error')
    } finally {
      setBusy(false)
    }
  }

  const openCreateClient = (preset: 'gemini' | 'web' | 'local' = 'gemini') => {
    const existingCount = oauthInventory?.clients.length ?? 0
    setEditorMode('create')
    setEditingClientId('')
    if (preset === 'gemini') {
      setClientNameInput(existingCount > 0 ? `Gemini 账号 ${existingCount + 1}` : 'Gemini 账号 1')
      setClientTypeInput('confidential')
      setClientRefreshPolicy('reuse')
      setRedirectPlaceholder('https://oauth-redirect.googleusercontent.com/r/user_bound_custom-mcp-...')
    } else if (preset === 'local') {
      setClientNameInput('本机桌面 / CLI 客户端')
      setClientTypeInput('public')
      setClientRefreshPolicy('rotate')
      setRedirectPlaceholder('http://127.0.0.1:8765/oauth/callback')
    } else {
      setClientNameInput('自定义 OAuth 客户端')
      setClientTypeInput('confidential')
      setClientRefreshPolicy('reuse')
      setRedirectPlaceholder('https://client.example.com/oauth/callback')
    }
    setClientRedirectsInput('')
  }

  const openEditClient = (client: OAuthClient) => {
    setEditorMode('edit')
    setEditingClientId(client.clientId)
    setClientNameInput(client.displayName)
    setClientTypeInput(client.clientType)
    setClientRedirectsInput(client.redirectUris.join('\n'))
    setClientRefreshPolicy(client.refreshTokenPolicy)
    setRedirectPlaceholder('https://example.com/oauth/callback')
  }

  const closeEditor = () => {
    setEditorMode('closed')
    setEditingClientId('')
    setClientNameInput('')
    setClientRedirectsInput('')
  }

  const submitClientForm = async (event: React.FormEvent) => {
    event.preventDefault()
    if (!token.trim()) return
    const trimmedName = clientNameInput.trim()
    if (!trimmedName) {
      notify('请填写客户端名称（便于区分多个账号或平台）。', 'warning')
      return
    }
    if (parsedRedirects.invalid.length > 0) {
      notify(`回调地址格式无效：${parsedRedirects.invalid[0].reason}`, 'warning')
      return
    }
    if (parsedRedirects.valid.length === 0) {
      notify('请填写至少一条精确 HTTPS 或本机环回回调地址。', 'warning')
      return
    }

    setOauthBusy(true)
    try {
      if (editorMode === 'create') {
        const created = await createOAuthClient(token, {
          display_name: trimmedName,
          client_type: clientTypeInput,
          redirect_uris: parsedRedirects.valid,
          refresh_token_policy: clientRefreshPolicy,
        })
        if (created.clientSecret) {
          setRevealedSecret({
            clientId: created.clientId,
            displayName: created.displayName,
            secret: created.clientSecret,
            reason: 'created',
          })
          notify(`客户端「${created.displayName}」已创建！请立即复制 Client ID 与 Secret。`, 'success')
        } else {
          notify(`公开 PKCE 客户端「${created.displayName}」已创建，可立即连接。`, 'success')
        }
      } else if (editorMode === 'edit' && editingClientId) {
        await updateOAuthClient(token, editingClientId, {
          display_name: trimmedName,
          redirect_uris: parsedRedirects.valid,
          refresh_token_policy: clientRefreshPolicy,
        })
        notify(`客户端「${trimmedName}」配置已更新，已有 Client ID / Secret 保持不变。`, 'success')
      }
      closeEditor()
      await refreshOAuthClients(false)
    } catch (error) {
      notify(error instanceof Error ? error.message : '保存 OAuth 客户端失败', 'error')
    } finally {
      setOauthBusy(false)
    }
  }

  const handleRotateSecret = async (client: OAuthClient) => {
    if (!window.confirm(`确认轮换「${client.displayName}」的 Client Secret？Client ID 保持不变，旧 Secret 将立即失效，其他客户端不受影响。`)) {
      return
    }
    setOauthBusy(true)
    try {
      const rotated = await rotateOAuthClientSecret(token, client.clientId)
      if (rotated.clientSecret) {
        setRevealedSecret({
          clientId: rotated.clientId,
          displayName: rotated.displayName,
          secret: rotated.clientSecret,
          reason: 'rotated',
        })
      }
      await refreshOAuthClients(false)
      notify(`「${client.displayName}」Client Secret 已轮换，请将新 Secret 更新到该客户端。`, 'success')
    } catch (error) {
      notify(error instanceof Error ? error.message : '轮换 Client Secret 失败', 'error')
    } finally {
      setOauthBusy(false)
    }
  }

  const handleToggleEnabled = async (client: OAuthClient) => {
    const nextEnabled = !client.enabled
    if (!nextEnabled && !window.confirm(`停用「${client.displayName}」将立即吊销该客户端已签发的 OAuth 令牌（不影响其他客户端）。确定停用吗？`)) {
      return
    }
    setOauthBusy(true)
    try {
      await updateOAuthClient(token, client.clientId, { enabled: nextEnabled })
      await refreshOAuthClients(false)
      notify(nextEnabled ? `已重新启用「${client.displayName}」。` : `已停用「${client.displayName}」并吊销其令牌。`, 'success')
    } catch (error) {
      notify(error instanceof Error ? error.message : '更新客户端状态失败', 'error')
    } finally {
      setOauthBusy(false)
    }
  }

  const handleDeleteClient = async (client: OAuthClient) => {
    if (!window.confirm(`删除「${client.displayName}」(${client.clientId}) 将永久移除该注册记录并吊销其 OAuth 令牌，不会影响其他客户端。确定删除吗？`)) {
      return
    }
    setOauthBusy(true)
    try {
      await deleteOAuthClient(token, client.clientId)
      if (revealedSecret?.clientId === client.clientId) setRevealedSecret(null)
      if (editingClientId === client.clientId) closeEditor()
      await refreshOAuthClients(false)
      notify(`已删除 OAuth 客户端「${client.displayName}」。`, 'success')
    } catch (error) {
      notify(error instanceof Error ? error.message : '删除 OAuth 客户端失败', 'error')
    } finally {
      setOauthBusy(false)
    }
  }

  const handleToggleDcr = async () => {
    if (!oauthInventory) return
    const nextDcr = !oauthInventory.dcrEnabled
    setOauthBusy(true)
    try {
      const updated = await updateOAuthSettings(token, { dcr_enabled: nextDcr })
      setOauthInventory(updated)
      notify(
        nextDcr
          ? '已开启 RFC 7591 动态客户端注册（DCR），标准 MCP 客户端填入 /mcp 即可自动注册。'
          : '已关闭 RFC 7591 动态客户端注册（DCR），仅允许已注册客户端与 CIMD 接入。',
        'success',
      )
    } catch (error) {
      notify(error instanceof Error ? error.message : '更新 DCR 设置失败', 'error')
    } finally {
      setOauthBusy(false)
    }
  }

  const clients = oauthInventory?.clients ?? []

  return (
    <div className="workspace view-enter">
      {/* Side-by-Side Single-Viewport Credential Grant Studio & Vault / Connection Guide */}
      <div className="split-grid access-split">
        {/* Left Pane: Create Scoped MCP Credential */}
        <section className="glass-pane" aria-label="创建连接凭证">
          <header className="pane-header">
            <div className="pane-title-group">
              <KeyIcon size={15} style={{ color: 'var(--accent-primary)' }} />
              <h2 className="pane-title">签发 MCP 连接凭证</h2>
              <span className="pane-subtitle">按机器与工具粒度最小化授权</span>
            </div>

            <div style={{ display: 'flex', gap: 4, flexWrap: 'wrap' }}>
              {[
                { label: 'AI 客户端', mode: 'oauth' as const },
                { label: 'Gemini', mode: 'oauth' as const },
                { label: 'Claude / Cursor', mode: 'oauth' as const },
                { label: 'CLI / Bearer', mode: 'bearer' as const },
              ].map((preset) => (
                <button
                  key={preset.label}
                  type="button"
                  className={`btn btn-xs ${displayName === preset.label ? 'btn-primary' : 'btn-secondary'}`}
                  onClick={() => {
                    setDisplayName(preset.label)
                    setAuthGuideMode(preset.mode)
                  }}
                >
                  {preset.label}
                </button>
              ))}
            </div>
          </header>

          <form
            id="issue-credential-form"
            onSubmit={issue}
            className="pane-body"
            style={{ flex: 1, minHeight: 0, display: 'flex', flexDirection: 'column', gap: 10, overflow: 'hidden' }}
          >
            <div className="form-row" style={{ flex: '0 0 auto' }}>
              <div className="form-group" style={{ marginBottom: 0 }}>
                <label className="form-label" htmlFor="cred-name">凭证名称</label>
                <input
                  id="cred-name"
                  className="form-input"
                  value={displayName}
                  onChange={(event) => setDisplayName(event.target.value)}
                  required
                />
              </div>
              <div className="form-group" style={{ marginBottom: 0 }}>
                <label className="form-label" htmlFor="cred-expires">有效期</label>
                <select
                  id="cred-expires"
                  className="form-select"
                  value={expires}
                  onChange={(event) => setExpires(event.target.value)}
                >
                  <option value="2592000">30 天</option>
                  <option value="86400">1 天</option>
                  <option value="0">不过期，手动撤销</option>
                </select>
              </div>
            </div>

            {issued && (
              <div
                className="glass-subcard"
                style={{
                  flex: '0 0 auto',
                  borderColor: 'var(--accent-emerald-border)',
                  background: 'var(--accent-emerald-soft)',
                }}
              >
                <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 8, marginBottom: 5, flexWrap: 'wrap' }}>
                  <strong style={{ fontSize: 12, color: 'var(--accent-emerald)' }}>
                    {issuedName ? `${issuedName} 凭证已签发` : '凭证已签发'} · 明文仅显示本次，请立即复制
                  </strong>
                  <div style={{ display: 'flex', gap: 6 }}>
                    <CopyButton text={issued} label="复制凭证" size="sm" />
                    <button
                      type="button"
                      className="btn btn-secondary btn-xs"
                      onClick={() => setRightTab('guide')}
                    >
                      查看接入指引
                    </button>
                  </div>
                </div>
                <div className="font-mono" style={{ wordBreak: 'break-all', color: 'var(--text-primary)', fontSize: 12 }}>
                  {issued}
                </div>
              </div>
            )}

            <MachinePermissionPicker
              machines={machines}
              token={token}
              permissions={permissions}
              onChange={setPermissions}
              disabled={busy}
            />
          </form>

          <footer className="pane-footer" style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 10 }}>
            <span className="pane-subtitle">同一凭证同时支持 OAuth 换票与 Bearer 直连，撤销后全部即时失效</span>
            <button
              form="issue-credential-form"
              className="btn btn-primary btn-sm"
              type="submit"
              disabled={busy || !displayName.trim() || !token.trim() || selectedCount === 0}
            >
              创建连接凭证
            </button>
          </footer>
        </section>

        {/* Right Pane: Existing Credentials Vault & Platform-Agnostic OAuth / Bearer Guide */}
        <section className="glass-pane" aria-label="已有凭证与接入指引">
          <header className="pane-header" style={{ flexWrap: 'wrap' }}>
            <div className="segmented-group" role="tablist" aria-label="凭证管理与接入方式">
              <button
                type="button"
                role="tab"
                aria-selected={rightTab === 'tokens'}
                className={`segmented-btn ${rightTab === 'tokens' ? 'active' : ''}`}
                onClick={() => setRightTab('tokens')}
              >
                <LockIcon size={12} />
                <span>已有凭证</span>
                <b>{tokens.length}</b>
              </button>
              <button
                type="button"
                role="tab"
                aria-selected={rightTab === 'guide'}
                className={`segmented-btn ${rightTab === 'guide' ? 'active' : ''}`}
                onClick={() => setRightTab('guide')}
              >
                <InfoIcon size={12} />
                <span>接入与 OAuth 客户端</span>
              </button>
            </div>

            {rightTab === 'tokens' ? (
              <div style={{ display: 'flex', alignItems: 'center', gap: 6 }}>
                <div className="segmented-group" role="tablist" aria-label="凭证状态筛选">
                  <button
                    type="button"
                    role="tab"
                    aria-selected={tokenFilter === 'all'}
                    className={`segmented-btn ${tokenFilter === 'all' ? 'active' : ''}`}
                    onClick={() => setTokenFilter('all')}
                  >
                    全部
                  </button>
                  <button
                    type="button"
                    role="tab"
                    aria-selected={tokenFilter === 'active'}
                    className={`segmented-btn ${tokenFilter === 'active' ? 'active' : ''}`}
                    onClick={() => setTokenFilter('active')}
                  >
                    有效
                  </button>
                  <button
                    type="button"
                    role="tab"
                    aria-selected={tokenFilter === 'revoked'}
                    className={`segmented-btn ${tokenFilter === 'revoked' ? 'active' : ''}`}
                    onClick={() => setTokenFilter('revoked')}
                  >
                    已撤销
                  </button>
                </div>
                <button
                  type="button"
                  className="icon-btn"
                  onClick={() => void refresh(true)}
                  disabled={busy}
                  aria-label="刷新凭证"
                  title="刷新凭证"
                >
                  <RefreshCwIcon size={13} />
                </button>
              </div>
            ) : (
              <StatusBadge
                label={issued ? '已自动带入新凭证' : `${clients.length} 个 OAuth 客户端`}
                tone={issued ? 'good' : 'info'}
              />
            )}
          </header>

          {rightTab === 'tokens' ? (
            <div className="pane-scroll pane-body" style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
              {filteredTokens.length === 0 ? (
                <EmptyState
                  title={tokens.length === 0 ? '还没有连接凭证' : '当前筛选下无凭证'}
                  description="在左侧选择机器和工具签发凭证后，可切换到「接入与 OAuth 客户端」管理多账号 OAuth 客户端或复制 Bearer 配置"
                  action={{ label: '打开接入与 OAuth 管理', onClick: () => setRightTab('guide') }}
                />
              ) : (
                filteredTokens.map((item) => {
                  const machineCount = Object.keys(item.machinePermissions).length
                  const permCount = Object.values(item.machinePermissions).reduce((count, tools) => count + tools.length, 0)
                  return (
                    <div key={item.tokenId} className="glass-subcard" style={{ display: 'flex', flexDirection: 'column', gap: 6 }}>
                      <div style={{ display: 'flex', alignItems: 'flex-start', justifyContent: 'space-between', gap: 8 }}>
                        <div style={{ minWidth: 0 }}>
                          <strong style={{ color: 'var(--text-primary)', fontSize: 13 }}>{item.displayName || item.principalId}</strong>
                          <div className="pane-subtitle tabular" style={{ marginTop: 2 }}>
                            {item.principalId} · {item.revokedAt ? '已撤销' : item.expiresAt ? `到期 ${formatDate(item.expiresAt)}` : '不过期'}
                          </div>
                        </div>
                        <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexShrink: 0 }}>
                          <StatusBadge label={item.revokedAt ? '已撤销' : '有效'} tone={item.revokedAt ? 'muted' : 'good'} />
                          {!item.revokedAt && (
                            <button type="button" className="btn btn-danger btn-xs" onClick={() => void revoke(item.tokenId)} disabled={busy}>
                              撤销
                            </button>
                          )}
                        </div>
                      </div>

                      <details className="credential-permissions">
                        <summary className="tabular">{machineCount} 台机器 · {permCount} 项工具权限</summary>
                        <div style={{ display: 'grid', gap: 4, marginTop: 6, paddingTop: 6, borderTop: '1px solid var(--glass-border-subtle)' }}>
                          {Object.entries(item.machinePermissions).map(([mId, tools]) => {
                            const machine = machines.find((value) => value.id === mId)
                            return (
                              <div key={mId} style={{ color: 'var(--text-secondary)', fontSize: 11.5, overflowWrap: 'anywhere' }}>
                                <strong style={{ color: 'var(--text-primary)' }}>{machine?.name ?? mId}</strong>：
                                {tools.map((tool) => TOOL_LABELS[tool] ?? tool).join('、')}
                              </div>
                            )
                          })}
                        </div>
                      </details>
                    </div>
                  )
                })
              )}
            </div>
          ) : (
            <div className="pane-scroll pane-body" style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
              {/* Center Origin & Copyable MCP Endpoint */}
              <div className="glass-subcard" style={{ display: 'flex', flexDirection: 'column', gap: 6 }}>
                <div className="guide-snippet-head">
                  <label className="form-label" htmlFor="guide-center-origin" style={{ margin: 0 }}>
                    MCP Server 端点（所有平台通用）
                  </label>
                  <CopyButton text={mcpUrl} label="复制 /mcp" size="sm" />
                </div>
                <input
                  id="guide-center-origin"
                  className="form-input font-mono"
                  style={{ minHeight: 30, padding: '4px 10px', fontSize: 11.5 }}
                  value={centerBase}
                  onChange={(event) => {
                    setCenterBase(event.target.value)
                    setCenterBaseEdited(true)
                  }}
                  placeholder="https://remote-control-mcp-center.example.com"
                />
                <div className="pane-subtitle font-mono">Endpoint: {mcpUrl}</div>
              </div>

              {/* Protocol Mode Selector: Platform-Agnostic OAuth 2.1 vs Bearer Token */}
              <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 8, flexWrap: 'wrap' }}>
                <div className="segmented-group" role="tablist" aria-label="客户端认证方式">
                  <button
                    type="button"
                    role="tab"
                    aria-selected={authGuideMode === 'oauth'}
                    className={`segmented-btn ${authGuideMode === 'oauth' ? 'active' : ''}`}
                    onClick={() => setAuthGuideMode('oauth')}
                  >
                    OAuth 2.1 接入与客户端管理
                  </button>
                  <button
                    type="button"
                    role="tab"
                    aria-selected={authGuideMode === 'bearer'}
                    className={`segmented-btn ${authGuideMode === 'bearer' ? 'active' : ''}`}
                    onClick={() => setAuthGuideMode('bearer')}
                  >
                    Bearer 直连（CLI / 脚本）
                  </button>
                </div>
              </div>

              {authGuideMode === 'oauth' ? (
                <>
                  <div className="callout warning">
                    <InfoIcon size={15} />
                    <span>
                      <strong>授权区分：</strong>RCM 连接凭证仅在浏览器跳转打开的 <strong>Center 授权页</strong> 粘贴；不要把连接凭证填进 MCP URL 或 OAuth Client Secret。
                    </span>
                  </div>

                  {oauthInventory && !oauthInventory.oauthEnabled && (
                    <div className="callout warning">
                      <InfoIcon size={15} />
                      <span>
                        Center 当前未开启 OAuth（<code className="font-mono">RCM_CENTER_OAUTH_ENABLED=true</code>）。你仍可先管理客户端配置，开启 OAuth 后自动生效。
                      </span>
                    </div>
                  )}

                  {/* Card 1: Automatic Standards (RFC 7591 DCR + CIMD) */}
                  <div className="glass-subcard oauth-panel-card" aria-label="自动注册与标准协议">
                    <div className="oauth-toggle-row">
                      <div style={{ minWidth: 0 }}>
                        <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap' }}>
                          <strong style={{ fontSize: 12.5, color: 'var(--text-primary)' }}>
                            动态客户端注册（RFC 7591 DCR）
                          </strong>
                          <StatusBadge
                            label={
                              !oauthApiSupported
                                ? '等待 Center 升级'
                                : oauthInventory?.dcrEnabled !== false
                                  ? '已开启'
                                  : '已关闭'
                            }
                            tone={!oauthApiSupported ? 'muted' : oauthInventory?.dcrEnabled !== false ? 'good' : 'warning'}
                          />
                        </div>
                        <div className="pane-subtitle" style={{ marginTop: 2, whiteSpace: 'normal', lineHeight: 1.45 }}>
                          开启后 Claude / Cursor / VS Code / MCP Inspector 等标准客户端只需填写 <code className="font-mono">/mcp</code> 即可自动注册；ChatGPT (CIMD) 始终自动兼容。
                        </div>
                      </div>
                      <button
                        type="button"
                        role="switch"
                        aria-checked={oauthInventory?.dcrEnabled ?? true}
                        aria-label="切换动态客户端注册开关"
                        className={`oauth-switch ${oauthInventory?.dcrEnabled !== false ? 'on' : ''}`}
                        onClick={() => void handleToggleDcr()}
                        disabled={oauthBusy || !oauthApiSupported || !oauthInventory}
                      >
                        <span className="oauth-switch-thumb" />
                      </button>
                    </div>

                    <details className="oauth-endpoints-details">
                      <summary>展开标准 OAuth 端点与 Scope（手动填写时使用）</summary>
                      <div style={{ display: 'flex', flexDirection: 'column', gap: 5, marginTop: 7 }}>
                        {[
                          { label: 'Authorize', value: authorizeUrl },
                          { label: 'Token', value: tokenUrl },
                          { label: 'Register (DCR)', value: registerUrl },
                          { label: 'Scopes', value: oauthScopesText },
                        ].map((row) => (
                          <div key={row.label} style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 8 }}>
                            <span className="font-mono" style={{ fontSize: 11, overflowWrap: 'anywhere', color: 'var(--text-secondary)' }}>
                              <strong style={{ color: 'var(--text-primary)' }}>{row.label}:</strong> {row.value}
                            </span>
                            <CopyButton text={row.value} label="复制" size="sm" />
                          </div>
                        ))}
                      </div>
                    </details>
                  </div>

                  {/* Card 2: Multi-Client OAuth Registry (Unlimited accounts / platforms) */}
                  <div className="glass-subcard oauth-panel-card" aria-label="已注册 OAuth 客户端">
                    <div className="oauth-client-head">
                      <div style={{ display: 'flex', alignItems: 'center', gap: 6 }}>
                        <strong style={{ fontSize: 12.5, color: 'var(--text-primary)' }}>
                          已注册 OAuth 客户端
                        </strong>
                        <span className="pane-subtitle tabular">
                          {clients.length} 个
                        </span>
                      </div>
                      <div style={{ display: 'flex', alignItems: 'center', gap: 6 }}>
                        {oauthApiSupported && (
                          <>
                            <button
                              type="button"
                              className="btn btn-primary btn-xs"
                              onClick={() => openCreateClient('gemini')}
                              disabled={oauthBusy}
                            >
                              <PlusIcon size={12} />
                              <span>新增客户端</span>
                            </button>
                            <button
                              type="button"
                              className="icon-btn"
                              style={{ width: 24, height: 24 }}
                              onClick={() => void refreshOAuthClients(true)}
                              disabled={oauthBusy}
                              aria-label="刷新 OAuth 客户端列表"
                              title="刷新 OAuth 客户端列表"
                            >
                              <RefreshCwIcon size={12} />
                            </button>
                          </>
                        )}
                      </div>
                    </div>

                    {!oauthApiSupported ? (
                      <p className="pane-subtitle" style={{ margin: 0 }}>
                        当前连接的 Center 尚未升级到多客户端 OAuth 注册表版本，请待 Center 发布完成后刷新页面。
                      </p>
                    ) : (
                      <>
                        {/* One-time revealed secret banner after creation or rotation */}
                        {revealedSecret && (
                          <div className="oauth-secret-banner" role="status" aria-label="新生成的客户端密钥">
                            <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 8, flexWrap: 'wrap' }}>
                              <strong style={{ fontSize: 12, color: 'var(--accent-emerald)' }}>
                                「{revealedSecret.displayName}」{revealedSecret.reason === 'created' ? '已创建' : 'Secret 已轮换'} · 明文仅本次显示
                              </strong>
                              <button
                                type="button"
                                className="btn btn-secondary btn-xs"
                                onClick={() => setRevealedSecret(null)}
                              >
                                我已复制
                              </button>
                            </div>
                            <div className="oauth-client-id-bar">
                              <span className="font-mono" style={{ fontSize: 11.5, wordBreak: 'break-all' }}>
                                ID: {revealedSecret.clientId}
                              </span>
                              <CopyButton text={revealedSecret.clientId} label="复制 ID" size="sm" />
                            </div>
                            <div className="oauth-client-id-bar">
                              <span className="font-mono" style={{ fontSize: 11.5, wordBreak: 'break-all', color: 'var(--text-primary)' }}>
                                Secret: {revealedSecret.secret}
                              </span>
                              <CopyButton text={revealedSecret.secret} label="复制 Secret" size="sm" />
                            </div>
                          </div>
                        )}

                        {/* Inline Create / Edit Client Editor */}
                        {editorMode !== 'closed' && (
                          <form className="oauth-editor-card" onSubmit={submitClientForm} aria-label="编辑 OAuth 客户端表单">
                            <div className="oauth-client-head">
                              <strong style={{ fontSize: 12, color: 'var(--text-primary)' }}>
                                {editorMode === 'create' ? '新增 OAuth 客户端' : `编辑客户端 (${editingClientId})`}
                              </strong>
                              {editorMode === 'create' && (
                                <div style={{ display: 'flex', gap: 4, flexWrap: 'wrap' }}>
                                  <button type="button" className="btn btn-secondary btn-xs" onClick={() => openCreateClient('gemini')}>
                                    Gemini 账号
                                  </button>
                                  <button type="button" className="btn btn-secondary btn-xs" onClick={() => openCreateClient('web')}>
                                    通用 Web
                                  </button>
                                  <button type="button" className="btn btn-secondary btn-xs" onClick={() => openCreateClient('local')}>
                                    本机 PKCE
                                  </button>
                                </div>
                              )}
                            </div>

                            <div className="form-row">
                              <div className="form-group" style={{ marginBottom: 0 }}>
                                <label className="form-label" htmlFor="oauth-client-name">客户端名称</label>
                                <input
                                  id="oauth-client-name"
                                  className="form-input"
                                  value={clientNameInput}
                                  onChange={(event) => setClientNameInput(event.target.value)}
                                  placeholder="例如：Gemini 个人号 / 工作账号 / 自建前端"
                                  disabled={oauthBusy}
                                  required
                                />
                              </div>
                              <div className="form-group" style={{ marginBottom: 0 }}>
                                <label className="form-label" htmlFor="oauth-client-type">客户端类型</label>
                                <select
                                  id="oauth-client-type"
                                  className="form-select"
                                  value={clientTypeInput}
                                  onChange={(event) => setClientTypeInput(event.target.value === 'public' ? 'public' : 'confidential')}
                                  disabled={oauthBusy || editorMode === 'edit'}
                                >
                                  <option value="confidential">机密客户端（生成 Client Secret）</option>
                                  <option value="public">公开客户端（Public + PKCE）</option>
                                </select>
                              </div>
                            </div>

                            <div className="form-group" style={{ marginBottom: 0 }}>
                              <label className="form-label" htmlFor="oauth-client-redirects">
                                精确回调地址（每行或逗号分隔，支持任意 HTTPS 与 http://127.0.0.1 / localhost）
                              </label>
                              <textarea
                                id="oauth-client-redirects"
                                className="form-textarea font-mono"
                                rows={2}
                                value={clientRedirectsInput}
                                onChange={(event) => setClientRedirectsInput(event.target.value)}
                                placeholder={redirectPlaceholder}
                                disabled={oauthBusy}
                                required
                              />
                              {parsedRedirects.invalid.length > 0 ? (
                                <span style={{ fontSize: 11, color: 'var(--accent-rose)' }}>
                                  格式有误：{parsedRedirects.invalid[0].reason}
                                </span>
                              ) : parsedRedirects.valid.length > 0 ? (
                                <span style={{ fontSize: 11, color: 'var(--accent-emerald)' }}>
                                  已校验 {parsedRedirects.valid.length} 条合法回调地址
                                </span>
                              ) : (
                                <span className="pane-subtitle">
                                  多 Google 账号可各自创建一条独立客户端（互不干扰），或在单条中填写多条回调。
                                </span>
                              )}
                            </div>

                            <div className="oauth-client-actions">
                              <div style={{ display: 'flex', alignItems: 'center', gap: 6 }}>
                                <label className="form-label" htmlFor="oauth-refresh-policy" style={{ margin: 0 }}>
                                  Refresh 策略
                                </label>
                                <select
                                  id="oauth-refresh-policy"
                                  className="form-select"
                                  style={{ width: 'auto', minHeight: 28, padding: '2px 8px', fontSize: 11.5 }}
                                  value={clientRefreshPolicy}
                                  onChange={(event) => setClientRefreshPolicy(event.target.value === 'rotate' ? 'rotate' : 'reuse')}
                                  disabled={oauthBusy}
                                >
                                  <option value="reuse">兼容重复刷新（推荐 Web 平台）</option>
                                  <option value="rotate">每次刷新轮换令牌</option>
                                </select>
                              </div>

                              <div style={{ display: 'flex', gap: 6 }}>
                                <button type="button" className="btn btn-secondary btn-xs" onClick={closeEditor} disabled={oauthBusy}>
                                  取消
                                </button>
                                <button
                                  type="submit"
                                  className="btn btn-primary btn-xs"
                                  disabled={oauthBusy || !clientNameInput.trim() || parsedRedirects.valid.length === 0 || parsedRedirects.invalid.length > 0}
                                >
                                  {editorMode === 'create' ? '保存并生成凭据' : '保存修改'}
                                </button>
                              </div>
                            </div>
                          </form>
                        )}

                        {/* Registered Clients List */}
                        {clients.length === 0 ? (
                          <div className="pane-subtitle" style={{ padding: '6px 2px' }}>
                            暂无已注册客户端。需要接入多个 Google / Gemini 账号或任意手动注册 OAuth 平台时，点击右上角「新增客户端」。
                          </div>
                        ) : (
                          <div className="oauth-client-list">
                            {clients.map((client) => {
                              const sourceMeta = sourceBadgeMeta(client.registrationSource)
                              const readOnlyEnv = client.registrationSource === 'env'
                              return (
                                <div
                                  key={client.clientId}
                                  className={`oauth-client-row ${client.enabled ? '' : 'disabled'}`}
                                  data-client-id={client.clientId}
                                >
                                  <div className="oauth-client-head">
                                    <div style={{ display: 'flex', alignItems: 'center', gap: 6, minWidth: 0, flexWrap: 'wrap' }}>
                                      <strong style={{ fontSize: 12.5, color: 'var(--text-primary)' }}>
                                        {client.displayName}
                                      </strong>
                                      <StatusBadge label={sourceMeta.label} tone={sourceMeta.tone} />
                                      <StatusBadge
                                        label={client.clientType === 'public' ? 'PKCE' : '机密'}
                                        tone={client.clientType === 'public' ? 'info' : 'muted'}
                                      />
                                      <StatusBadge
                                        label={client.enabled ? '启用' : '已停用'}
                                        tone={client.enabled ? 'good' : 'warning'}
                                      />
                                    </div>
                                    <span className="pane-subtitle tabular">
                                      {client.redirectUris.length} 条回调
                                    </span>
                                  </div>

                                  <div className="oauth-client-id-bar">
                                    <span className="font-mono" style={{ fontSize: 11, color: 'var(--text-primary)', wordBreak: 'break-all' }}>
                                      {client.clientId}
                                      {client.clientType === 'confidential' && client.secretHint ? ` · ${client.secretHint}` : ''}
                                    </span>
                                    <CopyButton text={client.clientId} label="复制 ID" size="sm" />
                                  </div>

                                  <div className="oauth-client-actions">
                                    <span
                                      className="pane-subtitle font-mono"
                                      style={{ maxWidth: '58%', overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}
                                      title={client.redirectUris.join('\n')}
                                    >
                                      {client.redirectUris[0] ?? '—'}
                                      {client.redirectUris.length > 1 ? ` (+${client.redirectUris.length - 1})` : ''}
                                    </span>

                                    {readOnlyEnv ? (
                                      <span className="pane-subtitle">环境变量只读</span>
                                    ) : (
                                      <div style={{ display: 'flex', gap: 4, flexWrap: 'wrap' }}>
                                        <button
                                          type="button"
                                          className="btn btn-secondary btn-xs"
                                          onClick={() => openEditClient(client)}
                                          disabled={oauthBusy}
                                        >
                                          编辑
                                        </button>
                                        {client.clientType === 'confidential' && (
                                          <button
                                            type="button"
                                            className="btn btn-secondary btn-xs"
                                            onClick={() => void handleRotateSecret(client)}
                                            disabled={oauthBusy}
                                          >
                                            轮换 Secret
                                          </button>
                                        )}
                                        <button
                                          type="button"
                                          className="btn btn-secondary btn-xs"
                                          onClick={() => void handleToggleEnabled(client)}
                                          disabled={oauthBusy}
                                        >
                                          {client.enabled ? '停用' : '启用'}
                                        </button>
                                        <button
                                          type="button"
                                          className="btn btn-danger btn-xs"
                                          onClick={() => void handleDeleteClient(client)}
                                          disabled={oauthBusy}
                                        >
                                          删除
                                        </button>
                                      </div>
                                    )}
                                  </div>
                                </div>
                              )
                            })}
                          </div>
                        )}
                      </>
                    )}
                  </div>
                </>
              ) : (
                <>
                  <div className="callout">
                    <InfoIcon size={15} />
                    <span>
                      <strong>Bearer Token 直连：</strong>适用于 Codex、CLI 工具、脚本及支持自定义认证头的远程 HTTP MCP 客户端，直接在请求头携带 <code className="font-mono">Authorization: Bearer</code>，与 OAuth 共享同一套机器/工具权限矩阵。
                    </span>
                  </div>

                  <div>
                    <div className="guide-snippet-head">
                      <span className="kv-label" style={{ margin: 0 }}>1. HTTP 认证头</span>
                      <CopyButton text={bearerHeader} label="复制 Header" size="sm" />
                    </div>
                    <pre className="code-surface" style={{ padding: '8px 10px' }}>{bearerHeader}</pre>
                  </div>

                  <div>
                    <div className="guide-snippet-head">
                      <span className="kv-label" style={{ margin: 0 }}>2. 通用远程 MCP JSON（Cursor / Claude / 通用客户端）</span>
                      <CopyButton text={genericJsonConfig} label="复制 JSON" size="sm" />
                    </div>
                    <pre className="code-surface" style={{ padding: '8px 10px' }}>{genericJsonConfig}</pre>
                  </div>

                  <div>
                    <div className="guide-snippet-head">
                      <span className="kv-label" style={{ margin: 0 }}>3. Codex CLI 配置（~/.codex/config.toml）</span>
                      <CopyButton text={codexTomlConfig} label="复制 TOML" size="sm" />
                    </div>
                    <pre className="code-surface" style={{ padding: '8px 10px' }}>{codexTomlConfig}</pre>
                    <p className="pane-subtitle" style={{ marginTop: 4 }}>
                      配合环境变量 <code className="font-mono">RCM_MCP_TOKEN</code> 保存明文凭证，避免明文落盘配置文件。
                    </p>
                  </div>
                </>
              )}
            </div>
          )}
        </section>
      </div>
    </div>
  )
}
