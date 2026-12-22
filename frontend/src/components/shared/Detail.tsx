import type { ReactNode } from 'react'
import { cn } from '@/lib/utils'

/** children 為 null 時只有標題列（例如收合中的區塊）。 */
export function Section({ title, actions, children, className, bodyClassName }: { title: string; actions?: ReactNode; children: ReactNode; className?: string; bodyClassName?: string }) {
  const hasBody = children !== null && children !== undefined && children !== false
  return (
    <section className={cn('rounded-lg border bg-card', className)}>
      <div className={cn('flex items-center justify-between gap-3 px-4 py-2.5', hasBody && 'border-b')}>
        <h3 className="text-[13px] font-semibold">{title}</h3>
        {actions && <div className="flex items-center gap-2">{actions}</div>}
      </div>
      {hasBody && <div className={cn('px-4 py-3', bodyClassName)}>{children}</div>}
    </section>
  )
}

export function FieldGrid({ children, cols = 2 }: { children: ReactNode; cols?: 1 | 2 | 3 }) {
  return <dl className={cn('grid gap-x-6 gap-y-3', cols === 1 ? 'grid-cols-1' : cols === 2 ? 'grid-cols-2' : 'grid-cols-2 md:grid-cols-3')}>{children}</dl>
}

export function Field({ label, children, span, className }: { label: string; children: ReactNode; span?: boolean; className?: string }) {
  return (
    <div className={cn('flex min-w-0 flex-col gap-0.5', span && 'col-span-full', className)}>
      <dt className="text-xs text-[color:var(--text-muted)]">{label}</dt>
      <dd className="min-w-0 text-[13px] text-foreground">{children ?? '—'}</dd>
    </div>
  )
}

export function EmptyState({ children, className }: { children: ReactNode; className?: string }) {
  return <div className={cn('rounded-lg border border-dashed px-4 py-8 text-center text-[13px] text-[color:var(--text-muted)]', className)}>{children}</div>
}

export function FormField({ label, required, hint, error, children, className }: {
  label: string
  required?: boolean
  hint?: string
  error?: string
  children: ReactNode
  className?: string
}) {
  return (
    <label className={cn('flex flex-col gap-1.5', className)}>
      <span className="text-[13px] font-medium text-foreground">
        {label}
        {required && <span className="ml-0.5 text-[color:var(--brand-accent-strong)]">*</span>}
      </span>
      {children}
      {error ? <span role="alert" className="text-xs text-[color:var(--danger-text)]">{error}</span> : hint ? <span className="text-xs text-[color:var(--text-muted)]">{hint}</span> : null}
    </label>
  )
}

export function Steps({ steps, current }: { steps: string[]; current: number }) {
  return (
    <ol className="flex items-center gap-2 text-xs">
      {steps.map((s, i) => {
        const state = i < current ? 'done' : i === current ? 'current' : 'todo'
        return (
          <li key={s} className="flex items-center gap-2">
            <span
              className={cn(
                'grid size-5 place-items-center rounded-full text-[11px] font-semibold',
                state === 'current' && 'bg-brand text-white',
                state === 'done' && 'bg-ink text-white',
                state === 'todo' && 'bg-muted text-[color:var(--text-muted)]',
              )}
            >
              {i + 1}
            </span>
            {/* 窄螢幕只留目前這一步的名稱，其他步驟只顯示編號（名稱留給螢幕閱讀器），四步才排得進一行 */}
            <span className={cn('whitespace-nowrap', state === 'current' ? 'font-medium text-foreground' : 'text-[color:var(--text-muted)] max-md:sr-only')}>{s}</span>
            {i < steps.length - 1 && <span className="mx-1 h-px w-6 bg-[var(--border-strong)] max-md:w-3" />}
          </li>
        )
      })}
    </ol>
  )
}

export function JsonBlock({ value, className }: { value: unknown; className?: string }) {
  const text = typeof value === 'string' ? value : JSON.stringify(value, null, 2)
  return <pre className={cn('max-h-80 overflow-auto rounded-md bg-[var(--surface-muted)] px-3 py-2.5 font-mono text-[12px] leading-relaxed whitespace-pre-wrap break-all', className)}>{text ?? 'null'}</pre>
}
