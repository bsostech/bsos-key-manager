import { Check, Copy } from '@phosphor-icons/react'
import { cn } from '@/lib/utils'
import { useCopy } from '@/lib/use-copy'

export function CopyButton({ value, label = '複製', className }: { value: string; label?: string; className?: string }) {
  const { copied, copy } = useCopy()
  return (
    <button
      type="button"
      aria-label={label}
      title={label}
      onClick={(e) => {
        e.stopPropagation()
        copy(value)
      }}
      className={cn('inline-flex size-6 shrink-0 items-center justify-center rounded-sm text-[color:var(--text-muted)] transition-colors hover:bg-muted hover:text-foreground', className)}
    >
      {copied ? <Check size={14} weight="bold" className="text-[color:var(--success)]" /> : <Copy size={14} />}
    </button>
  )
}

export function Mono({ value, short, className }: { value: string; short?: string; className?: string }) {
  return (
    <span className={cn('inline-flex max-w-full min-w-0 items-center gap-1', className)}>
      <code className="truncate font-mono text-[12.5px]" title={value}>{short ?? value}</code>
      <CopyButton value={value} />
    </span>
  )
}
