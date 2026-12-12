import { HeaderLogo } from '@brand/HeaderLogo'

/** 後台頁首左上角：品牌標誌（各品牌資料夾的 HeaderLogo）＋「管理後台」。 */
export function BrandLockup({ compact = false }: { compact?: boolean }) {
  return (
    <div className="flex shrink-0 items-center gap-2.5">
      <HeaderLogo />
      {!compact && (
        <span className="hidden items-center gap-2.5 md:flex">
          <span aria-hidden="true" className="h-3 w-px bg-[var(--border-strong)]" />
          <span className="text-[13px] leading-none whitespace-nowrap text-[color:var(--text-secondary)]">管理後台</span>
        </span>
      )}
    </div>
  )
}
