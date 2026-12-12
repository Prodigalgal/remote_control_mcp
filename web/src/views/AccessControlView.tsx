import { useCallback, useEffect, useMemo, useState } from 'react'
import { InfoIcon, KeyIcon, LockIcon, RefreshCwIcon } from '../icons/Icons'
import { CopyButton } from '../components/CopyButton'
import { StatusBadge } from '../components/StatusBadge'
import { EmptyState } from '../components/EmptyState'
import { useToast } from '../components/ToastProvider'
import { MachinePermissionPicker, TOOL_OPTIONS } from '../components/MachinePermissionPicker'
import {
  AdminApiError,
  configureGeminiOAuth,
  disableGeminiOAuth,
  getGeminiOAuthConfig,
  issueMcpToken,
  listMcpTokens,
  revokeMcpToken,
  type GeminiOAuthConfig,
  type Machine,
  type McpToken,
} from '../api'
import { formatDate } from '../lib/format'

interface AccessControlViewProps {
  token: string
  machines: Machine[]
}

const TOOL_LABELS = Object.fromEntries(TOOL_OPTIONS.map((tool) => [tool.id, tool.label])) as Record<string, string>
const GOOGLE_OAUTH_HOSTS = new Set([
  'oauth-redirect.googleusercontent.com',
  'oauth-redirect-sandbox.googleusercontent.com',
  'oauth-redirect-test.googleusercontent.com',
])

function defaultCenterOrigin(): string {
  const configured = import.meta.env.VITE_RCM_CENTER_URL?.trim()
  if (configured) return configured.replace(/\/+$/, '')
  return window.location.origin.replace(/-console(?=\.)/, '-center').replace(/\/+$/, '')
}

function validateGoogleRedirectUri(raw: string): string | null {
  if (raw.length > 2048) return '地址过长（上限 2048 字符）'
  if (raw.includes('*')) return '不能包含通配符 *，请填写完整应用 ID 回调地址'
  let parsed: URL
  try {
    parsed = new URL(raw)
  } catch {
    return '不是合法的 HTTPS URL'
  }
  if (parsed.protocol !== 'https:') return '必须使用 https:// 协议'
  if (parsed.username || parsed.password || parsed.port || parsed.search || parsed.hash) {
    return '不能包含端口、查询参数或 # 片段'
  }
  const host = parsed.hostname.toLowerCase()
  if (host === 'vertexaisearch.cloud.google.com') {
    return parsed.pathname === '/oauth-redirect' ? null : 'Gemini Enterprise 回调路径必须为 /oauth-redirect'
  }
  if (!GOOGLE_OAUTH_HOSTS.has(host)) {
    return '仅允许 Google 官方 oauth-redirect*.googleusercontent.com 或 vertexaisearch.cloud.google.com 域名'
  }
  if (!(parsed.pathname.startsWith('/r/') || parsed.pathname.startsWith('/a/')) || parsed.pathname.length <= 3) {
    return '回调路径必须为 /r/<应用ID> 或 /a/<应用ID>'
  }
  return null
}

function parseGoogleRedirects(raw: string): { valid: string[]; invalid: Array<{ value: string; reason: string }> } {
  const items = raw.split(/[\s,]+/).map((item) => item.trim()).filter(Boolean)
  const seen = new Set<string>()
  const valid: string[] = []
  const invalid: Array<{ value: string; reason: string }> = []
  for (const item of items) {
    if (seen.has(item)) continue
    seen.add(item)
    const reason = validateGoogleRedirectUri(item)
    if (reason) invalid.push({ value: item, reason })
    else valid.push(item)
  }
  return { valid, invalid }
}

export function AccessControlView({ token, machines }: AccessControlViewProps) {
  const notify = useToast()
  const [displayName, setDisplayName] = useState('ChatGPT')
  const [expires, setExpires] = useState('2592000')
  const [tokens, setTokens] = useState<McpToken[]>([])
  const [rightTab, setRightTab] = useState<'tokens' | 'guide'>('tokens')
  const [authGuideMode, setAuthGuideMode] = useState<'oauth' | 'bearer'>('oauth')
  const [oauthClient, setOauthClient] = useState<'chatgpt' | 'gemini'>('chatgpt')
  const [centerBase, setCenterBase] = useState(defaultCenterOrigin)
  const [centerBaseEdited, setCenterBaseEdited] = useState(false)
  const [tokenFilter, setTokenFilter] = useState<'all' | 'active' | 'revoked'>('all')
  const [permissions, setPermissions] = useState<Record<string, string[]>>({})
  const [issued, setIssued] = useState('')
  const [issuedName, setIssuedName] = useState('')
  const [busy, setBusy] = useState(false)
  const [geminiConfig, setGeminiConfig] = useState<GeminiOAuthConfig | null>(null)
  const [geminiApiSupported, setGeminiApiSupported] = useState(true)
  const [geminiBusy, setGeminiBusy] = useState(false)
  const [geminiRedirectInput, setGeminiRedirectInput] = useState('')
  const [revealedGeminiSecret, setRevealedGeminiSecret] = useState('')

  const refreshGemini = useCallback(async (syncInput = true, announceError = false) => {
    if (!token.trim()) return
    try {
      const status = await getGeminiOAuthConfig(token)
      setGeminiApiSupported(true)
      setGeminiConfig(status)
      if (syncInput) {
        const list = status.consoleConfigured ? status.redirectUris : status.envRedirectUris
        setGeminiRedirectInput(list.join('\n'))
      }
      if (status.issuer && !centerBaseEdited) {
        setCenterBase(status.issuer.replace(/\/+$/, ''))
      }
    } catch (error) {
      if (error instanceof AdminApiError && (error.status === 404 || error.status === 405 || error.status === 501)) {
        setGeminiApiSupported(false)
        return
      }
      if (announceError) {
        notify(error instanceof Error ? error.message : '读取 Gemini OAuth 配置失败', 'error')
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
    void refreshGemini(true, false)
  }, [refresh, refreshGemini])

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

  const normalizedCenter = (centerBase.trim() || geminiConfig?.issuer || defaultCenterOrigin()).replace(/\/+$/, '')
  const mcpUrl = `${normalizedCenter}/mcp`
  const authorizeUrl = `${normalizedCenter}/oauth/authorize`
  const tokenUrl = `${normalizedCenter}/oauth/token`
  const oauthScopesText = (geminiConfig?.scopes?.length ? geminiConfig.scopes : ['mcp:read', 'mcp:execute', 'offline_access']).join(' ')
  const parsedGeminiRedirects = useMemo(() => parseGoogleRedirects(geminiRedirectInput), [geminiRedirectInput])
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
      if (lower.includes('codex') || lower.includes('claude') || lower.includes('cursor') || lower.includes('cli') || lower.includes('bearer')) {
        setAuthGuideMode('bearer')
      } else {
        setAuthGuideMode('oauth')
        if (lower.includes('gemini')) setOauthClient('gemini')
        else setOauthClient('chatgpt')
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

  const saveGeminiOAuth = async (rotateSecret: boolean) => {
    if (!token.trim()) return
    if (parsedGeminiRedirects.invalid.length > 0) {
      notify(`回调地址格式无效：${parsedGeminiRedirects.invalid[0].reason}`, 'warning')
      return
    }
    const targetUris = parsedGeminiRedirects.valid.length > 0
      ? parsedGeminiRedirects.valid
      : (rotateSecret && geminiConfig?.consoleConfigured ? geminiConfig.redirectUris : [])
    if (targetUris.length === 0) {
      notify('请先粘贴至少一条完整的 Google OAuth 回调地址。', 'warning')
      return
    }
    if (rotateSecret && !window.confirm('轮换后 Client ID 保持不变，将生成新的 Client Secret，旧 Secret 将立即失效。确认轮换吗？')) {
      return
    }
    setGeminiBusy(true)
    try {
      const result = await configureGeminiOAuth(token, {
        redirect_uris: targetUris,
        rotate_secret: rotateSecret,
      })
      setGeminiConfig(result)
      setGeminiRedirectInput(result.redirectUris.join('\n'))
      if (result.clientSecret) {
        setRevealedGeminiSecret(result.clientSecret)
      }
      if (result.issuer && !centerBaseEdited) {
        setCenterBase(result.issuer.replace(/\/+$/, ''))
      }
      if (result.created) {
        notify('Gemini OAuth 客户端已生成并永久固定！请立即复制 Client ID 与 Secret 填入 Gemini。', 'success')
      } else if (result.secretRotated) {
        notify('Gemini Client Secret 已轮换（Client ID 保持不变），请将新 Secret 更新到 Gemini。', 'success')
      } else {
        notify('回调地址已更新，原有 Client ID 与 Client Secret 保持不变。', 'success')
      }
    } catch (error) {
      notify(error instanceof Error ? error.message : '保存 Gemini OAuth 配置失败', 'error')
    } finally {
      setGeminiBusy(false)
    }
  }

  const removeGeminiOAuth = async () => {
    if (!token.trim()) return
    if (!window.confirm('停用后将删除 Console 托管的 Gemini OAuth 客户端，并立即吊销已签发的 Gemini OAuth 令牌。确认停用吗？')) {
      return
    }
    setGeminiBusy(true)
    try {
      const result = await disableGeminiOAuth(token)
      setGeminiConfig(result)
      setRevealedGeminiSecret('')
      setGeminiRedirectInput(result.envConfigured ? result.envRedirectUris.join('\n') : '')
      notify('已停用 Console 托管的 Gemini OAuth 客户端，并吊销关联令牌。', 'success')
    } catch (error) {
      notify(error instanceof Error ? error.message : '停用 Gemini OAuth 客户端失败', 'error')
    } finally {
      setGeminiBusy(false)
    }
  }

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
                { label: 'ChatGPT', mode: 'oauth' as const, client: 'chatgpt' as const },
                { label: 'Gemini', mode: 'oauth' as const, client: 'gemini' as const },
                { label: 'Codex', mode: 'bearer' as const, client: 'chatgpt' as const },
                { label: 'Cursor / CLI', mode: 'bearer' as const, client: 'chatgpt' as const },
              ].map((preset) => (
                <button
                  key={preset.label}
                  type="button"
                  className={`btn btn-xs ${displayName === preset.label ? 'btn-primary' : 'btn-secondary'}`}
                  onClick={() => {
                    setDisplayName(preset.label)
                    setAuthGuideMode(preset.mode)
                    if (preset.mode === 'oauth') setOauthClient(preset.client)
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
            <span className="pane-subtitle">同一凭证同时支持 OAuth 换票与直接 Bearer 调用，撤销后全部即时失效</span>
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

        {/* Right Pane: Existing Credentials Vault & OAuth/Bearer Connection Guide */}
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
                <span>接入指引</span>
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
                label={issued ? '已自动带入新凭证' : '按客户端类型选择'}
                tone={issued ? 'good' : 'info'}
              />
            )}
          </header>

          {rightTab === 'tokens' ? (
            <div className="pane-scroll pane-body" style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
              {filteredTokens.length === 0 ? (
                <EmptyState
                  title={tokens.length === 0 ? '还没有连接凭证' : '当前筛选下无凭证'}
                  description="在左侧选择机器和工具签发凭证后，可切换到「接入指引」查看 OAuth 与 Bearer Token 接入方法"
                  action={{ label: '先看接入指引', onClick: () => setRightTab('guide') }}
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
            <div className="pane-scroll pane-body" style={{ display: 'flex', flexDirection: 'column', gap: 11 }}>
              {/* Center Origin & Copyable MCP Endpoint */}
              <div className="glass-subcard" style={{ display: 'flex', flexDirection: 'column', gap: 7 }}>
                <div className="guide-snippet-head">
                  <label className="form-label" htmlFor="guide-center-origin" style={{ margin: 0 }}>
                    Center 地址（自动推导，可按实际域名修改）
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
                <div className="pane-subtitle font-mono">MCP 端点：{mcpUrl}</div>
              </div>

              {/* Protocol Mode Selector: OAuth vs Bearer Token */}
              <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 8, flexWrap: 'wrap' }}>
                <div className="segmented-group" role="tablist" aria-label="客户端认证方式">
                  <button
                    type="button"
                    role="tab"
                    aria-selected={authGuideMode === 'oauth'}
                    className={`segmented-btn ${authGuideMode === 'oauth' ? 'active' : ''}`}
                    onClick={() => setAuthGuideMode('oauth')}
                  >
                    OAuth 接入（ChatGPT / Gemini）
                  </button>
                  <button
                    type="button"
                    role="tab"
                    aria-selected={authGuideMode === 'bearer'}
                    className={`segmented-btn ${authGuideMode === 'bearer' ? 'active' : ''}`}
                    onClick={() => setAuthGuideMode('bearer')}
                  >
                    Bearer Token（Codex / CLI）
                  </button>
                </div>
              </div>

              {authGuideMode === 'oauth' ? (
                <>
                  <div className="callout warning">
                    <InfoIcon size={15} />
                    <span>
                      <strong>OAuth 接入差异：</strong>不要把连接凭证填进 MCP URL、请求头或 OAuth Client Secret！连接凭证仅在浏览器跳转打开的 <strong>Center 授权页</strong> 中粘贴，用于换取短期 OAuth 令牌。
                    </span>
                  </div>

                  <div style={{ display: 'flex', gap: 6 }}>
                    <button
                      type="button"
                      className={`btn btn-xs ${oauthClient === 'chatgpt' ? 'btn-primary' : 'btn-secondary'}`}
                      onClick={() => setOauthClient('chatgpt')}
                    >
                      ChatGPT 网页端 (CIMD)
                    </button>
                    <button
                      type="button"
                      className={`btn btn-xs ${oauthClient === 'gemini' ? 'btn-primary' : 'btn-secondary'}`}
                      onClick={() => setOauthClient('gemini')}
                    >
                      Gemini 网页端 (免终端配置)
                    </button>
                  </div>

                  {oauthClient === 'chatgpt' ? (
                    <ol className="guide-steps">
                      <li className="guide-step">
                        <span className="guide-step-num">1</span>
                        <div>
                          在 ChatGPT 自定义 MCP 入口填写 Server URL：<code className="font-mono">{mcpUrl}</code>，认证选择 <strong>OAuth</strong>（客户端注册选 <strong>CIMD</strong>，无需手动填 Client ID/Secret）。
                        </div>
                      </li>
                      <li className="guide-step">
                        <span className="guide-step-num">2</span>
                        <div>
                          点击连接后会跳转到 <strong>Center 授权页</strong>，将刚刚复制的 <strong>RCM 连接凭证</strong> 粘贴到授权表单并确认授权。
                        </div>
                      </li>
                      <li className="guide-step">
                        <span className="guide-step-num">3</span>
                        <div>
                          返回 ChatGPT 完成工具扫描即可使用。工具权限始终受本页所选「机器 × 工具」矩阵约束。
                        </div>
                      </li>
                    </ol>
                  ) : (
                    <>
                      {geminiConfig && !geminiConfig.oauthEnabled && (
                        <div className="callout warning">
                          <InfoIcon size={15} />
                          <span>
                            Center 当前未启用 OAuth（<code className="font-mono">RCM_CENTER_OAUTH_ENABLED=true</code>）。你仍可先保存 Gemini 客户端配置，开启 OAuth 后即自动生效。
                          </span>
                        </div>
                      )}

                      <div className="glass-subcard gemini-oauth-card" aria-label="Gemini OAuth 客户端配置">
                        <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 6 }}>
                          <strong style={{ fontSize: 12.5, color: 'var(--text-primary)', whiteSpace: 'nowrap' }}>
                            1. Gemini OAuth 客户端
                          </strong>
                          <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexShrink: 0 }}>
                            <StatusBadge
                              label={
                                !geminiApiSupported
                                  ? '等待 Center 升级'
                                  : geminiConfig?.consoleConfigured
                                    ? '已固定 · 热生效'
                                    : geminiConfig?.envConfigured
                                      ? '环境变量已配置'
                                      : '待填写回调'
                              }
                              tone={
                                !geminiApiSupported
                                  ? 'muted'
                                  : geminiConfig?.consoleConfigured
                                    ? 'good'
                                    : geminiConfig?.envConfigured
                                      ? 'cyan'
                                      : 'warning'
                              }
                            />
                            {geminiApiSupported && (
                              <button
                                type="button"
                                className="icon-btn"
                                style={{ width: 24, height: 24 }}
                                onClick={() => void refreshGemini(true, true)}
                                disabled={geminiBusy}
                                aria-label="刷新 Gemini OAuth 状态"
                                title="刷新 Gemini OAuth 状态"
                              >
                                <RefreshCwIcon size={12} />
                              </button>
                            )}
                          </div>
                        </div>

                        {!geminiApiSupported ? (
                          <p className="pane-subtitle" style={{ margin: 0 }}>
                            当前连接的 Center 尚未升级到支持 Console 托管 Gemini OAuth 的版本，请待 Center 发布完成后刷新页面。
                          </p>
                        ) : (
                          <>
                            <div style={{ display: 'flex', flexDirection: 'column', gap: 5 }}>
                              <label className="form-label" htmlFor="gemini-redirect-uris" style={{ margin: 0 }}>
                                Google 回调地址（从 Gemini Developer Mode / Connected Console 复制，支持多行或逗号分隔）
                              </label>
                              <textarea
                                id="gemini-redirect-uris"
                                className="form-textarea font-mono"
                                rows={2}
                                value={geminiRedirectInput}
                                onChange={(event) => setGeminiRedirectInput(event.target.value)}
                                placeholder="https://oauth-redirect.googleusercontent.com/r/user_bound_custom-mcp-..."
                                disabled={geminiBusy}
                              />
                              {parsedGeminiRedirects.invalid.length > 0 ? (
                                <span style={{ fontSize: 11, color: 'var(--accent-rose)' }}>
                                  回调格式有误：{parsedGeminiRedirects.invalid[0].reason}
                                </span>
                              ) : parsedGeminiRedirects.valid.length > 0 ? (
                                <span style={{ fontSize: 11, color: 'var(--accent-emerald)' }}>
                                  已校验 {parsedGeminiRedirects.valid.length} 条合法 Google HTTPS 回调地址（无需重启 Center）
                                </span>
                              ) : (
                                <span className="pane-subtitle">
                                  首次保存会自动生成固定的 Client ID 和 Client Secret；后续修改回调地址不会变动已有凭据。
                                </span>
                              )}
                            </div>

                            <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap' }}>
                              {!geminiConfig?.consoleConfigured ? (
                                <button
                                  type="button"
                                  className="btn btn-primary btn-xs"
                                  onClick={() => void saveGeminiOAuth(false)}
                                  disabled={geminiBusy || parsedGeminiRedirects.valid.length === 0 || parsedGeminiRedirects.invalid.length > 0}
                                >
                                  保存并生成 Client ID / Secret
                                </button>
                              ) : (
                                <>
                                  <button
                                    type="button"
                                    className="btn btn-primary btn-xs"
                                    onClick={() => void saveGeminiOAuth(false)}
                                    disabled={geminiBusy || parsedGeminiRedirects.valid.length === 0 || parsedGeminiRedirects.invalid.length > 0}
                                  >
                                    更新回调地址
                                  </button>
                                  <button
                                    type="button"
                                    className="btn btn-secondary btn-xs"
                                    onClick={() => void saveGeminiOAuth(true)}
                                    disabled={geminiBusy || parsedGeminiRedirects.invalid.length > 0}
                                  >
                                    轮换 Secret
                                  </button>
                                  <button
                                    type="button"
                                    className="btn btn-danger btn-xs"
                                    onClick={() => void removeGeminiOAuth()}
                                    disabled={geminiBusy}
                                  >
                                    停用
                                  </button>
                                </>
                              )}
                            </div>

                            {(geminiConfig?.consoleConfigured || geminiConfig?.envConfigured) && (
                              <div style={{ display: 'flex', flexDirection: 'column', gap: 6 }}>
                                <div className="gemini-kv-row">
                                  <div className="gemini-kv-value">
                                    <span className="kv-label" style={{ margin: 0 }}>
                                      Client ID · 永久固定
                                    </span>
                                    <span className="font-mono" style={{ fontSize: 11.5, color: 'var(--text-primary)', wordBreak: 'break-all' }}>
                                      {geminiConfig.clientId}
                                    </span>
                                  </div>
                                  <CopyButton text={geminiConfig.clientId} label="复制 ID" size="sm" />
                                </div>

                                {revealedGeminiSecret ? (
                                  <div className="gemini-secret-banner">
                                    <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 8 }}>
                                      <strong style={{ fontSize: 11.5, color: 'var(--accent-emerald)' }}>
                                        Client Secret · 明文仅本次显示
                                      </strong>
                                      <CopyButton text={revealedGeminiSecret} label="复制 Secret" size="sm" />
                                    </div>
                                    <div className="font-mono" style={{ fontSize: 11.5, color: 'var(--text-primary)', wordBreak: 'break-all' }}>
                                      {revealedGeminiSecret}
                                    </div>
                                  </div>
                                ) : geminiConfig.consoleConfigured ? (
                                  <div className="gemini-kv-row">
                                    <div className="gemini-kv-value">
                                      <span className="kv-label" style={{ margin: 0 }}>Client Secret · 已固定保存</span>
                                      <span className="font-mono" style={{ fontSize: 11.5, color: 'var(--text-secondary)' }}>
                                        {geminiConfig.secretHint || 'rcm_gs_****'}（遗忘可点「轮换 Secret」）
                                      </span>
                                    </div>
                                  </div>
                                ) : (
                                  <div className="pane-subtitle">
                                    当前生效的是环境变量配置的只读客户端（{geminiConfig.envClientId}）；在上方保存回调即可启用 Console 托管客户端。
                                  </div>
                                )}

                                {geminiConfig.consoleConfigured && geminiConfig.envConfigured && (
                                  <span className="pane-subtitle">
                                    说明：服务端同时存在环境变量配置的只读客户端（{geminiConfig.envClientId}），两者可并存互不影响。
                                  </span>
                                )}
                              </div>
                            )}
                          </>
                        )}
                      </div>

                      <ol className="guide-steps">
                        <li className="guide-step">
                          <span className="guide-step-num">2</span>
                          <div>
                            在 Gemini 网页端（<code className="font-mono">gemini.google.com/devmode</code> 或 Connected Console）选择 <strong>Manual Client Registration（预注册）</strong>，填入上方复制的 <strong>Client ID</strong> 与 <strong>Client Secret</strong>（切勿选择 DCR 动态注册）。
                          </div>
                        </li>
                        <li className="guide-step">
                          <span className="guide-step-num">3</span>
                          <div>
                            填写下方 MCP / Authorize / Token 端点并保存，发起连接后在弹出的 <strong>Center 授权页</strong> 粘贴左侧签发的 <strong>RCM 连接凭证</strong> 即可完成绑定。
                          </div>
                        </li>
                      </ol>

                      <div className="glass-subcard" style={{ display: 'flex', flexDirection: 'column', gap: 6 }}>
                        <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 8 }}>
                          <span className="font-mono" style={{ fontSize: 11, overflowWrap: 'anywhere' }}>Authorize: {authorizeUrl}</span>
                          <CopyButton text={authorizeUrl} label="复制" size="sm" />
                        </div>
                        <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 8 }}>
                          <span className="font-mono" style={{ fontSize: 11, overflowWrap: 'anywhere' }}>Token: {tokenUrl}</span>
                          <CopyButton text={tokenUrl} label="复制" size="sm" />
                        </div>
                        <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 8 }}>
                          <span className="font-mono" style={{ fontSize: 11, overflowWrap: 'anywhere' }}>Scopes: {oauthScopesText}</span>
                          <CopyButton text={oauthScopesText} label="复制" size="sm" />
                        </div>
                      </div>
                    </>
                  )}
                </>
              ) : (
                <>
                  <div className="callout">
                    <InfoIcon size={15} />
                    <span>
                      <strong>Bearer Token 直连：</strong>适用于 Codex、Claude、Cursor 及自定义远程 HTTP MCP 客户端，直接在请求头携带 <code className="font-mono">Authorization: Bearer</code>，与 OAuth 共享同一套权限矩阵。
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
                      <span className="kv-label" style={{ margin: 0 }}>2. 通用远程 MCP JSON（Cursor / Claude 等）</span>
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
