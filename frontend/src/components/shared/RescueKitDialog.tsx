import { useEffect, useState } from 'react'
import { Button } from '@/components/ui/button'
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog'
import { PasswordField } from '@/components/shared/PasswordField'
import { RescueKitReveal } from '@/components/shared/RescueKitReveal'
import { SecondFactorField, secondFactorReady } from '@/components/shared/SecondFactorField'
import { fmtDateTime } from '@/lib/format'
import { PasswordError, regenerateRescueKit, rescueStatus, type RescueKit, type SecondFactor } from '@/api'
import type { AdminSession } from '@/mock/types'

export function RescueKitDialog({ open, onOpenChange, session }: { open: boolean; onOpenChange: (o: boolean) => void; session: AdminSession }) {
  const [password, setPassword] = useState('')
  const [factor, setFactor] = useState<SecondFactor>('totp')
  const [code, setCode] = useState('')
  const [kit, setKit] = useState<RescueKit | null>(null)
  const [acknowledged, setAcknowledged] = useState(false)
  const [error, setError] = useState<{ message: string; on: 'password' | 'factor' } | null>(null)
  const [busy, setBusy] = useState(false)
  useEffect(() => { if (open) { setPassword(''); setFactor('totp'); setCode(''); setKit(null); setAcknowledged(false); setError(null); setBusy(false) } }, [open])
  const status = rescueStatus(session.username)

  // 要求彈窗開著：按取消後內容還會淡出一下，這時自動送出的計時仍可能到點，舊信封作廢卻看不到新的。
  const canGenerate = open && Boolean(password) && secondFactorReady(factor, code) && !busy
  const passwordError = error?.on === 'password' ? error.message : undefined
  const factorError = error?.on === 'factor' ? error.message : undefined

  async function generate() {
    if (!canGenerate) return
    setBusy(true)
    setError(null)
    try {
      setKit(await regenerateRescueKit(session, password, code, factor))
      setPassword('')
    } catch (e) {
      const passwordWrong = e instanceof PasswordError && e.passwordWrong
      setError({ message: e instanceof PasswordError ? e.message : '無法產生，請稍後再試', on: passwordWrong ? 'password' : 'factor' })
      // 錯在密碼才標在密碼欄並清掉密碼；其餘（驗證碼、鎖定、連線）標在第二道驗證欄、留著密碼，只重輸驗證碼。
      if (passwordWrong) setPassword('')
    } finally {
      setBusy(false)
      setCode('')
    }
  }

  // 新信封還沒確認保存前不能關閉。
  const closable = !busy && !(kit && !acknowledged)

  return (
    <Dialog open={open} onOpenChange={(o) => { if (closable) onOpenChange(o) }}>
      <DialogContent className="sm:max-w-lg" showCloseButton={!kit}>
        <DialogHeader>
          <DialogTitle>重新產生救援信封</DialogTitle>
          <DialogDescription className="sr-only">換新備援碼與密碼重設碼</DialogDescription>
        </DialogHeader>
        {kit ? (
          <RescueKitReveal kit={kit} acknowledged={acknowledged} onAcknowledgedChange={setAcknowledged} />
        ) : (
          <div className="flex flex-col gap-4">
            <p className="text-[13px] leading-relaxed text-[color:var(--text-secondary)]">用掉任何一封、紙本遺失或保管人異動時使用。產生後，舊的備援碼與密碼重設碼全部作廢，請重新列印、密封，交回兩位保管人。</p>
            <p className="-mt-2 text-xs leading-relaxed text-[color:var(--text-muted)]">兩封信封都遺失時，請聯絡營運單位依營運程序處理。</p>
            <div className="rounded-lg border bg-[var(--surface-muted)] px-3.5 py-3 text-[13px] leading-relaxed">
              {status.issued
                ? <>目前這套於 {status.issuedAt ? fmtDateTime(status.issuedAt) : '—'} 產生：備援碼信封剩餘 {status.remainingBackup} 組、密碼重設碼信封{status.resetAvailable ? '尚未使用' : '已使用'}。</>
                : '尚未產生過救援信封。'}
            </div>
            <PasswordField value={password} onChange={setPassword} error={passwordError} onEnter={() => { if (canGenerate) void generate() }} />
            <SecondFactorField factor={factor} onFactorChange={setFactor} code={code} onCodeChange={setCode} error={factorError} busy={busy} onEnter={() => { if (canGenerate) void generate() }} />
          </div>
        )}
        <DialogFooter>
          {kit ? (
            <Button size="lg" onClick={() => onOpenChange(false)} disabled={!acknowledged}>完成</Button>
          ) : (
            <>
              <Button size="lg" variant="outline" onClick={() => onOpenChange(false)} disabled={busy}>取消</Button>
              <Button size="lg" onClick={generate} disabled={!canGenerate}>{busy ? '產生中…' : '產生新信封'}</Button>
            </>
          )}
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}
