import type { ReactNode } from 'react'
import { Check, Copy, Warning } from '@phosphor-icons/react'
import { Button } from '@/components/ui/button'
import { useCopy } from '@/lib/use-copy'
import type { RescueKit } from '@/api'

export function RescueKitReveal({ kit, acknowledged, onAcknowledgedChange }: {
  kit: RescueKit
  acknowledged: boolean
  onAcknowledgedChange: (v: boolean) => void
}) {
  return (
    <div className="flex flex-col gap-3">
      <p className="text-[13px] leading-relaxed text-[color:var(--text-secondary)]">
        請把兩個信封分別列印、密封，交給兩位不同的非管理員保管（例如直屬主管與資安）；開封需兩人在場並登記。拿到其中一封的人，單獨登不進後台。
      </p>
      <Envelope title="備援碼信封" subtitle="驗證器無法使用時代替 6 位數；8 組，每組只能用一次" copyText={kit.backupCodes.join('\n')}>
        <div className="grid grid-cols-2 gap-x-6 gap-y-1 sm:grid-cols-4">
          {kit.backupCodes.map((c) => <code key={c} className="font-mono text-[14px] tracking-wide select-all">{c}</code>)}
        </div>
      </Envelope>
      <Envelope title="密碼重設碼信封" subtitle="忘記密碼時使用；只能用一次，用時仍需要驗證器或備援碼" copyText={kit.resetCode}>
        <code className="font-mono text-[15px] tracking-wide break-all select-all">{kit.resetCode}</code>
      </Envelope>
      <div className="rounded-lg border border-[color:var(--warning)]/40 bg-[var(--warning-bg)] px-3.5 py-3 text-[13px] leading-relaxed text-[color:var(--warning-text)]">
        <div className="flex items-start gap-2">
          <Warning size={18} weight="fill" className="mt-0.5 shrink-0" />
          <div>只會顯示這一次。之後用掉任何一封，請立即重新產生整套並換掉紙本；舊的會全部作廢。</div>
        </div>
      </div>
      <label className="flex cursor-pointer items-start gap-2 text-[13px] text-foreground">
        <input type="checkbox" className="mt-0.5 size-4 accent-[var(--brand-accent)]" checked={acknowledged} onChange={(e) => onAcknowledgedChange(e.target.checked)} />
        <span>我已分別列印兩個信封，並會密封交給兩位保管人</span>
      </label>
    </div>
  )
}

function Envelope({ title, subtitle, copyText, children }: { title: string; subtitle: string; copyText: string; children: ReactNode }) {
  const { copied, copy } = useCopy()
  return (
    <div className="flex flex-col gap-2.5 rounded-lg border bg-[var(--surface-muted)] px-3.5 py-3">
      <div className="flex items-start justify-between gap-3">
        <div>
          <div className="text-[13px] font-medium text-foreground">{title}</div>
          <div className="text-xs text-[color:var(--text-muted)]">{subtitle}</div>
        </div>
        <Button
          type="button"
          size="sm"
          variant="outline"
          className="shrink-0"
          onClick={() => copy(copyText)}
        >
          {copied ? <Check weight="bold" /> : <Copy />} {copied ? '已複製' : '複製'}
        </Button>
      </div>
      {children}
    </div>
  )
}
