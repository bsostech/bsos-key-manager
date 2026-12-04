import { Input } from '@/components/ui/input'
import { FormField } from '@/components/shared/Detail'
import { OTP_LENGTH, OtpInput } from '@/components/shared/OtpInput'
import type { SecondFactor } from '@/api'

/** 備援碼 XXXX-XXXX（去掉連字號 8 碼）。 */
export const BACKUP_CODE_LENGTH = 8
export const plainCode = (s: string) => s.replace(/[^0-9A-Z]/g, '')
export const keepCode = (s: string, max: number) => s.toUpperCase().replace(/[^0-9A-Z-]/g, '').slice(0, max)
export const secondFactorReady = (factor: SecondFactor, code: string) =>
  factor === 'backup-code' ? plainCode(code).length === BACKUP_CODE_LENGTH : code.length === OTP_LENGTH

export function SecondFactorField({ factor, onFactorChange, code, onCodeChange, error, busy, onEnter }: {
  factor: SecondFactor
  onFactorChange: (f: SecondFactor) => void
  code: string
  onCodeChange: (v: string) => void
  error?: string
  busy: boolean
  onEnter: () => void
}) {
  const backup = factor === 'backup-code'
  const keyDown = (e: React.KeyboardEvent) => { if (e.key === 'Enter' && secondFactorReady(factor, code)) onEnter() }
  return (
    <div className="flex flex-col gap-1.5">
      <FormField
        label={backup ? '備援碼' : '驗證器驗證碼'}
        required
        hint={backup ? '請拆開備援碼信封，輸入一組尚未使用的備援碼；用過的那一組就作廢。' : '請輸入目前驗證器 App 顯示的 6 位數，確認是本人操作。'}
        error={error}
      >
        {backup
          ? <Input value={code} onChange={(e) => onCodeChange(keepCode(e.target.value, 9))} placeholder="XXXX-XXXX" className="font-mono tracking-wide" autoComplete="off" onKeyDown={keyDown} />
          : <OtpInput value={code} onChange={onCodeChange} onSubmit={onEnter} busy={busy} refocusOnError={error} />}
      </FormField>
      <button
        type="button"
        className="self-start text-xs text-[color:var(--text-secondary)] underline-offset-4 transition-colors hover:text-foreground hover:underline"
        onClick={() => { onFactorChange(backup ? 'totp' : 'backup-code'); onCodeChange('') }}
      >
        {backup ? '改回輸入驗證器 6 位數' : '驗證器不在手上？改用備援碼'}
      </button>
    </div>
  )
}
