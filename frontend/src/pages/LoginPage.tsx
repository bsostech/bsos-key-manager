import { useEffect, useState, type FormEvent } from 'react'
import QRCode from 'qrcode'
import { Button } from '@/components/ui/button'
import { Input } from '@/components/ui/input'
import { AppFooter } from '@/components/shared/AppFooter'
import { LoginHeader } from '@brand/LoginHeader'
import { FormField } from '@/components/shared/Detail'
import { OTP_LENGTH, OtpInput } from '@/components/shared/OtpInput'
import { RescueKitReveal } from '@/components/shared/RescueKitReveal'
import { BACKUP_CODE_LENGTH, keepCode, plainCode } from '@/components/shared/SecondFactorField'
import { fmtDateTime } from '@/lib/format'
import { cn } from '@/lib/utils'
import { API_MODE, completeLogin, finishPasswordReset, lockedUntil, login, LOCK_POLICY, PASSWORD_RULES, PasswordError, passwordProblems, startPasswordReset, type RescueKit, type SecondFactor } from '@/api'
import type { AdminSession } from '@/mock/types'

type Step =
  | { kind: 'credentials' }
  | { kind: 'reset' }
  | { kind: 'verify'; passwordReset: boolean }
  | { kind: 'enroll'; secret: string; qr: string }
  | { kind: 'new-password' }
  /** 首次綁定驗證器後：先把救援信封交代清楚再進後台 */
  | { kind: 'kit'; session: AdminSession; kit: RescueKit }

const CARD = 'flex flex-col gap-4 rounded-2xl border border-[var(--border-hairline)] bg-card p-6 shadow-card'
const LINK = 'self-center text-xs text-[color:var(--text-secondary)] underline-offset-4 transition-colors hover:text-foreground hover:underline'

/** 密碼重設碼 RST-XXXXX-XXXXX-XXXXX-XXXXX（去掉連字號後 23 碼）。 */
const RESET_CODE_LENGTH = 23

export function LoginPage({ onLogin }: { onLogin: (s: AdminSession) => void | Promise<void> }) {
  const [username, setUsername] = useState('')
  const [password, setPassword] = useState('')
  const [resetCode, setResetCode] = useState('')
  const [factor, setFactor] = useState<SecondFactor>('totp')
  const [code, setCode] = useState('')
  const [newPassword, setNewPassword] = useState('')
  const [confirm, setConfirm] = useState('')
  const [acknowledged, setAcknowledged] = useState(false)
  const [step, setStep] = useState<Step>({ kind: 'credentials' })
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')
  const [locked, setLocked] = useState<string | null>(() => lockedUntil())
  const [, tick] = useState(0)

  // 鎖定倒數：每 10 秒重算一次，時間到自動解除。
  useEffect(() => {
    if (!locked) return
    const t = window.setInterval(() => { if (!lockedUntil()) setLocked(null); else tick((n) => n + 1) }, 10_000)
    return () => window.clearInterval(t)
  }, [locked])

  function go(next: Step) {
    setStep(next)
    setError('')
    setCode('')
    setFactor('totp')
    if (next.kind === 'credentials') { setNewPassword(''); setConfirm('') }
  }

  async function submitCredentials(e: FormEvent) {
    e.preventDefault()
    if (busy) return
    setBusy(true)
    setError('')
    const r = await login(username.trim(), password)
    setBusy(false)
    if (!r.ok) {
      if (r.reason === 'locked') { setLocked(r.lockedUntil); setPassword('') } else setError(r.message ?? '帳號或密碼錯誤，請再試一次。')
      return
    }
    setPassword('')
    if (r.next === 'verify') go({ kind: 'verify', passwordReset: false })
    else go({ kind: 'enroll', secret: r.secret, qr: await QRCode.toDataURL(r.otpauth, { margin: 1, width: 180 }) })
  }

  async function submitReset(e: FormEvent) {
    e.preventDefault()
    if (busy) return
    setBusy(true)
    setError('')
    const r = await startPasswordReset(username.trim(), resetCode)
    setBusy(false)
    if (!r.ok) {
      if (r.reason === 'locked') { setLocked(r.lockedUntil); setResetCode('') } else setError(r.message ?? '密碼重設碼不正確，請核對密碼重設碼信封的內容。')
      return
    }
    setResetCode('')
    // prod：後端要新密碼與驗證碼一起送，先設新密碼，最後一步才輸入驗證碼；mock 維持原本的順序
    go(API_MODE === 'prod' ? { kind: 'new-password' } : { kind: 'verify', passwordReset: true })
  }

  async function submitCode() {
    if (busy || !codeReady) return
    setBusy(true)
    setError('')
    const usingBackup = step.kind !== 'enroll' && factor === 'backup-code'
    const needsPassword = step.kind === 'enroll' || (step.kind === 'verify' && step.passwordReset && API_MODE === 'prod')
    try {
      const r = await completeLogin(code, usingBackup ? 'backup-code' : 'totp', needsPassword ? newPassword : undefined)
      if ('session' in r) {
        if (r.rescueKit) go({ kind: 'kit', session: r.session, kit: r.rescueKit })
        // 等進後台前的資料載完才放開輸入框：這段時間若能再打一次 6 位數，會自動送出第二次驗證，後端會把剛登入的人登出。
        else await onLogin(r.session)
        return
      }
      if (r.ok) { go({ kind: 'new-password' }); return }
      if (r.reason === 'locked') { setLocked(r.lockedUntil); go({ kind: 'credentials' }); return }
      setError(r.message ?? (usingBackup ? '備援碼不正確或已用過，請換一組再試。' : '驗證碼錯誤，請看驗證器最新的 6 位數再試一次。'))
    } catch {
      setError('無法驗證，請稍後再試')
    } finally {
      setBusy(false)
      setCode('')
    }
  }

  async function submitNewPassword(e: FormEvent) {
    e.preventDefault()
    if (busy || !canSetPassword) return
    if (API_MODE === 'prod') { go({ kind: 'verify', passwordReset: true }); return }
    setBusy(true)
    setError('')
    try {
      onLogin(await finishPasswordReset(newPassword))
    } catch (err) {
      setError(err instanceof PasswordError ? err.message : '設定失敗，請稍後再試')
      setBusy(false)
    }
  }

  const remainingMinutes = locked ? Math.max(1, Math.ceil((new Date(locked).getTime() - Date.now()) / 60_000)) : 0
  const problems = newPassword ? passwordProblems(newPassword, '') : []
  const mismatch = confirm.length > 0 && confirm !== newPassword
  const canSetPassword = Boolean(newPassword && confirm && problems.length === 0 && !mismatch && !busy)
  const backupMode = step.kind === 'verify' && factor === 'backup-code'
  // 真後端：首次綁定驗證器的同時要設定自己的新密碼，初始密碼就此作廢（mock 沒有初始密碼這個概念）
  const enrollNeedsPassword = API_MODE === 'prod' && step.kind === 'enroll'
  const codeReady = (backupMode ? plainCode(code).length === BACKUP_CODE_LENGTH : code.length === OTP_LENGTH)
    && (!enrollNeedsPassword || Boolean(newPassword && confirm && problems.length === 0 && !mismatch))

  return (
    <div className="flex min-h-dvh flex-col bg-[var(--bg-page)] px-6 pt-6 pb-5">
      <div className="grid flex-1 place-items-center">
        <div className={cn('flex w-full flex-col gap-5', step.kind === 'kit' ? 'max-w-lg' : 'max-w-sm')}>
          <LoginHeader />

          {locked ? (
            <div className="flex flex-col gap-3 rounded-2xl border border-[var(--border-hairline)] bg-card p-6 text-[13px] leading-relaxed shadow-card">
              <div className="font-medium text-[color:var(--danger-text)]">登入已暫時鎖定</div>
              <p className="text-[color:var(--text-secondary)]">{LOCK_POLICY.windowMinutes} 分鐘內連續失敗 {LOCK_POLICY.maxFailures} 次。請於 {fmtDateTime(locked)}（約 {remainingMinutes} 分鐘後）再試，時間到會自動解除。</p>
            </div>
          ) : step.kind === 'credentials' ? (
            <form key="credentials" onSubmit={submitCredentials} className={CARD}>
              <FormField label="帳號" required>
                <Input value={username} onChange={(e) => setUsername(e.target.value)} autoComplete="username" />
              </FormField>
              <FormField label="密碼" required error={error || undefined}>
                <Input type="password" value={password} onChange={(e) => setPassword(e.target.value)} autoComplete="current-password" />
              </FormField>
              <Button size="lg" type="submit" disabled={busy || !username || !password} className="mt-1">
                {busy ? '驗證中…' : '下一步'}
              </Button>
              <button type="button" className={LINK} onClick={() => go({ kind: 'reset' })}>忘記密碼？使用救援信封</button>
            </form>
          ) : step.kind === 'reset' ? (
            <form key="reset" onSubmit={submitReset} className={CARD}>
              <div>
                <div className="text-[15px] font-semibold">忘記密碼</div>
                <p className="mt-1 text-[13px] leading-relaxed text-[color:var(--text-secondary)]">請拆開密碼重設碼信封，輸入密碼重設碼，再通過驗證器（或備援碼），就能直接設定新密碼，不會寄信。</p>
                <p className="mt-1 text-xs leading-relaxed text-[color:var(--text-muted)]">兩封信封都遺失時，請聯絡營運單位依營運程序處理。</p>
              </div>
              <FormField label="帳號" required>
                <Input value={username} onChange={(e) => setUsername(e.target.value)} autoComplete="username" />
              </FormField>
              <FormField label="密碼重設碼" required error={error || undefined}>
                <Input value={resetCode} onChange={(e) => setResetCode(keepCode(e.target.value, 27))} placeholder="RST-XXXXX-XXXXX-XXXXX-XXXXX" className="font-mono" autoComplete="off" autoFocus />
              </FormField>
              <div className="flex gap-2">
                <Button size="lg" type="button" variant="outline" onClick={() => go({ kind: 'credentials' })} disabled={busy}>返回</Button>
                <Button size="lg" type="submit" disabled={busy || !username || plainCode(resetCode).length !== RESET_CODE_LENGTH} className="flex-1">
                  {busy ? '驗證中…' : '下一步'}
                </Button>
              </div>
            </form>
          ) : step.kind === 'new-password' ? (
            <form key="new-password" onSubmit={submitNewPassword} className={CARD}>
              <div>
                <div className="text-[15px] font-semibold">設定新密碼</div>
                <p className="mt-1 text-[13px] leading-relaxed text-[color:var(--text-secondary)]">
                  {API_MODE === 'prod' ? '請先設定新密碼。下一步輸入驗證碼，通過就直接登入，密碼重設碼同時作廢。' : '驗證通過。設定完成會直接登入，密碼重設碼同時作廢。'}
                </p>
              </div>
              <FormField label="新密碼" required error={error || undefined}>
                <Input type="password" value={newPassword} onChange={(e) => setNewPassword(e.target.value)} autoComplete="new-password" autoFocus />
              </FormField>
              <ul className="-mt-2 flex flex-col gap-0.5 text-xs">
                {PASSWORD_RULES.map((r) => {
                  const ok = newPassword.length > 0 && !problems.includes(r)
                  return <li key={r} className={ok ? 'text-[color:var(--success-text)]' : 'text-[color:var(--text-muted)]'}>{ok ? '✓' : '•'} {r}</li>
                })}
              </ul>
              <FormField label="再輸入一次新密碼" required error={mismatch ? '兩次輸入的新密碼不一致' : undefined}>
                <Input type="password" value={confirm} onChange={(e) => setConfirm(e.target.value)} autoComplete="new-password" />
              </FormField>
              <div className="flex gap-2">
                <Button size="lg" type="button" variant="outline" onClick={() => go({ kind: 'credentials' })} disabled={busy}>取消</Button>
                <Button size="lg" type="submit" disabled={!canSetPassword} className="flex-1">
                  {busy ? '設定中…' : API_MODE === 'prod' ? '下一步' : '設定新密碼並登入'}
                </Button>
              </div>
            </form>
          ) : step.kind === 'kit' ? (
            <div key="kit" className={CARD}>
              <div>
                <div className="text-[15px] font-semibold">救援信封</div>
                <p className="mt-1 text-[13px] leading-relaxed text-[color:var(--text-secondary)]">驗證器已綁定。這是你的救援信封：驗證器遺失或忘記密碼時，靠它自救。</p>
              </div>
              <RescueKitReveal kit={step.kit} acknowledged={acknowledged} onAcknowledgedChange={setAcknowledged} />
              <Button size="lg" onClick={() => onLogin(step.session)} disabled={!acknowledged}>進入後台</Button>
            </div>
          ) : (
            // 每個步驟各自掛載，切換時欄位重新建立、autoFocus 才會生效。
            <form key={step.kind} onSubmit={(e) => { e.preventDefault(); void submitCode() }} className={CARD}>
              {step.kind === 'enroll' ? (
                <>
                  <div>
                    <div className="text-[15px] font-semibold">綁定驗證器</div>
                    <p className="mt-1 text-[13px] leading-relaxed text-[color:var(--text-secondary)]">首次登入請用驗證器 App（Google Authenticator、Microsoft Authenticator 等）掃描 QR Code，再輸入 App 顯示的 6 位數完成綁定。之後每次登入都需要驗證碼。</p>
                  </div>
                  <div className="flex items-center gap-4">
                    <img src={step.qr} alt="驗證器 QR Code" width={150} height={150} className="rounded-md border bg-white" />
                    <div className="min-w-0 text-xs text-[color:var(--text-secondary)]">
                      <div>無法掃描時手動輸入：</div>
                      <code className="mt-1 block font-mono text-[12px] break-all text-foreground">{step.secret.match(/.{1,4}/g)?.join(' ')}</code>
                    </div>
                  </div>
                  {enrollNeedsPassword && (
                    <>
                      <p className="text-[13px] leading-relaxed text-[color:var(--text-secondary)]">同時設定你自己的新密碼，剛才輸入的初始密碼會作廢。</p>
                      <FormField label="新密碼" required>
                        <Input type="password" value={newPassword} onChange={(e) => setNewPassword(e.target.value)} autoComplete="new-password" />
                      </FormField>
                      <ul className="-mt-2 flex flex-col gap-0.5 text-xs">
                        {PASSWORD_RULES.map((r) => {
                          const ok = newPassword.length > 0 && !problems.includes(r)
                          return <li key={r} className={ok ? 'text-[color:var(--success-text)]' : 'text-[color:var(--text-muted)]'}>{ok ? '✓' : '•'} {r}</li>
                        })}
                      </ul>
                      <FormField label="再輸入一次新密碼" required error={mismatch ? '兩次輸入的新密碼不一致' : undefined}>
                        <Input type="password" value={confirm} onChange={(e) => setConfirm(e.target.value)} autoComplete="new-password" />
                      </FormField>
                    </>
                  )}
                </>
              ) : (
                <div>
                  <div className="text-[15px] font-semibold">{step.passwordReset ? '第二道驗證' : '輸入驗證碼'}</div>
                  <p className="mt-1 text-[13px] leading-relaxed text-[color:var(--text-secondary)]">
                    {backupMode ? '請拆開備援碼信封，輸入一組尚未使用的備援碼；用過的那一組就作廢。' : '請輸入驗證器 App 目前顯示的 6 位數。'}
                  </p>
                </div>
              )}
              <FormField label={backupMode ? '備援碼' : '驗證碼'} required error={error || undefined}>
                {backupMode
                  ? <Input value={code} onChange={(e) => setCode(keepCode(e.target.value, 9))} placeholder="XXXX-XXXX" className="font-mono tracking-wide" autoComplete="off" autoFocus />
                  : <OtpInput value={code} onChange={setCode} onSubmit={() => void submitCode()} busy={busy} refocusOnError={error} autoFocus />}
              </FormField>
              <div className="flex gap-2">
                <Button size="lg" type="button" variant="outline" onClick={() => go({ kind: 'credentials' })} disabled={busy}>返回</Button>
                <Button size="lg" type="submit" disabled={busy || !codeReady} className="flex-1">
                  {busy ? '驗證中…' : step.kind === 'enroll' ? '完成綁定並登入' : step.passwordReset ? (API_MODE === 'prod' ? '設定新密碼並登入' : '下一步') : '登入'}
                </Button>
              </div>
              {step.kind === 'verify' && (
                <button type="button" className={LINK} onClick={() => { setFactor(backupMode ? 'totp' : 'backup-code'); setCode(''); setError('') }}>
                  {backupMode ? '改回輸入驗證器 6 位數' : '驗證器無法使用？改用備援碼'}
                </button>
              )}
            </form>
          )}
        </div>
      </div>
      <AppFooter />
    </div>
  )
}
