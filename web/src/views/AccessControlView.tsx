import { useCallback, useEffect, useMemo, useState } from 'react'
import { KeyIcon, LockIcon, RefreshCwIcon } from '../icons/Icons'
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

export function AccessControlView({ token, machines }: AccessControlViewProps) {
  const notify = useToast()
  const [displayName, setDisplayName] = useState('ChatGPT')
  const [expires, setExpires] = useState('2592000')
  const [tokens, setTokens] = useState<McpToken[]>([])
  const [tokenFilter, setTokenFilter] = useState<'all' | 'active' | 'revoked'>('all')
  const [permissions, setPermissions] = useState<Record<string, string[]>>({})
  const [issued, setIssued] = useState('')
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

  const issue = async (event: React.FormEvent) => {
    event.preventDefault()
    if (!token.trim() || !displayName.trim() || selectedCount === 0) {
      notify('至少为一台机器选择一个工具。', 'warning')
      return
    }
    setBusy(true)
    setIssued('')
    try {
      const result = await issueMcpToken(token, {
        principal_id: 'owner',
        display_name: displayName.trim(),
        expires_in_seconds: Number(expires),
        scopes: ['mcp:read', 'mcp:execute'],
        machine_permissions: selected,
      })
      setIssued(result.token)
      notify(`凭证已创建：授权 ${Object.keys(selected).length} 台机器、${selectedCount} 项工具权限。明文仅显示一次，请立即复制。`, 'success')
      setPermissions({})
      await refresh()
    } catch (error) {
      notify(error instanceof Error ? error.message : '创建连接凭证失败', 'error')
    } finally {
      setBusy(false)
    }
  }

  const revoke = async (tokenId: string) => {
    if (!window.confirm('撤销后，使用此凭证的连接将失效。确定撤销吗？')) return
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
      {/* Side-by-Side Single-Viewport Credential Grant Studio & Vault */}
      <div className="split-grid access-split">
        {/* Left Pane: Create Scoped MCP Credential */}
        <section className="glass-pane" aria-label="创建连接凭证">
          <header className="pane-header">
            <div className="pane-title-group">
              <KeyIcon size={15} style={{ color: 'var(--accent-primary)' }} />
              <h2 className="pane-title">签发 MCP 连接凭证</h2>
              <span className="pane-subtitle">按机器与工具粒度最小化授权</span>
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
              <div className="glass-subcard" style={{ flex: '0 0 auto', borderColor: 'var(--accent-emerald-border)', background: 'var(--accent-emerald-soft)' }}>
                <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 8, marginBottom: 6 }}>
                  <strong style={{ fontSize: 12, color: 'var(--accent-emerald)' }}>凭证明文仅显示本次，请立即复制</strong>
                  <CopyButton text={issued} label="复制凭证" size="sm" />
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
            <span className="pane-subtitle">授权后凭证仅可见所选机器；读取和取消任务按所属机器校验</span>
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

        {/* Right Pane: Existing Credentials Vault */}
        <section className="glass-pane" aria-label="已有连接凭证">
          <header className="pane-header">
            <div className="pane-title-group">
              <LockIcon size={15} style={{ color: 'var(--accent-cyan)' }} />
              <h2 className="pane-title">已有凭证</h2>
              <span className="tag-badge tabular">{tokens.length}</span>
            </div>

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
          </header>

          <div className="pane-scroll pane-body" style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
            {filteredTokens.length === 0 ? (
              <EmptyState
                title={tokens.length === 0 ? '还没有连接凭证' : '当前筛选下无凭证'}
                description="在左侧勾选授权机器和工具后即可签发 MCP 客户端访问凭证"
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
        </section>
      </div>
    </div>
  )
}
