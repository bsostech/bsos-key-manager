import { lazy, Suspense, useEffect, useState } from 'react'
import { toast } from 'sonner'
import { Button } from '@/components/ui/button'
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog'
import { Input } from '@/components/ui/input'
import { Textarea } from '@/components/ui/textarea'
import { Field, FieldGrid, FormField } from '@/components/shared/Detail'
import { CopyButton, Mono } from '@/components/shared/CopyButton'
import { PasswordField } from '@/components/shared/PasswordField'
import { fmtDateTime } from '@/lib/format'
import { bindingChallenge, bindingNonce, LOCK_ADDRESS_RE, LOCK_NOTE_MAX, LOCK_SIGNATURE_RE, MAX_LOCK_KEYS, NO_SIGN_LOCK, shortAddress } from '@/lib/sign-lock'
import { addSignLockKey, changeCooldownLabel, PasswordError, removeSignLockKey, updateSignLock, useStore } from '@/api'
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
  const [password, setPassword] = useState('')
  const [error, setError] = useState('')
  const [busy, setBusy] = useState(false)
  useEffect(() => { if (open) { setRequired(lock.required); setPassword(''); setError(''); setBusy(false) } }, [open]) // eslint-disable-line react-hooks/exhaustive-deps

  const count = lock.keys.length
  const unchanged = required === lock.required
  const noKeys = required && count === 0

  async function save() {
    setBusy(true)
    setError('')
    try {
      await updateSignLock(session, institution.id, { required }, password)
      toast.success(required ? `已開啟簽核鎖：每一筆簽名須有登記的 ${count} 個簽核鎖簽名` : '已登記關閉，冷卻期過後生效；客戶提早同意就立即生效')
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
          <DialogDescription className="sr-only">設定是否要求簽核鎖</DialogDescription>
        </DialogHeader>
        <div className="flex flex-col gap-4">
          <label
            data-checked={required}
            className="flex cursor-pointer items-start gap-3 rounded-lg border px-3.5 py-2.5 text-[13px] leading-relaxed transition-colors hover:bg-[var(--surface-muted)] data-[checked=true]:border-[var(--success-text)] data-[checked=true]:bg-[var(--success-bg)]"
          >
            <input type="checkbox" className="mt-0.5 size-5 shrink-0 accent-[var(--brand-accent)]" checked={required} onChange={(e) => setRequired(e.target.checked)} />
            <span><span className="font-medium">要求簽核鎖</span>：<span className="text-[color:var(--text-secondary)]">簽名請求須經客戶的簽核人員以簽核鎖批准，本服務方予簽署。</span></span>
          </label>
          {count > 0 ? (
            <div className="flex flex-col gap-1.5">
              <p className="text-[13px] leading-relaxed">
                {required
                  ? <>每筆簽名須有下列 <span className="font-semibold tabular-nums">{count}</span> 個簽核鎖的簽名，缺任一個即拒簽。</>
                  : lock.required
                    ? `關閉先通知客戶，冷卻期（${changeCooldownLabel(institution)}）過後才生效，客戶可以用目前的憑證加上每一個簽核鎖的簽名提早同意。生效後簽名請求不再檢查簽核鎖簽名；下列 ${count} 個簽核鎖位址予以保留，重新開啟即恢復檢查。`
                    : `已登記下列 ${count} 個簽核鎖位址；開啟後，每筆簽名須有每一個簽核鎖的簽名。`}
              </p>
              <ul className="divide-y rounded-md border">
                {lock.keys.map((k) => (
                  <li key={k.id} className="flex items-center justify-between gap-3 px-3 py-1.5 text-[13px]">
                    <Mono value={k.lockAddress} short={shortAddress(k.lockAddress)} />
                    <span className="truncate text-[color:var(--text-secondary)]">{k.note || '—'}</span>
                  </li>
                ))}
              </ul>
            </div>
          ) : (
            <p className={`text-[13px] leading-relaxed ${noKeys ? 'text-[color:var(--danger-text)]' : 'text-[color:var(--text-secondary)]'}`}>尚未登記簽核鎖位址，須先新增位址才能開啟。</p>
          )}
          <p className="text-xs leading-relaxed text-[color:var(--text-muted)]">簽核鎖設定僅能於本後台由管理員變更，客戶 API 與簽核系統均無法修改；每次變更皆寫入操作紀錄，並通知客戶技術聯絡人。</p>
          <PasswordField value={password} onChange={setPassword} error={error || undefined} onEnter={() => { if (!busy && !unchanged && !noKeys) void save() }} />
        </div>
        <DialogFooter>
          <Button size="lg" variant="outline" onClick={() => onOpenChange(false)} disabled={busy}>取消</Button>
          <Button size="lg" onClick={save} disabled={busy || !password || unchanged || noKeys}>{busy ? '處理中…' : '儲存'}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}

export function AddSignLockKeyDialog({ open, onOpenChange, session, institution }: Base) {
  const address = useActiveAddress(institution.id)
  const lock = address?.signLock ?? NO_SIGN_LOCK
  const full = lock.keys.length >= MAX_LOCK_KEYS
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
  const ready = validAddress && validSignature && !noteTooLong && !full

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
          {full ? (
            <p className="text-[13px] leading-relaxed text-[color:var(--danger-text)]">此簽名地址已登記 {MAX_LOCK_KEYS} 個簽核鎖位址，已達上限；如需登記新的簽核鎖，請先移除不再使用的位址。</p>
          ) : lock.required && (
            <p className="rounded-lg border border-[color:var(--warning)]/40 bg-[var(--warning-bg)] px-3.5 py-3 text-[13px] leading-relaxed text-[color:var(--warning-text)]">此簽名地址已開啟簽核鎖。登記後立即成為必簽：客戶的簽核流程須包含這個簽核鎖，否則簽名將遭拒。</p>
          )}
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
          <PasswordField value={password} onChange={setPassword} error={error || undefined} onEnter={() => { if (!busy && ready) void save() }} />
        </div>
        <DialogFooter>
          <Button size="lg" variant="outline" onClick={() => onOpenChange(false)} disabled={busy}>取消</Button>
          <Button size="lg" onClick={save} disabled={busy || !password || !ready}>{busy ? '處理中…' : '新增'}</Button>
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
  // 要求簽核鎖時至少要留一個：全部移除後這個地址的簽名請求會一律被拒；伺服器也會擋，這裡先說明
  const blocked = lock.required && lock.keys.length <= 1

  async function run() {
    if (!lockKey) return
    setBusy(true)
    setError('')
    try {
      await removeSignLockKey(session, institution.id, lockKey.id, password)
      toast.success('已登記移除，冷卻期過後生效；客戶提早同意就立即生效')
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
            {blocked ? (
              <p className="text-[13px] leading-relaxed text-[color:var(--danger-text)]">此簽名地址要求簽核鎖，須至少保留一個簽核鎖位址；如需全部移除，請先關閉簽核鎖。</p>
            ) : (
              <p className="text-[13px] leading-relaxed text-[color:var(--text-secondary)]">移除先通知客戶，冷卻期（{changeCooldownLabel(institution)}）過後才生效，客戶可以提早同意。{lock.required ? '生效後，簽名請求不再需要此簽核鎖的簽名；已完成的簽名紀錄不受影響。' : '生效後，此簽核鎖位址不再登記於這個簽名地址；已完成的簽名紀錄不受影響。'}</p>
            )}
            {!blocked && <PasswordField value={password} onChange={setPassword} error={error || undefined} onEnter={() => { if (!busy) void run() }} />}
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
