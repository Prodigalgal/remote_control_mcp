import { useEffect, useId, useMemo, useRef, useState } from 'react'
import { CheckIcon, DownloadIcon, SearchIcon } from '../icons/Icons'
import { CopyButton } from './CopyButton'
import { useToast } from './ToastProvider'
import { formatBytes } from '../lib/format'

const ANSI_PATTERN = /\u001b\[[0-9;?]*[ -/]*[@-~]|\u001b\][^\u0007\u001b]*(?:\u0007|\u001b\\)/g

function stripAnsi(raw: string): string {
  return raw.replace(ANSI_PATTERN, '').replace(/\r(?!\n)/g, '')
}

function tryFormatJson(raw: string): string | null {
  const trimmed = raw.trim()
  if (!trimmed || (trimmed[0] !== '{' && trimmed[0] !== '[')) return null
  if (trimmed.length > 512 * 1024) return null
  try {
    return JSON.stringify(JSON.parse(trimmed), null, 2)
  } catch {
    return null
  }
}

interface TerminalOutputProps {
  title?: string
  content: string
  error?: string
  loading?: boolean
  onRefresh?: () => void
  onLoadMore?: () => void
  onLoadAll?: () => void
  hasMore?: boolean
  live?: boolean
  receivedAt?: number | null
  encoding?: string
  onEncodingChange?: (encoding: string) => void
  detectedEncoding?: string
  loadedBytes?: number
  totalBytes?: number
  decodingError?: boolean
  downloadName?: string
  preferStructuredJson?: boolean
}

export function TerminalOutput({
  title = 'task_execution.log',
  content,
  error,
  loading = false,
  onRefresh,
  onLoadMore,
  onLoadAll,
  hasMore = false,
  live = false,
  receivedAt,
  encoding = 'auto',
  onEncodingChange,
  detectedEncoding,
  loadedBytes,
  totalBytes,
  decodingError = false,
  downloadName,
  preferStructuredJson = false,
}: TerminalOutputProps) {
  const notify = useToast()
  const lastError = useRef('')
  const [autoScroll, setAutoScroll] = useState(true)
  const [wrapLines, setWrapLines] = useState(true)
  const [showLineNumbers, setShowLineNumbers] = useState(true)
  const [cleanAnsi, setCleanAnsi] = useState(true)
  const [formatJson, setFormatJson] = useState(preferStructuredJson)
  const [searchQuery, setSearchQuery] = useState('')
  const [sourceDraft, setSourceDraft] = useState(encoding)
  const sourceOptions = useId()
  const bodyRef = useRef<HTMLDivElement>(null)

  useEffect(() => { setFormatJson(preferStructuredJson) }, [preferStructuredJson])
  useEffect(() => { setSourceDraft(encoding) }, [encoding])
  useEffect(() => { lastError.current = '' }, [receivedAt])
  useEffect(() => {
    if (error && error !== lastError.current) {
      notify(error, 'error')
      lastError.current = error
    }
  }, [error, notify])

  const hasAnsiEscapes = useMemo(() => ANSI_PATTERN.test(content), [content])
  const prettyJson = useMemo(() => tryFormatJson(content), [content])

  const displayText = useMemo(() => {
    if (formatJson && prettyJson !== null) return prettyJson
    if (cleanAnsi && hasAnsiEscapes) return stripAnsi(content)
    return content
  }, [content, formatJson, prettyJson, cleanAnsi, hasAnsiEscapes])

  const allLines = useMemo(() => {
    if (!displayText) return []
    return displayText.split('\n')
  }, [displayText])

  const normalizedFilter = searchQuery.trim().toLocaleLowerCase()
  const visibleLines = useMemo(() => {
    if (!normalizedFilter) {
      return allLines.map((line, index) => ({ lineNumber: index + 1, text: line }))
    }
    const matched: Array<{ lineNumber: number; text: string }> = []
    for (let i = 0; i < allLines.length; i += 1) {
      if (allLines[i].toLocaleLowerCase().includes(normalizedFilter)) {
        matched.push({ lineNumber: i + 1, text: allLines[i] })
      }
    }
    return matched
  }, [allLines, normalizedFilter])

  useEffect(() => {
    if (autoScroll && bodyRef.current) {
      bodyRef.current.scrollTop = bodyRef.current.scrollHeight
    }
  }, [displayText, autoScroll])

  const handleDownload = () => {
    if (!content) return
    const blob = new Blob([displayText], { type: prettyJson !== null && formatJson ? 'application/json;charset=utf-8' : 'text/plain;charset=utf-8' })
    const url = URL.createObjectURL(blob)
    const link = document.createElement('a')
    link.href = url
    const ext = prettyJson !== null && formatJson ? '.json' : '.log'
    link.download = (downloadName || 'task-output').replace(/\.(log|json|txt)$/i, '') + ext
    link.click()
    window.setTimeout(() => URL.revokeObjectURL(url), 1000)
  }

  return (
    <div className="terminal-window">
      <div className="terminal-titlebar">
        <div style={{ display: 'flex', alignItems: 'center', minWidth: 0 }}>
          <div className="terminal-dots" aria-hidden="true">
            <span className="terminal-dot red" />
            <span className="terminal-dot yellow" />
            <span className="terminal-dot green" />
          </div>
          <span className="terminal-title">{title}</span>
        </div>

        <div className="terminal-actions">
          {prettyJson !== null && (
            <button
              type="button"
              className="btn btn-ghost btn-xs"
              aria-pressed={formatJson}
              onClick={() => setFormatJson((v) => !v)}
              style={{ color: formatJson ? '#5ac8fa' : '#94a3b8' }}
              title="在结构化格式化 JSON 与原始文本之间切换"
            >
              {formatJson ? 'JSON 格式化' : '原始文本'}
            </button>
          )}

          {hasAnsiEscapes && !(formatJson && prettyJson !== null) && (
            <button
              type="button"
              className="btn btn-ghost btn-xs"
              aria-pressed={cleanAnsi}
              onClick={() => setCleanAnsi((v) => !v)}
              style={{ color: cleanAnsi ? '#5ac8fa' : '#94a3b8' }}
              title="切换是否清洗 ANSI 终端控制字符"
            >
              {cleanAnsi ? '清洗 ANSI' : '原始 ANSI'}
            </button>
          )}

          <button
            type="button"
            className="btn btn-ghost btn-xs"
            aria-pressed={showLineNumbers}
            onClick={() => setShowLineNumbers((v) => !v)}
            style={{ color: showLineNumbers ? '#5ac8fa' : '#94a3b8' }}
            title="显示/隐藏输出行号"
          >
            行号
          </button>

          <button
            type="button"
            className="btn btn-ghost btn-xs"
            aria-pressed={wrapLines}
            onClick={() => setWrapLines((v) => !v)}
            style={{ color: wrapLines ? '#5ac8fa' : '#94a3b8' }}
            title="切换长行自动换行或水平滚动"
          >
            {wrapLines ? '换行' : '不换行'}
          </button>

          {onEncodingChange && (
            <>
              <input
                className="form-input terminal-encoding"
                aria-label="日志源编码"
                list={sourceOptions}
                title="源编码：auto 为自动识别，也可输入字符集名称。按 Enter 或离开输入框应用，回显统一为 UTF-8。"
                value={sourceDraft}
                maxLength={64}
                onChange={(event) => setSourceDraft(event.target.value)}
                onKeyDown={(event) => { if (event.key === 'Enter') event.currentTarget.blur() }}
                onBlur={() => {
                  const selected = sourceDraft.trim() || 'auto'
                  setSourceDraft(selected)
                  if (selected !== encoding) onEncodingChange(selected)
                }}
              />
              <datalist id={sourceOptions}>
                <option value="auto" label="自动识别源编码" />
                <option value="UTF-8" />
                <option value="GB18030" />
                <option value="GBK" />
                <option value="UTF-16LE" />
                <option value="UTF-16BE" />
                <option value="windows-1252" />
                <option value="Shift_JIS" />
                <option value="IBM850" />
              </datalist>
            </>
          )}

          {onRefresh && (
            <button
              type="button"
              className="btn btn-ghost btn-xs"
              onClick={onRefresh}
              disabled={loading}
              title="从头刷新输出"
            >
              {loading ? '刷新中…' : '刷新'}
            </button>
          )}

          {hasMore && onLoadMore && (
            <button
              type="button"
              className="btn btn-secondary btn-xs"
              onClick={onLoadMore}
              disabled={loading}
            >
              加载更多
            </button>
          )}

          {hasMore && onLoadAll && (
            <button
              type="button"
              className="btn btn-secondary btn-xs"
              onClick={onLoadAll}
              disabled={loading}
              title="连续拉取剩余输出（单次最多 256 KiB）"
            >
              加载全部
            </button>
          )}

          <button
            type="button"
            className="btn btn-ghost btn-xs"
            onClick={() => setAutoScroll((prev) => !prev)}
            aria-pressed={autoScroll}
            style={{ color: autoScroll ? '#5ac8fa' : '#94a3b8' }}
          >
            {autoScroll && <CheckIcon size={11} />}
            <span>{autoScroll ? '自动跟随' : '锁定滚动'}</span>
          </button>

          {content && (
            <button
              type="button"
              className="btn btn-ghost btn-xs"
              onClick={handleDownload}
              title="下载当前输出为本地文件"
            >
              <DownloadIcon size={11} />
              <span>下载</span>
            </button>
          )}

          <CopyButton text={displayText} label="复制" />
        </div>
      </div>

      {/* Output Diagnostics & Inline Search Bar */}
      <div className={`terminal-status-strip ${live ? 'live' : ''}`}>
        <div className="terminal-status-meta tabular">
          <span>{live ? '实时接收 · 等待宿主机回传' : '输出记录'}</span>
          {totalBytes !== undefined && (
            <span>
              已读 {formatBytes(loadedBytes ?? 0)} / {formatBytes(totalBytes)}
            </span>
          )}
          <span>
            {normalizedFilter
              ? `匹配 ${visibleLines.length} / ${allLines.length} 行`
              : `${allLines.length} 行 · ${displayText.length.toLocaleString()} 字`}
          </span>
          {detectedEncoding && (
            <span title="服务端自动识别或指定的输出源字符集">
              编码: {detectedEncoding} → UTF-8
            </span>
          )}
          {decodingError && (
            <span style={{ color: '#fbbf24' }}>存在解码替换字符</span>
          )}
          {receivedAt != null && (
            <span>最近接收 {new Date(receivedAt).toLocaleTimeString('zh-CN', { hour12: false })}</span>
          )}
        </div>

        <div className="terminal-search-wrap">
          <SearchIcon size={11} style={{ color: '#94a3b8', flexShrink: 0 }} />
          <input
            type="search"
            aria-label="在输出中搜索过滤"
            className="terminal-search-input"
            placeholder="过滤输出关键词…"
            value={searchQuery}
            onChange={(event) => setSearchQuery(event.target.value)}
          />
        </div>
      </div>

      <div
        ref={bodyRef}
        className={`terminal-body ${wrapLines ? 'is-wrap' : 'is-nowrap'} ${showLineNumbers ? 'with-lines' : ''}`}
      >
        {visibleLines.length > 0 ? (
          showLineNumbers ? (
            <div className="terminal-lines">
              {visibleLines.map((item) => (
                <div key={item.lineNumber} className="terminal-line">
                  <span className="terminal-ln tabular" aria-hidden="true">{item.lineNumber}</span>
                  <span className="terminal-line-text">{item.text || '\u200B'}</span>
                </div>
              ))}
            </div>
          ) : (
            <pre className="terminal-raw-pre">
              {visibleLines.map((item) => item.text).join('\n')}
            </pre>
          )
        ) : (
          <div style={{ color: '#64748b' }}>
            {normalizedFilter
              ? `未找到包含「${searchQuery.trim()}」的输出行`
              : live
                ? '等待宿主机回传输出…'
                : '-- 暂无输出内容 --'}
          </div>
        )}
      </div>
    </div>
  )
}
