import { CaretLeft, CaretRight } from '@phosphor-icons/react'
import { Button } from '@/components/ui/button'

export function TablePagination({ page, pageSize, total, more = false, onPageChange }: { page: number; pageSize: number; total: number; more?: boolean; onPageChange: (p: number) => void }) {
  const pages = Math.max(1, Math.ceil(total / pageSize))
  const from = total === 0 ? 0 : (page - 1) * pageSize + 1
  const to = Math.min(total, page * pageSize)
  // 窄螢幕放不下時，筆數一行、翻頁一行，文字不斷行
  return (
    <div className="flex flex-wrap items-center justify-between gap-x-3 gap-y-2 text-xs text-[color:var(--text-secondary)]">
      <span className="whitespace-nowrap">{more ? '超過' : '共'} {total.toLocaleString()} 筆{total > 0 && `，顯示第 ${from}–${to} 筆`}{more && '（請縮小範圍查看更多）'}</span>
      <div className="flex items-center gap-1">
        <Button size="sm" variant="outline" disabled={page <= 1} onClick={() => onPageChange(page - 1)} aria-label="上一頁">
          <CaretLeft /> 上一頁
        </Button>
        <span className="px-2 whitespace-nowrap">第 {page} / {pages} 頁</span>
        <Button size="sm" variant="outline" disabled={page >= pages} onClick={() => onPageChange(page + 1)} aria-label="下一頁">
          下一頁 <CaretRight />
        </Button>
      </div>
    </div>
  )
}

export function usePaged<T>(items: T[], page: number, pageSize: number): T[] {
  return items.slice((page - 1) * pageSize, page * pageSize)
}
