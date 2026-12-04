import { lazy, Suspense, useEffect, useState } from 'react'
import { toast } from 'sonner'
import { Button } from '@/components/ui/button'
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog'
import { Input } from '@/components/ui/input'
import { Textarea } from '@/components/ui/textarea'
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from '@/components/ui/select'
import { Field, FieldGrid, FormField } from '@/components/shared/Detail'
import { CopyButton, Mono } from '@/components/shared/CopyButton'
import { PasswordField } from '@/components/shared/PasswordField'
import { fmtDateTime } from '@/lib/format'
import { bindingChallenge, bindingNonce, LOCK_ADDRESS_RE, LOCK_NOTE_MAX, LOCK_SIGNATURE_RE, MAX_THRESHOLD, NO_SIGN_LOCK } from '@/lib/sign-lock'
import { addSignLockKey, PasswordError, removeSignLockKey, updateSignLock, useStore } from '@/api'
import type { AdminSession, Institution, SignLockKey } from '@/mock/types'

const SignLockDemo = import.meta.env.MODE === 'prod' ? null : lazy(() => import('@/components/demo/SignLockDemo'))

interface Base {
  open: boolean
  onOpenChange: (open: boolean) => void
  session: AdminSession
  institution: Institution
}

function errorText(e: unknown, fallback: string): string {
  return e instanceof PasswordError ? e.message : fallback
}

function useActiveAddress(institutionId: string) {
  const store = useStore()
  return store.addresses.find((a) => a.institutionId === institutionId && a.status === 'active')
}

export function SignLockSettingsDialog({ open, onOpenChange, session, institution }: Base) {
  const address = useActiveAddress(institution.id)
  const lock = address?.signLock ?? NO_SIGN_LOCK
  const [required, setRequired] = useState(false)
  const [threshold, setThreshold] = useState(1)
  const [password, setPassword] = useState('')
  const [error, setError] = useState('')
  const [busy, setBusy] = useState(false)
  useEffect(() => { if (open) { setRequired(lock.required); setThreshold(lock.threshold); setPassword(''); setError(''); setBusy(false) } }, [open]) // eslint-disable-line react-hooks/exhaustive-deps

  const count = lock.keys.length
  const max = Math.min(Math.max(count, 1), MAX_THRESHOLD)
  const unchanged = required === lock.required && threshold === lock.threshold
  const notEnough = required && count < threshold

  async function save() {
    setBusy(true)
    setError('')
    try {
      await updateSignLock(session, institution.id, { required, threshold }, password)
      toast.success(required ? `已設定簽核鎖：至少 ${threshold} 個簽核鎖簽名` : '已關閉簽核鎖')
      onOpenChange(false)
    } catch (e) {
      setError(errorText(e, '儲存失敗，請稍後再試。'))
    } finally {
      setBusy(false)
      setPassword('')
    }
  }

  return (
    <Dialog open={open} onOpenChange={(o) => { if (!busy) onOpenChange(o) }}>
      <DialogContent className="sm:max-w-lg">
        <DialogHeader>
          <DialogTitle>簽核鎖設定</DialogTitle>
          <DialogDescription className="sr-only">設定是否要求簽核鎖與門檻</DialogDescription>
        </DialogHeader>
        <div className="flex flex-col gap-4">
          <label
            data-checked={required}
            className="flex cursor-pointer items-start gap-3 rounded-lg border px-3.5 py-2.5 text-[13px] leading-relaxed transition-colors hover:bg-[var(--surface-muted)] data-[checked=true]:border-[var(--success-text)] data-[checked=true]:bg-[var(--success-bg)]"
          >
            <input type="checkbox" className="mt-0.5 size-5 shrink-0 accent-[var(--brand-accent)]" checked={required} onChange={(e) => setRequired(e.target.checked)} />
            <span><span className="font-medium">要求簽核鎖</span>：<span className="text-[color:var(--text-secondary)]">這個簽名地址的每一筆簽名請求，須附足夠的已登記簽核鎖簽名才予簽署，不足者一律拒簽。</span></span>
          </label>
          <FormField label="門檻" hint={`至少要有幾個不同的已登記簽核鎖簽名，最多 ${MAX_THRESHOLD} 個；目前已登記 ${count} 個。`} error={notEnough ? `已登記的簽核鎖位址（${count} 個）未達門檻，請先新增位址` : undefined}>
            <Select value={String(threshold)} onValueChange={(v) => setThreshold(Number(v))}>
              <SelectTrigger className="h-10 w-40 rounded-md data-[size=default]:h-10"><SelectValue /></SelectTrigger>
              <SelectContent>
                {Array.from({ length: max }, (_, i) => i + 1).map((n) => <SelectItem key={n} value={String(n)}>{n} 個</SelectItem>)}
              </SelectContent>
            </Select>
          </FormField>
          <p className="text-xs leading-relaxed text-[color:var(--text-muted)]">簽核鎖設定僅能於本後台由管理員變更，客戶 API 與簽核系統均無法修改；每次變更皆寫入操作紀錄，並通知客戶技術聯絡人。</p>
          <PasswordField value={password} onChange={setPassword} error={error || undefined} onEnter={() => { if (!busy && !unchanged && !notEnough) void save() }} />
        </div>
        <DialogFooter>
          <Button size="lg" variant="outline" onClick={() => onOpenChange(false)} disabled={busy}>取消</Button>
          <Button size="lg" onClick={save} disabled={busy || !password || unchanged || notEnough}>{busy ? '處理中…' : '儲存'}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}

export function AddSignLockKeyDialog({ open, onOpenChange, session, institution }: Base) {
  const address = useActiveAddress(institution.id)
  const [lockAddress, setLockAddress] = useState('')
  const [note, setNote] = useState('')
  const [challenge, setChallenge] = useState('')
  const [signature, setSignature] = useState('')
  const [password, setPassword] = useState('')
  const [error, setError] = useState('')
  const [busy, setBusy] = useState(false)
  useEffect(() => { if (open) { setLockAddress(''); setNote(''); setChallenge(''); setSignature(''); setPassword(''); setError(''); setBusy(false) } }, [open])

  const validAddress = LOCK_ADDRESS_RE.test(lockAddress.trim())
  const validSignature = LOCK_SIGNATURE_RE.test(signature.trim())
  const noteTooLong = note.trim().length > LOCK_NOTE_MAX

  // 位址填好就產生綁定文字；位址改了就重產（舊的簽名作廢）
  useEffect(() => {
    if (!open || !address || !validAddress) { setChallenge(''); return }
    setChallenge(bindingChallenge({ customerCode: institution.code, address: address.address, lockAddress: lockAddress.trim(), nonce: bindingNonce() }))
    setSignature('')
  }, [open, address?.address, lockAddress, validAddress, institution.code]) // eslint-disable-line react-hooks/exhaustive-deps

  async function save() {
    setBusy(true)
    setError('')
    try {
      await addSignLockKey(session, institution.id, { lockAddress: lockAddress.trim(), note: note.trim() || undefined, challenge, signature: signature.trim() }, password)
      toast.success('已新增簽核鎖位址')
      onOpenChange(false)
    } catch (e) {
      setError(errorText(e, '新增失敗，請稍後再試。'))
    } finally {
      setBusy(false)
      setPassword('')
    }
  }

  return (
    <Dialog open={open} onOpenChange={(o) => { if (!busy) onOpenChange(o) }}>
      <DialogContent className="max-h-[calc(100dvh-3rem)] overflow-y-auto sm:max-w-xl">
        <DialogHeader>
          <DialogTitle>新增簽核鎖位址</DialogTitle>
          <DialogDescription className="sr-only">登記簽核鎖的公開位址並驗證持有</DialogDescription>
        </DialogHeader>
        <div className="flex min-w-0 flex-col gap-4">
          <p className="text-[13px] leading-relaxed text-[color:var(--text-secondary)]">簽核鎖由簽核人員自行保管私鑰，本服務僅登記其公開位址。新增時須由持有人以該簽核鎖簽署下方的綁定文字，以確認位址正確且確實有人持有。</p>
          <div className="grid grid-cols-1 gap-3 sm:grid-cols-[minmax(0,1fr)_10rem] [&>*]:min-w-0">
            <FormField label="簽核鎖位址" required error={lockAddress.trim() && !validAddress ? '需為 0x 加 40 碼十六進位' : undefined}>
              <Input value={lockAddress} onChange={(e) => setLockAddress(e.target.value)} className="font-mono text-[13px] md:text-[13px]" placeholder="0x…" />
            </FormField>
            <FormField label="備註" error={noteTooLong ? `最多 ${LOCK_NOTE_MAX} 字` : undefined}>
              <Input value={note} onChange={(e) => setNote(e.target.value)} placeholder="例如：覆核" />
            </FormField>
          </div>
          {SignLockDemo && (
            <Suspense fallback={null}>
              <SignLockDemo lockAddress={lockAddress.trim()} challenge={challenge} onAddress={setLockAddress} onSignature={setSignature} />
            </Suspense>
          )}
          {challenge && (
            <div className="flex flex-col gap-1.5">
              <div className="flex items-center justify-between">
                <span className="text-[13px] font-medium">綁定文字</span>
                <CopyButton value={challenge} />
              </div>
              <pre className="max-w-full overflow-x-auto rounded-md border bg-[var(--surface-muted)] px-3 py-2.5 font-mono text-[12px] leading-relaxed whitespace-pre-wrap break-all">{challenge}</pre>
              <span className="text-xs text-[color:var(--text-muted)]">請持有人以簽核鎖錢包簽署此段文字（personal_sign），並將簽名貼於下方。</span>
            </div>
          )}
          <FormField label="持有人的簽名" required error={signature.trim() && !validSignature ? '需為 0x 開頭的 65 bytes 十六進位簽章' : undefined}>
            <Textarea value={signature} onChange={(e) => setSignature(e.target.value)} rows={2} className="font-mono text-[12px] break-all md:text-[12px]" placeholder="0x…" disabled={!challenge} />
          </FormField>
          <PasswordField value={password} onChange={setPassword} error={error || undefined} onEnter={() => { if (!busy && validAddress && validSignature && !noteTooLong) void save() }} />
        </div>
        <DialogFooter>
          <Button size="lg" variant="outline" onClick={() => onOpenChange(false)} disabled={busy}>取消</Button>
          <Button size="lg" onClick={save} disabled={busy || !password || !validAddress || !validSignature || noteTooLong}>{busy ? '處理中…' : '新增'}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}

export function RemoveSignLockKeyDialog({ open, onOpenChange, session, institution, lockKey }: Base & { lockKey: SignLockKey | null }) {
  const address = useActiveAddress(institution.id)
  const lock = address?.signLock ?? NO_SIGN_LOCK
  const [password, setPassword] = useState('')
  const [error, setError] = useState('')
  const [busy, setBusy] = useState(false)
  useEffect(() => { if (open) { setPassword(''); setError(''); setBusy(false) } }, [open])
  const blocked = lock.required && lock.keys.length - 1 < lock.threshold

  async function run() {
    if (!lockKey) return
    setBusy(true)
    setError('')
    try {
      await removeSignLockKey(session, institution.id, lockKey.id, password)
      toast.success('已移除簽核鎖位址')
      onOpenChange(false)
    } catch (e) {
      setError(errorText(e, '移除失敗，請稍後再試。'))
    } finally {
      setBusy(false)
      setPassword('')
    }
  }

  return (
    <Dialog open={open} onOpenChange={(o) => { if (!busy) onOpenChange(o) }}>
      <DialogContent className="sm:max-w-lg">
        <DialogHeader>
          <DialogTitle>移除簽核鎖位址</DialogTitle>
          <DialogDescription className="sr-only">移除一個已登記的簽核鎖位址</DialogDescription>
        </DialogHeader>
        {lockKey && (
          <div className="flex flex-col gap-4">
            <FieldGrid cols={2}>
              <Field label="簽核鎖位址" span><Mono value={lockKey.lockAddress} /></Field>
              <Field label="備註">{lockKey.note || '—'}</Field>
              <Field label="登記時間">{fmtDateTime(lockKey.boundAt)}</Field>
            </FieldGrid>
            <p className="text-[13px] leading-relaxed text-[color:var(--text-secondary)]">移除後，此簽核鎖的簽名不再計入門檻；已完成的簽名紀錄不受影響。</p>
            {blocked && <p className="text-[13px] text-[color:var(--danger-text)]">此簽名地址要求 {lock.threshold} 個簽核鎖，移除後僅剩 {lock.keys.length - 1} 個。請先調低門檻或關閉簽核鎖。</p>}
            <PasswordField value={password} onChange={setPassword} error={error || undefined} onEnter={() => { if (!busy && !blocked) void run() }} />
          </div>
        )}
        <DialogFooter>
          <Button size="lg" variant="outline" onClick={() => onOpenChange(false)} disabled={busy}>取消</Button>
          <Button size="lg" variant="danger" onClick={run} disabled={busy || !password || blocked}>{busy ? '處理中…' : '移除'}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}
