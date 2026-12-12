import { useEffect } from 'react'
import {
  ChevronLeftIcon,
  ChevronRightIcon,
  ChevronsLeftIcon,
  ChevronsRightIcon,
  RefreshCwIcon,
} from '../icons/Icons'
import { useToast } from './ToastProvider'

export interface PaginationBarProps {
  currentPage: number
  totalPages: number
  totalItems: number
  startIndex?: number
  endIndex?: number
  onPageChange: (page: number) => void
  pageSize?: number
  onPageSizeChange?: (pageSize: number) => void
  pageSizeOptions?: number[]
  serverHasMore?: boolean
  serverLoading?: boolean
  serverError?: string
  onServerLoadMore?: () => void
  compact?: boolean
  unit?: string
}

export function PaginationBar({
  currentPage,
  totalPages,
  totalItems,
  startIndex,
  endIndex,
  onPageChange,
  pageSize,
  onPageSizeChange,
  pageSizeOptions = [10, 20, 50],
  serverHasMore = false,
  serverLoading = false,
  serverError = '',
  onServerLoadMore,
  compact = false,
  unit = '项',
}: PaginationBarProps) {
  const notify = useToast()
  useEffect(() => {
    if (serverError) notify(serverError, 'error')
  }, [serverError, notify])

  if (totalItems === 0 && !serverHasMore && !serverError) {
    return null
  }

  const getPageNumbers = (): (number | string)[] => {
    if (totalPages <= 7) return Array.from({ length: totalPages }, (_, i) => i + 1)
    if (currentPage <= 4) return [1, 2, 3, 4, 5, '...', totalPages]
    if (currentPage >= totalPages - 3) return [1, '...', totalPages - 4, totalPages - 3, totalPages - 2, totalPages - 1, totalPages]
    return [1, '...', currentPage - 1, currentPage, currentPage + 1, '...', totalPages]
  }

  const pages = getPageNumbers()
  const displayStart = startIndex ?? (totalItems === 0 ? 0 : (currentPage - 1) * (pageSize ?? 10) + 1)
  const displayEnd = endIndex ?? Math.min(totalItems, currentPage * (pageSize ?? 10))

  return (
    <div className={`pagination-container ${compact ? 'compact' : ''}`}>
      <div className="pagination-inner">
        <div className="pagination-summary">
          <span className="pagination-range font-mono tabular">
            {displayStart}–{displayEnd} / {totalItems} {unit}
          </span>

          {onPageSizeChange && pageSize && !compact && (
            <select
              className="pagination-size-select"
              value={pageSize}
              onChange={(event) => onPageSizeChange(Number(event.target.value))}
              aria-label="每页显示条数"
            >
              {pageSizeOptions.map((opt) => (
                <option key={opt} value={opt}>
                  {opt} {unit}/页
                </option>
              ))}
            </select>
          )}

          {(serverHasMore || serverError) && onServerLoadMore && (
            <button
              type="button"
              className="pagination-cloud-btn"
              onClick={onServerLoadMore}
              disabled={serverLoading}
              title="拉取云端历史后续记录"
            >
              <RefreshCwIcon size={11} className={serverLoading ? 'is-spinning' : ''} />
              <span>{serverLoading ? '同步中…' : serverError ? '重试加载' : '加载更多云端数据'}</span>
            </button>
          )}
        </div>

        <div className="pagination-nav">
          {!compact && totalPages > 4 && (
            <button
              type="button"
              className="page-nav-btn icon-only"
              onClick={() => onPageChange(1)}
              disabled={currentPage <= 1}
              title="第一页"
              aria-label="第一页"
            >
              <ChevronsLeftIcon size={13} />
            </button>
          )}

          <button
            type="button"
            className="page-nav-btn prev-btn"
            onClick={() => onPageChange(currentPage - 1)}
            disabled={currentPage <= 1}
            aria-label="上一页"
          >
            <ChevronLeftIcon size={13} />
            {!compact && <span>上一页</span>}
          </button>

          {compact ? (
            <span className="pagination-compact-indicator font-mono tabular">
              {currentPage} / {totalPages}
            </span>
          ) : (
            <div className="page-numbers">
              {pages.map((item, idx) => {
                if (item === '...') {
                  return <span key={`ellipsis-${idx}`} className="page-ellipsis">…</span>
                }
                const pageNum = item as number
                const isActive = pageNum === currentPage
                return (
                  <button
                    key={pageNum}
                    type="button"
                    className={`page-num-btn tabular ${isActive ? 'active' : ''}`}
                    onClick={() => onPageChange(pageNum)}
                    aria-current={isActive ? 'page' : undefined}
                  >
                    {pageNum}
                  </button>
                )
              })}
            </div>
          )}

          <button
            type="button"
            className="page-nav-btn next-btn"
            onClick={() => onPageChange(currentPage + 1)}
            disabled={currentPage >= totalPages}
            aria-label="下一页"
          >
            {!compact && <span>下一页</span>}
            <ChevronRightIcon size={13} />
          </button>

          {!compact && totalPages > 4 && (
            <button
              type="button"
              className="page-nav-btn icon-only"
              onClick={() => onPageChange(totalPages)}
              disabled={currentPage >= totalPages}
              title="最后一页"
              aria-label="最后一页"
            >
              <ChevronsRightIcon size={13} />
            </button>
          )}
        </div>
      </div>
    </div>
  )
}
