import type { ReactNode } from 'react'

/** 頁首：只放標題（介面本身看得懂，不另加說明）；右側放該頁的主要動作。 */
export function PageHeader({ title, actions }: { title: string; actions?: ReactNode }) {
  return (
    <div className="flex flex-wrap items-center justify-between gap-4">
      <h2 className="text-lg font-semibold tracking-[-0.01em]">{title}</h2>
      {actions && <div className="flex items-center gap-2">{actions}</div>}
    </div>
  )
}
