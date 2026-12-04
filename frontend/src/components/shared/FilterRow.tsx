import { useEffect, useRef, useState, type ReactNode } from 'react'
import { MagnifyingGlass } from '@phosphor-icons/react'
import { Input } from '@/components/ui/input'
import { cn } from '@/lib/utils'

export function FilterRow({ children, className }: { children: ReactNode; className?: string }) {
  return <div className={cn('flex flex-wrap items-center gap-2', className)}>{children}</div>
}

const SEARCH_DELAY_MS = 300

/**
 * 搜尋框：打字中的內容留在這裡，停 300 毫秒才交給 onChange，Enter 立刻交出去；和上一次交出去的相同就不再交。
 * 注音、拼音選字中不算打完，選好字才開始計時。value 只在掛上時帶入。
 */
export function FilterSearch({ value, onChange, placeholder, className }: {
  value: string
  onChange: (v: string) => void
  placeholder: string
  className?: string
}) {
  const [text, setText] = useState(value)
  const sent = useRef(value)
  const timer = useRef<number | undefined>(undefined)
  const composing = useRef(false)
  useEffect(() => () => window.clearTimeout(timer.current), [])

  function send(next: string) {
    window.clearTimeout(timer.current)
    if (next === sent.current) return
    sent.current = next
    onChange(next)
  }

  function sendLater(next: string) {
    window.clearTimeout(timer.current)
    timer.current = window.setTimeout(() => send(next), SEARCH_DELAY_MS)
  }

  return (
    <div className={cn('relative w-full sm:w-72', className)}>
      <MagnifyingGlass size={16} className="pointer-events-none absolute top-1/2 left-3 -translate-y-1/2 text-[color:var(--text-muted)]" />
      <Input
        aria-label={placeholder}
        value={text}
        onChange={(e) => { setText(e.target.value); if (!composing.current) sendLater(e.target.value) }}
        onCompositionStart={() => { composing.current = true; window.clearTimeout(timer.current) }}
        onCompositionEnd={(e) => { composing.current = false; sendLater(e.currentTarget.value) }}
        onKeyDown={(e) => { if (e.key === 'Enter' && !composing.current) send(e.currentTarget.value) }}
        placeholder={placeholder}
        className="h-9 bg-card pl-9 text-sm md:text-sm"
      />
    </div>
  )
}

export function FilterDate({ value, onChange, ariaLabel, max }: { value: string; onChange: (v: string) => void; ariaLabel: string; max?: string }) {
  return (
    <Input
      type="date"
      aria-label={ariaLabel}
      value={value}
      max={max}
      onChange={(e) => onChange(e.target.value)}
      className="h-9 w-[150px] bg-card text-sm md:text-sm"
    />
  )
}

interface DateRange { from: string; to: string }

/** 起訖日：兩端都填好或都清空才交給 onChange，只填一端時先留在這裡。from、to 只在掛上時帶入。 */
export function FilterDateRange({ from, to, onChange }: DateRange & { onChange: (range: DateRange) => void }) {
  const [range, setRange] = useState<DateRange>({ from, to })
  const sent = useRef<DateRange>({ from, to })

  function update(next: DateRange) {
    setRange(next)
    if (!next.from !== !next.to) return
    if (next.from === sent.current.from && next.to === sent.current.to) return
    sent.current = next
    onChange(next)
  }

  // 窄螢幕兩個日期框平分一整行，不超出卡片
  return (
    <div className="flex items-center gap-1.5 max-md:w-full max-md:[&>input]:w-auto max-md:[&>input]:flex-1">
      <FilterDate ariaLabel="起日" value={range.from} onChange={(v) => update({ ...range, from: v })} />
      <span className="text-[color:var(--text-muted)]">～</span>
      <FilterDate ariaLabel="迄日" value={range.to} onChange={(v) => update({ ...range, to: v })} />
    </div>
  )
}
