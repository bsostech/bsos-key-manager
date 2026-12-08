import { useEffect, useRef, useState, type ReactNode } from 'react'
import { DropdownMenu, Popover } from 'radix-ui'
import { CaretDown, FileText, Warning, X } from '@phosphor-icons/react'
import { Button } from '@/components/ui/button'
import { AppFooter } from '@/components/shared/AppFooter'
import { BrandLockup } from '@/components/shared/BrandMark'
import { cn } from '@/lib/utils'
import { API_MODE, refreshInstitutions, refreshMail, RESCUE_LOW_WATERMARK, rescueStatus, systemHealth, type SystemHealth } from '@/api'
import { fmtDateTime } from '@/lib/format'
import { mailDeliveryLine, systemHealthItemsBySeverity, systemHealthItemValue, systemHealthLines, systemHealthSummary } from '@/lib/system-health'
import { Badge } from '@/components/shared/Badge'
import type { AdminSession } from '@/mock/types'
import { watch, type Live } from './live-refresh'
import type { DeliveriesPreset } from '@/lib/mail'

export type TabKey = 'institutions' | 'calls' | 'audit' | 'mail' | 'deliveries'

export const TABS: { key: TabKey; label: string }[] = [
  // 管理頁在前、紀錄頁在後
  { key: 'institutions', label: '客戶管理' },
  { key: 'mail', label: '郵件通知管理' },
  { key: 'calls', label: '客戶 API 呼叫紀錄' },
  { key: 'audit', label: '管理員操作紀錄' },
  { key: 'deliveries', label: '通知信寄送紀錄' },
]

/** 哪些頁籤自動重抓（規則見 live-refresh.ts）；三個紀錄頁每次切過去自己會查，不在這裡。 */
const LIVE: Partial<Record<TabKey, Live>> = {
  institutions: { load: refreshInstitutions, pollMs: 60_000 },
  mail: { load: refreshMail },
}

export function Shell({ tab, onTabChange, onOpenMailDeliveries, session, onLogout, demoMenu, onChangePassword, onResetMfa, onRegenerateRescue, children }: {
  tab: TabKey
  onTabChange: (t: TabKey) => void
  /** 頁首提示列的通知信寄送那一行，連到「通知信寄送紀錄」頁籤：有信卡著就預帶「等待寄出」，否則預帶「失敗」。 */
  onOpenMailDeliveries: (preset?: DeliveriesPreset) => void
  session: AdminSession
  onLogout: () => void
  /** 示範項目，只有 mock 模式有；沒給就不出現在選單（字樣由呼叫端帶入，prod 的建置產物才不會含示範字樣） */
  demoMenu?: { label: string; onSelect: () => void }[]
  onChangePassword: () => void
  onResetMfa: () => void
  onRegenerateRescue: () => void
  children: ReactNode
}) {
  // 救援信封提醒：這次登入用了信封、或備援碼快用完，提醒換新；登入後重新產生過就不再提醒。
  const [noticeDismissed, setNoticeDismissed] = useState(false)
  const rescue = rescueStatus(session.username)
  const renewedSinceLogin = !!rescue.issuedAt && rescue.issuedAt > session.loginAt
  const notice = renewedSinceLogin ? null
    : session.loginMethod === 'reset-code' ? '你剛用密碼重設碼登入，密碼重設碼信封已作廢。請立即重新產生救援信封，並把新的紙本交回兩位保管人。'
    : session.loginMethod === 'backup-code' ? `你剛用備援碼登入，備援碼信封剩餘 ${rescue.remainingBackup} 組。剛輸入的那一組已作廢，請在紙本上劃掉。請儘快重新產生救援信封，並把新的紙本交回兩位保管人。`
    : rescue.issued && rescue.remainingBackup <= RESCUE_LOW_WATERMARK ? `備援碼信封只剩 ${rescue.remainingBackup} 組備援碼。請儘快重新產生救援信封並更換紙本。`
    : null

  // 頁籤列放不下而左右滑動時，不管是點頁籤還是從別頁跳過來，都把目前的頁籤捲進來；只動頁籤列，不捲整頁
  const navRef = useRef<HTMLElement>(null)
  useEffect(() => {
    const nav = navRef.current
    const active = nav?.querySelector('[aria-current="page"]')
    if (!nav || !active) return
    const n = nav.getBoundingClientRect(), a = active.getBoundingClientRect()
    if (a.left < n.left) nav.scrollLeft -= n.left - a.left
    else if (a.right > n.right) nav.scrollLeft += a.right - n.right
  }, [tab])

  // 系統檢查：登入後抓一次，之後每 10 分鐘；抓不到就保留上一次的結果，不打擾操作。問題處理好之前不能關掉。
  const [health, setHealth] = useState<SystemHealth | null>(null)
  useEffect(() => {
    const load = () => { systemHealth().then(setHealth, () => {}) }
    load()
    const timer = window.setInterval(load, 10 * 60_000)
    return () => window.clearInterval(timer)
  }, [])

  // 自動重抓（prod）：剛登入時資料才載入過，這一頁先不送；之後每次切過來立刻送
  const lastTab = useRef(tab)
  useEffect(() => {
    const entered = lastTab.current !== tab
    lastTab.current = tab
    const live = LIVE[tab]
    if (API_MODE !== 'prod' || !live) return
    return watch(live, entered)
  }, [tab])
  const healthLines = health ? systemHealthLines(health) : []
  const mailLine = health ? mailDeliveryLine(health.mailDelivery) : null
  const healthCritical = healthLines.some((l) => l.tone === 'critical') || mailLine?.tone === 'critical'

  return (
    <div className="flex min-h-dvh flex-col bg-[var(--bg-page)] px-6 pt-6 pb-5 md:px-12 md:pt-8 md:pb-6">
      <div className="mx-auto flex w-full max-w-[1480px] flex-1 flex-col gap-5">
        {/* 窄螢幕：「管理後台」、文件連結與使用者名稱只留圖示（aria-label 帶全文），整列不換行 */}
        <div className="flex shrink-0 items-center justify-between gap-3 px-1 md:gap-6">
          <BrandLockup />
          <div className="flex items-center gap-3 whitespace-nowrap md:gap-6">
            {health && <HealthIndicator health={health} />}
            <a
              href="./docs/institution-api.html"
              target="_blank"
              rel="noreferrer"
              aria-label="客戶 API 文件"
              className="inline-flex h-8 min-w-8 items-center justify-center gap-1.5 rounded-md text-[13px] text-[color:var(--text-secondary)] underline-offset-4 md:min-w-0 transition-colors hover:text-foreground hover:underline"
            >
              <FileText size={16} /> <span className="hidden md:inline">客戶 API 文件</span>
            </a>
            <DropdownMenu.Root>
              <DropdownMenu.Trigger asChild>
                <button type="button" aria-label={session.displayName} className="inline-flex h-8 items-center gap-1.5 rounded-md px-1.5 text-[13px] text-foreground transition-colors hover:bg-black/5 md:px-2.5">
                  <span className="grid size-6 place-items-center rounded-full bg-ink text-[11px] font-semibold text-white">{session.displayName.slice(0, 1)}</span>
                  <span className="hidden md:inline">{session.displayName}</span>
                  <CaretDown size={12} />
                </button>
              </DropdownMenu.Trigger>
              <DropdownMenu.Portal>
                <DropdownMenu.Content align="end" sideOffset={6} className="z-50 min-w-48 rounded-lg border border-[var(--border-hairline)] bg-popover p-1 text-[13px] shadow-card">
                  <div className="px-2.5 py-1.5 text-xs text-[color:var(--text-muted)]">{session.ip ? `${session.username}・${session.ip}` : session.username}</div>
                  <DropdownMenu.Separator className="my-1 h-px bg-border" />
                  <MenuItem onSelect={onChangePassword}>變更密碼</MenuItem>
                  <MenuItem onSelect={onResetMfa}>重新綁定驗證器</MenuItem>
                  <MenuItem onSelect={onRegenerateRescue}>重新產生救援信封</MenuItem>
                  {demoMenu && demoMenu.length > 0 && (
                    <>
                      <DropdownMenu.Separator className="my-1 h-px bg-border" />
                      {demoMenu.map((m) => <MenuItem key={m.label} onSelect={m.onSelect}>{m.label}</MenuItem>)}
                    </>
                  )}
                  <DropdownMenu.Separator className="my-1 h-px bg-border" />
                  <MenuItem onSelect={onLogout}>登出</MenuItem>
                </DropdownMenu.Content>
              </DropdownMenu.Portal>
            </DropdownMenu.Root>
          </div>
        </div>
        {(healthLines.length > 0 || mailLine) && (
          <div
            role="status"
            className={cn(
              'flex items-start gap-3 rounded-xl border px-4 py-3 text-[13px] leading-relaxed',
              healthCritical
                ? 'border-[color:var(--danger)]/40 bg-[var(--danger-bg)] text-[color:var(--danger-text)]'
                : 'border-[color:var(--warning)]/40 bg-[var(--warning-bg)] text-[color:var(--warning-text)]',
            )}
          >
            <Warning size={18} weight="fill" className="mt-0.5 shrink-0" />
            <ul className="min-w-0 flex-1 space-y-0.5">
              {healthLines.map((l) => <li key={l.text}>{l.text}</li>)}
              {mailLine && (
                <li className="flex flex-wrap items-center gap-x-3 gap-y-1.5">
                  <span>{mailLine.text}</span>
                  {tab !== 'deliveries' && (
                    <Button size="sm" variant="outline" className="shrink-0"
                      onClick={() => onOpenMailDeliveries({ status: mailLine.preset })}>
                      查看寄送紀錄
                    </Button>
                  )}
                </li>
              )}
            </ul>
          </div>
        )}
        {notice && !noticeDismissed && (
          <div role="status" className="flex items-center gap-3 rounded-xl border border-[color:var(--warning)]/40 bg-[var(--warning-bg)] px-4 py-3 text-[13px] leading-relaxed text-[color:var(--warning-text)]">
            <Warning size={18} weight="fill" className="shrink-0" />
            <span className="min-w-0 flex-1">{notice}</span>
            <Button size="sm" variant="outline" onClick={onRegenerateRescue} className="shrink-0">重新產生救援信封</Button>
            <button type="button" aria-label="關閉提醒" onClick={() => setNoticeDismissed(true)} className="grid size-7 shrink-0 place-items-center rounded-full transition-colors hover:bg-black/5">
              <X size={14} />
            </button>
          </div>
        )}
        <div className="flex min-h-[560px] flex-col rounded-2xl border border-[var(--border-hairline)] bg-card shadow-card">
          <header className="flex shrink-0 items-stretch border-b border-[var(--border-hairline)] px-6">
            {/* 頁籤左緣抵銷自身內距，讓第一個標籤與下方內容齊左。窄螢幕放不下時左右滑動；-mb-px pb-px 讓選中底線壓在分隔線上而不被捲動區裁掉。 */}
            <nav ref={navRef} aria-label="功能頁籤" className="-mx-3.5 -mb-px flex items-stretch gap-1 overflow-x-auto pb-px [scrollbar-width:none]">
              {TABS.map((t) => {
                const active = t.key === tab
                return (
                  <button
                    key={t.key}
                    type="button"
                    onClick={() => onTabChange(t.key)}
                    aria-current={active ? 'page' : undefined}
                    className={cn(
                      'relative shrink-0 px-3.5 py-3.5 text-[14px] font-medium whitespace-nowrap transition-colors outline-none focus-visible:ring-2 focus-visible:ring-ring/50 focus-visible:ring-inset',
                      active ? 'text-foreground' : 'text-[color:var(--text-secondary)] hover:text-foreground',
                    )}
                  >
                    {t.label}
                    {active && <span className="absolute inset-x-3.5 -bottom-px h-[2px] bg-brand" />}
                  </button>
                )
              })}
            </nav>
          </header>
          <main className="flex-1 px-6 pt-5 pb-6">{children}</main>
        </div>
        <AppFooter />
      </div>
    </div>
  )
}

const DOT = { ok: 'bg-[var(--success)]', warning: 'bg-[var(--warning)]', critical: 'bg-[var(--danger)]' }
const TONE_TEXT = { ok: 'text-[color:var(--text-secondary)]', warning: 'text-[color:var(--warning-text)]', critical: 'text-[color:var(--danger-text)]' }

function HealthIndicator({ health }: { health: SystemHealth }) {
  const summary = systemHealthSummary(health)
  const stale = health.status === 'stale'
  // 還沒執行過時，上面的「未執行」已經說完了，不另加一行
  const problem = stale && health.checkedAt ? '已超過 2 天沒有執行' : null
  return (
    <Popover.Root>
      <Popover.Trigger asChild>
        <button
          type="button"
          aria-label={summary.text}
          className={cn('inline-flex h-8 min-w-8 items-center justify-center gap-1.5 rounded-md text-[13px] underline-offset-4 md:min-w-0 outline-none transition-colors hover:underline focus-visible:ring-2 focus-visible:ring-ring/50', TONE_TEXT[summary.tone])}
        >
          <span aria-hidden className={cn('size-2 shrink-0 rounded-full', DOT[summary.tone])} />
          <span className="hidden tabular-nums md:inline">{summary.text}</span>
        </button>
      </Popover.Trigger>
      <Popover.Portal>
        <Popover.Content
          aria-label="系統檢查結果"
          align="end"
          sideOffset={8}
          collisionPadding={16}
          className="z-50 w-[420px] max-w-[calc(100vw-2rem)] overflow-hidden outline-none rounded-lg border border-[var(--border-hairline)] bg-popover text-[13px] shadow-card"
        >
          <dl className="grid grid-cols-[auto_1fr] gap-x-4 gap-y-1 border-b border-[var(--border-hairline)] px-4 py-3">
            <dt className="text-[color:var(--text-muted)]">系統檢查</dt>
            <dd className={cn('font-medium', TONE_TEXT[summary.tone])}>{summary.label}</dd>
            {health.checkedAt && (
              <>
                <dt className="text-[color:var(--text-muted)]">檢查時間</dt>
                <dd className="tabular-nums">{fmtDateTime(health.checkedAt).slice(0, 16)}</dd>
              </>
            )}
          </dl>
          {problem && <p className="border-b border-[var(--border-hairline)] bg-[var(--danger-bg)] px-4 py-2 text-[color:var(--danger-text)]">{problem}</p>}
          {/* 逾時時的項目是最近一次的結果，不代表現在：全部灰色、不標等級，免得看成現在正常 */}
          {stale && health.checkedAt && health.items.length > 0 && (
            <p className="border-b border-[var(--border-hairline)] px-4 py-2 text-xs text-[color:var(--text-muted)]">以下是 {fmtDateTime(health.checkedAt).slice(0, 16)} 的結果，可能已經過時</p>
          )}
          {health.items.length > 0 && (
            <ul className="divide-y divide-[var(--border-hairline)]">
              {systemHealthItemsBySeverity(health.items).map((item) => (
                <li key={item.key} className="grid grid-cols-[8px_1fr_auto] items-center gap-x-3 px-4 py-2">
                  <span aria-hidden className={cn('size-2 rounded-full', stale ? 'bg-[var(--text-muted)]' : DOT[item.level])} />
                  <span className={cn('min-w-0', stale ? 'text-[color:var(--text-muted)]' : item.level !== 'ok' && 'font-medium')}>{item.name}</span>
                  <span className="flex items-center gap-2">
                    {stale ? null : item.level === 'ok'
                      ? <span className="sr-only">正常</span>
                      : <Badge tone={item.level === 'critical' ? 'danger' : 'warning'}>{item.level === 'critical' ? '嚴重' : '警告'}</Badge>}
                    <span className={cn('text-right tabular-nums', stale ? 'text-[color:var(--text-muted)]' : item.level === 'ok' ? 'text-[color:var(--text-secondary)]' : TONE_TEXT[item.level])}>{systemHealthItemValue(item)}</span>
                  </span>
                </li>
              ))}
            </ul>
          )}
        </Popover.Content>
      </Popover.Portal>
    </Popover.Root>
  )
}

function MenuItem({ children, onSelect }: { children: ReactNode; onSelect: () => void }) {
  return (
    <DropdownMenu.Item onSelect={onSelect} className="cursor-default rounded-md px-2.5 py-1.5 outline-none select-none data-highlighted:bg-accent data-highlighted:text-accent-foreground">
      {children}
    </DropdownMenu.Item>
  )
}
