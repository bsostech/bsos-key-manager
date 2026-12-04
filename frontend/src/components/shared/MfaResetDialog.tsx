import { useEffect, useState } from 'react'
import QRCode from 'qrcode'
import { toast } from 'sonner'
import { Button } from '@/components/ui/button'
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog'
import { FormField } from '@/components/shared/Detail'
import { OTP_LENGTH, OtpInput } from '@/components/shared/OtpInput'
import { PasswordField } from '@/components/shared/PasswordField'
import { RescueKitReveal } from '@/components/shared/RescueKitReveal'
import { SecondFactorField, secondFactorReady } from '@/components/shared/SecondFactorField'
import { finishMfaReset, PasswordError, startMfaReset, type RescueKit, type SecondFactor } from '@/api'
import type { AdminSession } from '@/mock/types'

export function MfaResetDialog({ open, onOpenChange, session }: { open: boolean; onOpenChange: (o: boolean) => void; session: AdminSession }) {
  const [password, setPassword] = useState('')
  const [factor, setFactor] = useState<SecondFactor>('totp')
  const [currentCode, setCurrentCode] = useState('')
  const [enroll, setEnroll] = useState<{ secret: string; qr: string; via: string } | null>(null)
  const [code, setCode] = useState('')
  const [kit, setKit] = useState<RescueKit | null>(null)
  const [acknowledged, setAcknowledged] = useState(false)
  const [error, setError] = useState<{ message: string; on: 'password' | 'factor' } | null>(null)
  const [busy, setBusy] = useState(false)
  useEffect(() => {
    if (open) { setPassword(''); setFactor('totp'); setCurrentCode(''); setEnroll(null); setCode(''); setKit(null); setAcknowledged(false); setError(null); setBusy(false) }
  }, [open])

  // 要求彈窗開著：按取消後內容還會淡出一下，這時自動送出的計時仍可能到點。
  const canStart = open && Boolean(password) && secondFactorReady(factor, currentCode) && !busy
  const passwordError = error?.on === 'password' ? error.message : undefined
  const factorError = error?.on === 'factor' ? error.message : undefined

  async function start() {
    if (!canStart) return
    setBusy(true)
    setError(null)
    try {
      const r = await startMfaReset(session, password, currentCode, factor)
      setEnroll({ secret: r.secret, qr: await QRCode.toDataURL(r.otpauth, { margin: 1, width: 180 }), via: r.via })
      setPassword('')
    } catch (e) {
      const passwordWrong = e instanceof PasswordError && e.passwordWrong
      setError({ message: e instanceof PasswordError ? e.message : '無法開始重新綁定，請稍後再試', on: passwordWrong ? 'password' : 'factor' })
      // 錯在密碼才標在密碼欄並清掉密碼；其餘（驗證碼、鎖定、連線）標在第二道驗證欄、留著密碼，只重輸驗證碼。
      if (passwordWrong) setPassword('')
    } finally {
      setBusy(false)
      setCurrentCode('')
    }
  }

  async function finish() {
    if (!open || !enroll || busy || code.length !== OTP_LENGTH) return
    setBusy(true)
    setError(null)
    try {
      setKit(await finishMfaReset(session, enroll.secret, code, enroll.via))
      toast.success('已重新綁定驗證器')
    } catch (e) {
      setError({ message: e instanceof PasswordError ? e.message : '綁定失敗，請稍後再試', on: 'factor' })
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
          <DialogTitle>重新綁定驗證器</DialogTitle>
          <DialogDescription className="sr-only">更換驗證器 App 或手機</DialogDescription>
        </DialogHeader>
        {kit ? (
          <div className="flex flex-col gap-4">
            <p className="text-[13px] leading-relaxed text-[color:var(--text-secondary)]">新的驗證器已綁定。備援碼對應驗證器，所以救援信封已一併換新，舊的兩封全部作廢；請重新列印、密封，交回兩位保管人。</p>
            <RescueKitReveal kit={kit} acknowledged={acknowledged} onAcknowledgedChange={setAcknowledged} />
          </div>
        ) : enroll ? (
          <div className="flex flex-col gap-4">
            <p className="text-[13px] leading-relaxed text-[color:var(--text-secondary)]">用新的驗證器 App 掃描，輸入 App 顯示的 6 位數確認後，舊的綁定即失效。</p>
            <div className="flex items-center gap-4">
              <img src={enroll.qr} alt="驗證器 QR Code" width={150} height={150} className="rounded-md border bg-white" />
              <div className="min-w-0 text-xs text-[color:var(--text-secondary)]">
                <div>無法掃描時手動輸入：</div>
                <code className="mt-1 block font-mono text-[12px] break-all text-foreground">{enroll.secret.match(/.{1,4}/g)?.join(' ')}</code>
              </div>
            </div>
            <FormField label="新驗證器的驗證碼" required error={error?.message}>
              <OtpInput value={code} onChange={setCode} onSubmit={() => void finish()} busy={busy} refocusOnError={error?.message} autoFocus autoComplete="off" />
            </FormField>
          </div>
        ) : (
          <div className="flex flex-col gap-4">
            <p className="text-[13px] leading-relaxed text-[color:var(--text-secondary)]">換手機或驗證器 App 遺失時使用。為了確認是本人，除了密碼還要輸入目前驗證器的 6 位數；舊手機不在手上就改用備援碼信封裡的備援碼。通過後會產生新的 QR Code，完成後救援信封也會換新。</p>
            <PasswordField value={password} onChange={setPassword} error={passwordError} onEnter={() => { if (canStart) void start() }} />
            <SecondFactorField factor={factor} onFactorChange={setFactor} code={currentCode} onCodeChange={setCurrentCode} error={factorError} busy={busy} onEnter={() => { if (canStart) void start() }} />
          </div>
        )}
        <DialogFooter>
          {kit ? (
            <Button size="lg" onClick={() => onOpenChange(false)} disabled={!acknowledged}>完成</Button>
          ) : (
            <>
              <Button size="lg" variant="outline" onClick={() => onOpenChange(false)} disabled={busy}>取消</Button>
              {enroll
                ? <Button size="lg" onClick={finish} disabled={busy || code.length !== OTP_LENGTH}>{busy ? '確認中…' : '完成綁定'}</Button>
                : <Button size="lg" onClick={start} disabled={!canStart}>{busy ? '處理中…' : '下一步'}</Button>}
            </>
          )}
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}
