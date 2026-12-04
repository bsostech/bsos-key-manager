import { Check, Copy, Warning } from '@phosphor-icons/react'
import { Button } from '@/components/ui/button'
import { useCopy } from '@/lib/use-copy'

export function SecretReveal({ secret, warning }: { secret: string; warning: string }) {
  const { copied, copy } = useCopy()
  return (
    <div className="flex flex-col gap-3">
      <div className="rounded-lg border border-[color:var(--warning)]/40 bg-[var(--warning-bg)] px-3.5 py-3 text-[13px] leading-relaxed text-[color:var(--warning-text)]">
        <div className="flex items-start gap-2">
          <Warning size={18} weight="fill" className="mt-0.5 shrink-0" />
          <div>{warning}</div>
        </div>
      </div>
      <div className="flex items-center gap-2 rounded-lg border bg-[var(--surface-muted)] px-3.5 py-3">
        <code className="min-w-0 flex-1 font-mono text-[15px] tracking-wide break-all select-all">{secret}</code>
        <Button
          type="button"
          size="sm"
          variant="outline"
          onClick={() => copy(secret)}
        >
          {copied ? <Check weight="bold" /> : <Copy />} {copied ? '已複製' : '複製'}
        </Button>
      </div>
    </div>
  )
}
