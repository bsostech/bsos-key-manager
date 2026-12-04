import { useEffect, useEffectEvent, useRef } from 'react'
import { flushSync } from 'react-dom'
import { Input } from '@/components/ui/input'

export const OTP_LENGTH = 6
/** 打滿後停多久才自動送出，讓人看一眼、來得及改。 */
const AUTO_SUBMIT_DELAY_MS = 250

/**
 * 驗證器 6 位數：輸入滿 6 位停 250 毫秒自動送出，Enter 立刻送出；能不能送由呼叫端的送出函式判斷。
 * 計時只跟著輸入值：改任何一位或欄位卸載就取消，請求結束時不會重新起算。
 * 送出中用 readOnly 而不是 disabled，焦點才不會掉到頁面上。
 * 只收數字，超過 6 位的輸入整筆不收，貼上 10 位數不會截成前 6 位送出。
 */
export function OtpInput({ value, onChange, onSubmit, busy, refocusOnError, autoFocus, autoComplete = 'one-time-code' }: {
  value: string
  onChange: (v: string) => void
  onSubmit: () => void
  busy: boolean
  /** 驗錯時的錯誤訊息：不在這裡顯示，只用來在錯誤出現時把焦點放回輸入框。 */
  refocusOnError?: string
  autoFocus?: boolean
  autoComplete?: 'one-time-code' | 'off'
}) {
  const ref = useRef<HTMLInputElement>(null)
  const submit = useEffectEvent(() => flushSync(onSubmit))

  useEffect(() => {
    if (value.length !== OTP_LENGTH) return
    const t = window.setTimeout(submit, AUTO_SUBMIT_DELAY_MS)
    return () => window.clearTimeout(t)
  }, [value])

  useEffect(() => { if (refocusOnError) ref.current?.focus() }, [refocusOnError])

  return (
    <Input
      ref={ref}
      value={value}
      onChange={(e) => { const digits = e.target.value.replace(/\D/g, ''); if (digits.length <= OTP_LENGTH) onChange(digits) }}
      onKeyDown={(e) => { if (e.key === 'Enter') { e.preventDefault(); onSubmit() } }}
      readOnly={busy}
      aria-disabled={busy || undefined}
      inputMode="numeric"
      autoComplete={autoComplete}
      placeholder="6 位數"
      className="font-mono tracking-[0.3em] aria-disabled:opacity-50"
      autoFocus={autoFocus}
    />
  )
}
