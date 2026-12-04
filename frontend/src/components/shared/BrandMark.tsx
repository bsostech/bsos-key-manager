import { Mark } from '@brand/Mark'
import brand from '@brand/brand.json'

export const BrandMark = Mark

export function BrandLockup({ compact = false }: { compact?: boolean }) {
  return (
    <div className="flex shrink-0 items-center gap-2.5">
      <BrandMark size={24} />
      <div className="flex items-center gap-2.5">
        <span className="text-[15px] leading-none font-semibold tracking-[-0.01em] whitespace-nowrap text-ink">{brand.productName}</span>
        {!compact && (
          <span className="hidden items-center gap-2.5 md:flex">
            <span aria-hidden="true" className="h-3 w-px bg-[var(--border-strong)]" />
            <span className="text-[13px] leading-none whitespace-nowrap text-[color:var(--text-secondary)]">管理後台</span>
          </span>
        )}
      </div>
    </div>
  )
}
