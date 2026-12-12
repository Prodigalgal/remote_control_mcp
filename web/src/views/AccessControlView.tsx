import { useCallback, useEffect, useMemo, useState } from 'react'
import { InfoIcon, KeyIcon, LockIcon, RefreshCwIcon } from '../icons/Icons'
import { CopyButton } from '../components/CopyButton'
import { StatusBadge } from '../components/StatusBadge'
import { EmptyState } from '../components/EmptyState'
import { useToast } from '../components/ToastProvider'
import { MachinePermissionPicker, TOOL_OPTIONS } from '../components/MachinePermissionPicker'
import {
  issueMcpToken,
  listMcpTokens,
  revokeMcpToken,
  type Machine,
  type McpToken,
} from '../api'
import { formatDate } from '../lib/format'

interface AccessControlViewProps {
  token: string
  machines: Machine[]
}

const TOOL_LABELS = Object.fromEntries(TOOL_OPTIONS.map((tool) => [tool.id, tool.label])) as Record<string, string>

function defaultCenterOrigin(): string {
  const configured = import.meta.env.VITE_RCM_CENTER_URL?.trim()
  if (configured) return configured.replace(/\/+$/, '')
  return window.location.origin.replace(/-console(?=\.)/, '-center').replace(/\/+$/, '')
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
  const [tokenFilter, setTokenFilter] = useState<'all' | 'active' | 'revoked'>('all')
  const [permissions, setPermissions] = useState<Record<string, string[]>>({})
  const [issued, setIssued] = useState('')
  const [issuedName, setIssuedName] = useState('')
  const [busy, setBusy] = useState(false)

  const refresh = useCallback(async (announceSuccess = false) => {
    if (!token.trim()) return
    try {
      setTokens((await listMcpTokens(token)).items)
      if (announceSuccess) notify('连接凭证已刷新', 'success')
    } catch (error) {
      notify(error instanceof Error ? error.message : '读取连接凭证失败', 'error')
    }
  }, [token, notify])

  useEffect(() => { void refresh() }, [refresh])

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

  const normalizedCenter = (centerBase.trim() || defaultCenterOrigin()).replace(/\/+$/, '')
  const mcpUrl = `${normalizedCenter}/mcp`
  const authorizeUrl = `${normalizedCenter}/oauth/authorize`
  const tokenUrl = `${normalizedCenter}/oauth/token`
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
                  onChange={(event) => setCenterBase(event.target.value)}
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
                      Gemini (预注册 OAuth)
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
                      <ol className="guide-steps">
                        <li className="guide-step">
                          <span className="guide-step-num">1</span>
                          <div>
                            在 Google Connected Console / Gemini Apps Developer Mode 中选择 <strong>Pre-registered / Manual Client Registration</strong>，填入服务端部署时配置的 Gemini Client ID 与 Secret（<strong>区别于本页签发的用户连接凭证</strong>）。
                          </div>
                        </li>
                        <li className="guide-step">
                          <span className="guide-step-num">2</span>
                          <div>
                            配置下方 MCP / Authorize / Token 端点并启用 <strong>PKCE (S256)</strong>，发起授权后在 <strong>Center 授权页</strong> 粘贴本页签发的 <strong>RCM 连接凭证</strong>。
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
