import { useEffect, useState } from 'react'
import { DownloadIcon, InfoIcon, KeyIcon, TerminalIcon } from '../icons/Icons'
import { GlassDialog } from './GlassDialog'
import { CopyButton } from './CopyButton'
import { useToast } from './ToastProvider'
import { issueEnrollment, type ReleaseCatalog } from '../api'
import { psLiteral, shLiteral } from '../utils'

interface EnrollMachineModalProps {
  open: boolean
  adminToken: string
  releases: ReleaseCatalog | null
  onClose: () => void
}

/** In-place XL Liquid Glass modal for issuing one-time enrollment tokens and one-click install scripts. */
export function EnrollMachineModal({
  open,
  adminToken,
  releases,
  onClose,
}: EnrollMachineModalProps) {
  const notify = useToast()
  const [name, setName] = useState('')
  const [centerUrl, setCenterUrl] = useState(
    () => import.meta.env.VITE_RCM_CENTER_URL ?? window.location.origin.replace(/-console(?=\.)/, '-center'),
  )
  const [lifetime, setLifetime] = useState('86400')
  const [version, setVersion] = useState('')
  const [mode, setMode] = useState<'command' | 'full'>('command')
  const [issued, setIssued] = useState<{ tokenId: string; token: string; expiresAt: string } | null>(null)
  const [commandTab, setCommandTab] = useState<'powershell' | 'bash'>('powershell')
  const [submitting, setSubmitting] = useState(false)

  useEffect(() => {
    if (version || !releases?.items.length) return
    const preferred =
      releases.items.find((release) => !release.prerelease && release.assets.some((asset) => asset.available && asset.checksumAvailable)) ??
      releases.items.find((release) => release.assets.some((asset) => asset.available && asset.checksumAvailable)) ??
      releases.items[0]
    if (preferred) setVersion(preferred.version)
  }, [releases, version])

  const selectedRelease = releases?.items.find((release) => release.version === version)
  const releaseTag = selectedRelease?.tag || `java-${version}`

  const psCommand = issued && version.trim() && name.trim()
    ? `$p=Join-Path $env:TEMP 'rcm-first-install.ps1'; try { Invoke-WebRequest -UseBasicParsing -Uri ${psLiteral(`https://raw.githubusercontent.com/Prodigalgal/remote_control_mcp/${releaseTag}/scripts/first-install-agent.ps1`)} -OutFile $p -ErrorAction Stop } catch { Invoke-WebRequest -UseBasicParsing -Uri ${psLiteral(`https://raw.githubusercontent.com/Prodigalgal/remote_control_mcp/${releaseTag}/scripts/first-install-java-agent.ps1`)} -OutFile $p -ErrorAction Stop }; & $p -CenterUrl ${psLiteral(centerUrl.trim())} -AgentName ${psLiteral(name.trim())} -Version ${psLiteral(version.trim())} -ReleaseTag ${psLiteral(releaseTag)} -EnrollmentToken ${psLiteral(issued.token)} -Mode ${psLiteral(mode)}`
    : ''

  const shCommand = issued && version.trim() && name.trim()
    ? `$p=/tmp/rcm-first-install-agent.sh; (curl -fsSL ${shLiteral(`https://raw.githubusercontent.com/Prodigalgal/remote_control_mcp/${releaseTag}/scripts/first-install-agent.sh`)} -o "$p" || curl -fsSL ${shLiteral(`https://raw.githubusercontent.com/Prodigalgal/remote_control_mcp/${releaseTag}/scripts/first-install-java-agent.sh`)} -o "$p") && chmod 700 "$p" && sudo "$p" --center-url ${shLiteral(centerUrl.trim())} --agent-name ${shLiteral(name.trim())} --version ${shLiteral(version.trim())} --release-tag ${shLiteral(releaseTag)} --enrollment-token ${shLiteral(issued.token)} --mode ${shLiteral(mode)}`
    : ''

  const handleGenerate = async (event: React.FormEvent) => {
    event.preventDefault()
    if (!adminToken.trim()) {
      notify('请在系统设置中配置 Admin Token', 'warning')
      return
    }
    if (!name.trim()) {
      notify('请指定 Agent 标识名称', 'warning')
      return
    }
    setSubmitting(true)
    try {
      const result = await issueEnrollment(adminToken, name.trim(), Number(lifetime))
      setIssued(result)
      notify('一次性接入令牌已生成，请立即复制安装脚本或下载配置。', 'success')
    } catch (err) {
      notify(err instanceof Error ? err.message : '生成注册令牌失败', 'error')
    } finally {
      setSubmitting(false)
    }
  }

  const downloadEnv = () => {
    if (!issued) return
    const content = `# Remote Control MCP Agent - 完整环境安装与运行配置
# 生成时间: ${new Date().toLocaleString()}
# 令牌过期: ${issued.expiresAt}
# 说明：令牌为一次性注册使用，Agent 首次接入后将在本地生成持久化公私钥。

REMOTE_CONTROL_MCP_AGENT_CENTER_URL="${centerUrl.trim()}"
REMOTE_CONTROL_MCP_AGENT_ENROLLMENT_TOKEN="${issued.token}"
REMOTE_CONTROL_MCP_AGENT_NAME="${name.trim()}"
REMOTE_CONTROL_MCP_AGENT_VERSION="${version.trim()}"
REMOTE_CONTROL_MCP_AGENT_RELEASE_TAG="${releaseTag}"
REMOTE_CONTROL_MCP_AGENT_MODE="${mode}"

# Windows (PowerShell 7):
# ${psCommand}
#
# Linux (Bash):
# ${shCommand}
`
    const url = URL.createObjectURL(new Blob([content], { type: 'text/plain;charset=utf-8' }))
    const link = document.createElement('a')
    link.href = url
    link.download = `remote-control-mcp-agent-${name || 'node'}.env`
    link.click()
    URL.revokeObjectURL(url)
    notify('已生成配置文件并开始下载', 'success')
  }

  return (
    <GlassDialog
      open={open}
      title="接入新机器"
      subtitle="签发用后即焚的一次性注册令牌，并自动生成 Windows PowerShell / Linux Bash 首次安装脚本"
      size="xl"
      fillBody
      busy={submitting}
      onClose={onClose}
      headerExtra={<span className="tag-badge">用后即焚</span>}
      footer={
        <div style={{ width: '100%', display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 10, flexWrap: 'wrap' }}>
          <span className="pane-subtitle">Agent 首次注册完成后会自动切换为本地持久化公私钥认证</span>
          <button type="button" className="btn btn-secondary btn-sm" disabled={submitting} onClick={onClose}>
            关闭
          </button>
        </div>
      }
    >
      <div className="machine-modal-grid" style={{ flex: 1, minHeight: 0, overflow: 'hidden' }}>
        {/* Left: Enrollment Token Form */}
        <section className="workbench-subpane" aria-label="生成一次性接入令牌">
          <div className="workbench-subpane-head">
            <span style={{ display: 'inline-flex', alignItems: 'center', gap: 6 }}>
              <KeyIcon size={14} style={{ color: 'var(--accent-primary)' }} />
              签发一次性接入令牌
            </span>
          </div>

          <div className="pane-scroll pane-body">
            <form onSubmit={handleGenerate}>
              <div className="form-group">
                <label className="form-label" htmlFor="enroll-center-url">Center 地址</label>
                <input
                  id="enroll-center-url"
                  type="text"
                  className="form-input font-mono"
                  value={centerUrl}
                  onChange={(event) => setCenterUrl(event.target.value)}
                  placeholder="https://remote-control-mcp-center.example.invalid"
                  required
                />
              </div>

              <div className="form-group">
                <label className="form-label" htmlFor="enroll-agent-name">目标 Agent 名称</label>
                <input
                  id="enroll-agent-name"
                  type="text"
                  className="form-input"
                  placeholder="例如 desktop-lab-02"
                  value={name}
                  onChange={(event) => setName(event.target.value)}
                  required
                />
              </div>

              <div className="form-row">
                <div className="form-group">
                  <label className="form-label" htmlFor="enroll-ttl">有效时长 (TTL)</label>
                  <select
                    id="enroll-ttl"
                    className="form-select"
                    value={lifetime}
                    onChange={(event) => setLifetime(event.target.value)}
                  >
                    <option value="3600">1 小时</option>
                    <option value="21600">6 小时</option>
                    <option value="86400">1 天 (默认)</option>
                    <option value="604800">7 天</option>
                    <option value="2592000">30 天</option>
                  </select>
                </div>

                <div className="form-group">
                  <label className="form-label" htmlFor="enroll-version">目标 Release 版本</label>
                  <select
                    id="enroll-version"
                    className="form-select"
                    value={version}
                    onChange={(event) => setVersion(event.target.value)}
                    disabled={!releases?.items.length}
                    required
                  >
                    <option value="">{releases?.items.length ? '请选择版本' : '等待版本目录…'}</option>
                    {releases?.items.map((release) => (
                      <option key={release.version} value={release.version}>
                        {release.version}{release.prerelease ? ' · 预发布' : ''}
                      </option>
                    ))}
                  </select>
                </div>
              </div>

              <div className="form-group">
                <label className="form-label" htmlFor="enroll-mode">安装模式与能力</label>
                <select
                  id="enroll-mode"
                  className="form-select"
                  value={mode}
                  onChange={(event) => setMode(event.target.value as 'command' | 'full')}
                >
                  <option value="command">Command + 文件传输（轻量级）</option>
                  <option value="full">Command + Desktop + Browser（完整版）</option>
                </select>
              </div>

              <button
                type="submit"
                className="btn btn-primary"
                style={{ width: '100%', marginTop: 4 }}
                disabled={submitting || !adminToken || !name.trim()}
              >
                {submitting ? '正在签发…' : '生成安装令牌'}
              </button>
            </form>

            {issued && (
              <div className="glass-subcard" style={{ marginTop: 12, display: 'flex', flexDirection: 'column', gap: 8 }}>
                <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
                  <span className="kv-label" style={{ margin: 0 }}>一次性注册令牌</span>
                  <span className="pane-subtitle tabular">到期 {new Date(issued.expiresAt).toLocaleString('zh-CN', { hour12: false })}</span>
                </div>
                <pre className="code-surface" style={{ padding: '8px 10px', fontSize: '11px' }}>
                  {issued.token}
                </pre>
                <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap' }}>
                  <CopyButton text={issued.token} label="复制令牌" size="md" />
                  <button
                    type="button"
                    className="btn btn-secondary btn-sm"
                    onClick={downloadEnv}
                  >
                    <DownloadIcon size={13} />
                    <span>下载完整配置 (.env)</span>
                  </button>
                </div>
              </div>
            )}
          </div>
        </section>

        {/* Right: One-Click Install Script Preview */}
        <section className="workbench-subpane" aria-label="首次安装脚本">
          <div className="workbench-subpane-head">
            <span style={{ display: 'inline-flex', alignItems: 'center', gap: 6 }}>
              <TerminalIcon size={14} style={{ color: 'var(--accent-cyan)' }} />
              首次安装脚本 (first-install)
            </span>

            <div className="segmented-group" role="tablist" aria-label="脚本平台">
              <button
                type="button"
                role="tab"
                aria-selected={commandTab === 'powershell'}
                className={`segmented-btn ${commandTab === 'powershell' ? 'active' : ''}`}
                onClick={() => setCommandTab('powershell')}
              >
                PowerShell
              </button>
              <button
                type="button"
                role="tab"
                aria-selected={commandTab === 'bash'}
                className={`segmented-btn ${commandTab === 'bash' ? 'active' : ''}`}
                onClick={() => setCommandTab('bash')}
              >
                Linux Bash
              </button>
            </div>
          </div>

          <div className="pane-scroll pane-body" style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
            {issued && version && name ? (
              <>
                <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 8 }}>
                  <span className="pane-subtitle">
                    自动下载 Native ZIP、校验 SHA-256 并注册系统级持久化守护进程
                  </span>
                  <CopyButton
                    text={commandTab === 'powershell' ? psCommand : shCommand}
                    label={commandTab === 'powershell' ? '复制 PowerShell' : '复制 Bash'}
                    size="md"
                  />
                </div>

                <pre className="code-surface" style={{ flex: 1, minHeight: 160 }}>
                  {commandTab === 'powershell' ? psCommand : shCommand}
                </pre>

                <div className="callout">
                  <InfoIcon size={15} />
                  <span>
                    脚本将从发行标签 <code className="font-mono">{releaseTag}</code> 拉取对应平台的引导程序与原生二进制，首次注册完成后自动切换为持久化公私钥认证。
                  </span>
                </div>
              </>
            ) : (
              <div className="empty-state">
                <div className="empty-icon-wrap">
                  <TerminalIcon size={22} />
                </div>
                <h3 className="empty-title">等待签发接入令牌</h3>
                <p className="empty-desc">
                  在左侧填写 Agent 名称、确认 Release 版本并点击「生成安装令牌」，此处将自动生成可直接执行的 Windows PowerShell 与 Linux Bash 安装脚本。
                </p>
              </div>
            )}
          </div>
        </section>
      </div>
    </GlassDialog>
  )
}
