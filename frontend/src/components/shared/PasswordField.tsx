import { useEffect, useRef } from 'react'
import { Input } from '@/components/ui/input'
import { FormField } from '@/components/shared/Detail'

export function PasswordField({ value, onChange, error, onEnter, autoFocus }: {
  value: string
  onChange: (v: string) => void
  error?: string
  onEnter?: () => void
  autoFocus?: boolean
}) {
  const ref = useRef<HTMLInputElement>(null)
  useEffect(() => { if (error) ref.current?.focus() }, [error])

  return (
    <FormField label="管理員密碼" required hint="這是高風險操作，請再輸入一次您的登入密碼確認。" error={error}>
      <Input
        ref={ref}
        type="password"
        value={value}
        autoFocus={autoFocus}
        onChange={(e) => onChange(e.target.value)}
        // 不用 current-password：密碼管理工具會把整個彈窗當成登入表單，把前面的欄位當成帳號填入。
        autoComplete="off"
        onKeyDown={(e) => { if (e.key === 'Enter' && value) onEnter?.() }}
      />
    </FormField>
  )
}
