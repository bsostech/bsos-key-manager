import { useEffect, useRef, useState } from 'react'
import { toast } from 'sonner'
import { Warning } from '@phosphor-icons/react'
import { Button } from '@/components/ui/button'
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog'
import { Input } from '@/components/ui/input'
import { Textarea } from '@/components/ui/textarea'
import { Field, FormField } from '@/components/shared/Detail'
import { Mono } from '@/components/shared/CopyButton'
import { PasswordField } from '@/components/shared/PasswordField'
import { SecretReveal } from '@/components/shared/SecretReveal'
import { fmtDateTime } from '@/lib/format'
import { cleanProfile, EMPTY_PROFILE, profileProblems, type Profile, type ProfileField } from '@/lib/institution-profile'
import { ipListProblem, parseIpList } from '@/lib/ip-list'
import { useOnOpen } from '@/lib/use-on-open'
import { focusFirstInvalid, useReveal } from '@/lib/use-reveal'
import {
  ACTIVATION_HOURS, cancelPendingChange, changeAddress, changeCooldownLabel, formatFingerprint, PasswordError, regenerateActivationCode,
  replaceClientCert, resumeInstitution, revokeApiKey, suspendInstitution, updateInstitution, updateIpAllowlist,
} from '@/api'
import { useStore } from '@/api'
import type { AdminSession, ApiKey, Institution, PendingChange, SigningAddress } from '@/mock/types'
import { checkCert, ClientCertFields, EMPTY_CERT, type CertDraft, type CertField } from './ClientCertFields'
import { InstitutionProfileFields } from './InstitutionProfileFields'

interface Base {
  open: boolean
  onOpenChange: (open: boolean) => void
  session: AdminSession
  institution: Institution
}

const DONE_NOTE_CLASS = 'rounded-lg bg-[var(--surface-muted)] px-3.5 py-3 text-[13px] leading-relaxed'

function errorText(e: unknown, fallback: string): string {
  return e instanceof PasswordError ? e.message : fallback
}

export function ChangeAddressDialog({ open, onOpenChange, session, institution }: Base) {
  const store = useStore()
  const current = store.addresses.find((a) => a.institutionId === institution.id && a.status === 'active')
  // 是否真的會寄通知，看「郵件通知管理」的設定，不能寫死。
  const mail = store.mailNotifications.find((m) => m.id === 'address-changed')
  const addressMail = !!mail && mail.enabled && (mail.toInstitutionContact || mail.recipients.length > 0)
  const [step, setStep] = useState<0 | 1 | 2>(0)
  const [confirmed, setConfirmed] = useState(false)
  const [reason, setReason] = useState('')
  const [password, setPassword] = useState('')
  const [error, setError] = useState('')
  const [busy, setBusy] = useState(false)
  const [result, setResult] = useState<{ previous: SigningAddress; next: SigningAddress } | null>(null)
  useEffect(() => { if (open) { setStep(0); setConfirmed(false); setReason(''); setPassword(''); setError(''); setBusy(false); setResult(null) } }, [open])

  async function run() {
    setBusy(true)
    setError('')
    try {
      const r = await changeAddress(session, institution.id, reason, password)
      setResult(r)
      setStep(2)
      toast.success('已變更簽名地址')
    } catch (e) {
      setError(errorText(e, 'HSM 暫時無法回應，請稍後再試。'))
    } finally {
      setBusy(false)
      setPassword('')
    }
  }

  return (
    <Dialog open={open} onOpenChange={(o) => { if (!busy) onOpenChange(o) }}>
      <DialogContent className="sm:max-w-lg" showCloseButton={!busy}>
        <DialogHeader>
          <DialogTitle>變更簽名地址</DialogTitle>
          <DialogDescription className="sr-only">重新向 HSM 產生私鑰取代目前地址</DialogDescription>
        </DialogHeader>
        {step === 0 && (
          <div className="flex flex-col gap-4">
            <div className="rounded-lg border border-[color:var(--danger)]/30 bg-[var(--danger-bg)] px-3.5 py-3 text-[13px] leading-relaxed text-[color:var(--danger-text)]">
              <div className="flex items-start gap-2">
                <Warning size={18} weight="fill" className="mt-0.5 shrink-0" />
                <div>
                  變更後，目前地址 <code className="font-mono text-[12px]">{current ? `${current.address.slice(0, 10)}…${current.address.slice(-6)}` : '—'}</code> <b>立即停止簽名，之後無法再用它把鏈上資產搬出去</b>。請先和客戶確認舊地址上的資產已經搬遷完畢、客戶的系統也準備好改用新地址，再執行。
                </div>
              </div>
            </div>
            <label className="flex cursor-pointer items-start gap-2 text-[13px]">
              <input type="checkbox" className="mt-0.5 size-4 accent-[var(--brand-accent)]" checked={confirmed} onChange={(e) => setConfirmed(e.target.checked)} />
              <span>已與客戶確認：舊地址上的資產已搬遷完畢，可以停止舊地址簽名</span>
            </label>
            <FormField label="變更原因" required hint="會寫入操作紀錄。">
              <Textarea value={reason} onChange={(e) => setReason(e.target.value)} rows={3} placeholder="例：客戶更換系統，申請重新產生地址" />
            </FormField>
          </div>
        )}
        {step === 1 && (
          <div className="flex flex-col gap-4">
            <p className="text-[13px] leading-relaxed text-[color:var(--text-secondary)]">確認後才會向 HSM 產生新私鑰並取代目前地址。</p>
            <PasswordField value={password} onChange={setPassword} error={error || undefined} onEnter={() => { if (!busy) void run() }} />
          </div>
        )}
        {step === 2 && result && (
          <div className="flex flex-col gap-3 rounded-lg border bg-[var(--surface-muted)] px-4 py-3">
            <Field label="新的簽名地址"><Mono value={result.next.address} /></Field>
            <Field label="舊地址（已停止簽名）"><Mono value={result.previous.address} /></Field>
            <p className="text-xs text-[color:var(--text-muted)]">{addressMail ? '已依「郵件通知管理」的設定寄出「簽名地址變更」通知；' : '「簽名地址變更」通知未啟用或沒有收件人，未寄出；'}客戶用舊地址請求簽名會被拒絕。</p>
          </div>
        )}
        <DialogFooter>
          {step === 0 && (
            <>
              <Button size="lg" variant="outline" onClick={() => onOpenChange(false)}>取消</Button>
              <Button size="lg" variant="danger" onClick={() => setStep(1)} disabled={!reason.trim() || !confirmed}>下一步</Button>
            </>
          )}
          {step === 1 && (
            <>
              <Button size="lg" variant="outline" onClick={() => setStep(0)} disabled={busy}>上一步</Button>
              <Button size="lg" variant="danger" onClick={run} disabled={busy || !password}>{busy ? '處理中…' : '確認變更地址'}</Button>
            </>
          )}
          {step === 2 && <Button size="lg" onClick={() => onOpenChange(false)}>完成</Button>}
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}

export function ReplaceCertDialog({ open, onOpenChange, session, institution }: Base) {
  const [cert, setCert] = useState<CertDraft>(EMPTY_CERT)
  const reveal = useReveal<CertField>(open)
  const [password, setPassword] = useState('')
  const [error, setError] = useState('')
  const [busy, setBusy] = useState(false)
  useEffect(() => { if (open) { setCert(EMPTY_CERT); setPassword(''); setError(''); setBusy(false) } }, [open])

  async function run() {
    setError('')
    reveal.all()
    const checked = await checkCert(cert)
    if (!checked) return
    setBusy(true)
    try {
      await replaceClientCert(session, institution.id, checked, password)
      toast.success('已登記，冷卻期過後生效；客戶提早同意就立即生效')
      onOpenChange(false)
    } catch (e) {
      setError(errorText(e, '更換失敗，請稍後再試。'))
    } finally {
      setBusy(false)
      setPassword('')
    }
  }

  return (
    <Dialog open={open} onOpenChange={(o) => { if (!busy) onOpenChange(o) }}>
      <DialogContent className="sm:max-w-lg">
        <DialogHeader>
          <DialogTitle>更換客戶端憑證</DialogTitle>
          <DialogDescription className="sr-only">登記新的 mTLS 客戶端憑證</DialogDescription>
        </DialogHeader>
        <div className="flex flex-col gap-4">
          <p className="text-[13px] leading-relaxed text-[color:var(--text-secondary)]">登記後先通知客戶，冷卻期（{changeCooldownLabel(institution)}）過後才生效，客戶可以用目前的憑證提早同意；生效後 API 連線只接受新憑證，舊憑證不再被接受。請先確認客戶已拿到新憑證。目前：<code className="font-mono text-[12px]">{institution.clientCert ? `${formatFingerprint(institution.clientCert.fingerprint).slice(0, 23)}…` : '—'}</code></p>
          <ClientCertFields label="新憑證" draft={cert} onChange={setCert} reveal={reveal} />
          <PasswordField value={password} onChange={setPassword} error={error || undefined} onEnter={() => { if (!busy) void run() }} />
        </div>
        <DialogFooter>
          <Button size="lg" variant="outline" onClick={() => onOpenChange(false)} disabled={busy}>取消</Button>
          <Button size="lg" variant="danger" onClick={run} disabled={busy || !password || !cert.text.trim()}>{busy ? '處理中…' : '確認更換憑證'}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}

export function RegenerateCodeDialog({ open, onOpenChange, session, institution }: Base) {
  const { apiKeys } = useStore()
  const [password, setPassword] = useState('')
  const [error, setError] = useState('')
  const [busy, setBusy] = useState(false)
  const [result, setResult] = useState<{ code: string; expiresAt: string; usableFrom?: string } | null>(null)
  const [acknowledged, setAcknowledged] = useState(false)
  useEffect(() => { if (open) { setPassword(''); setError(''); setBusy(false); setResult(null); setAcknowledged(false) } }, [open])
  const live = apiKeys.filter((k) => k.institutionId === institution.id && k.status !== 'revoked')

  async function run() {
    setBusy(true)
    setError('')
    try {
      const r = await regenerateActivationCode(session, institution.id, password)
      setResult({ code: r.activationCode, expiresAt: r.expiresAt, usableFrom: r.usableFrom })
    } catch (e) {
      setError(errorText(e, '產生失敗，請稍後再試。'))
    } finally {
      setBusy(false)
      setPassword('')
    }
  }

  return (
    <Dialog open={open} onOpenChange={(o) => { if (!o && result && !acknowledged) return; if (!busy) onOpenChange(o) }}>
      <DialogContent className="sm:max-w-lg" showCloseButton={!result && !busy}>
        <DialogHeader>
          <DialogTitle>重新產生啟用碼</DialogTitle>
          <DialogDescription className="sr-only">撤銷現有 API Key 並產生新的啟用碼</DialogDescription>
        </DialogHeader>
        {result ? (
          <div className="flex flex-col gap-3">
            <DeliveryChecklist expiresAt={result.expiresAt} usableFrom={result.usableFrom} onAcknowledgedChange={setAcknowledged} />
            <SecretReveal secret={result.code} warning="啟用碼只會顯示這一次，只能用一次。" />
          </div>
        ) : (
          <div className="flex flex-col gap-4">
            <div className="flex flex-col gap-3 text-[13px] leading-relaxed text-[color:var(--text-secondary)]">
              <p>客戶遺失 API Key、啟用碼過期或懷疑外洩時使用。產生後，「{institution.name}」目前所有 API Key 會<span className="font-medium text-[color:var(--danger-text)]">立即失效</span>，客戶須以新啟用碼換取 API Key 才能繼續呼叫。新啟用碼先通知客戶，冷卻期（{changeCooldownLabel(institution)}）過後才能用，客戶可以用目前的憑證提早同意。</p>
              {live.length > 0 && (
                <ul className="rounded-lg border px-4 py-2.5">
                  {live.map((k) => (
                    <li key={k.id} className="flex items-center justify-between py-1 font-mono text-[12.5px]">
                      <span>{k.hint}</span>
                      <span className="font-sans text-xs text-[color:var(--text-muted)]">{k.status === 'grace' ? '輪替後寬限中' : '使用中'}</span>
                    </li>
                  ))}
                </ul>
              )}
            </div>
            <PasswordField value={password} onChange={setPassword} error={error || undefined} onEnter={() => { if (!busy) void run() }} />
          </div>
        )}
        <DialogFooter>
          {result ? (
            <Button size="lg" onClick={() => onOpenChange(false)} disabled={!acknowledged}>完成</Button>
          ) : (
            <>
              <Button size="lg" variant="outline" onClick={() => onOpenChange(false)} disabled={busy}>取消</Button>
              <Button size="lg" variant="danger" onClick={run} disabled={busy || !password}>{busy ? '產生中…' : '撤銷現有 API Key 並產生啟用碼'}</Button>
            </>
          )}
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}

export function DeliveryChecklist({ expiresAt, usableFrom, onAcknowledgedChange }: { expiresAt: string; usableFrom?: string; onAcknowledgedChange: (allChecked: boolean) => void }) {
  const [checked, setChecked] = useState([false, false, false])
  const items: { title: string; text: string }[] = [
    { title: '回撥核身', text: '已回撥客戶資料上的聯絡電話，核對技術聯絡人身分。' },
    { title: '安全管道', text: '會以約定的安全管道交付（加密郵件或親自交付），不用一般 email、即時通訊或工單。' },
    usableFrom
      ? { title: `冷卻期與 ${ACTIVATION_HOURS} 小時時效`, text: `已告知客戶啟用碼 ${fmtDateTime(usableFrom)} 起才能用（客戶可以用 API 提早同意），之後 ${ACTIVATION_HOURS} 小時內要用掉（${fmtDateTime(expiresAt)} 前），逾期要重新產生；啟用完成會收到通知。` }
      : { title: `${ACTIVATION_HOURS} 小時時效`, text: `已提醒客戶啟用碼要在 ${ACTIVATION_HOURS} 小時內用掉（${fmtDateTime(expiresAt)} 前），逾期要重新產生；啟用完成會收到通知。` },
  ]

  function toggle(index: number, value: boolean) {
    const next = checked.map((c, i) => (i === index ? value : c))
    setChecked(next)
    onAcknowledgedChange(next.every(Boolean))
  }

  return (
    <div className="flex flex-col gap-2 text-[13px] leading-relaxed">
      <div className="flex items-center justify-between">
        <span className="inline-flex items-center gap-1.5 font-semibold text-[color:var(--warning-text)]"><Warning size={16} weight="fill" />交付啟用碼前請逐項勾選確認</span>
        <span className="text-xs text-[color:var(--text-muted)]">已確認 {checked.filter(Boolean).length}／{items.length}</span>
      </div>
      {items.map((item, i) => (
        <label
          key={item.title}
          data-checked={checked[i]}
          className="flex cursor-pointer items-start gap-3 rounded-lg border px-3.5 py-2.5 transition-colors hover:bg-[var(--surface-muted)] data-[checked=true]:border-[var(--success-text)] data-[checked=true]:bg-[var(--success-bg)]"
        >
          <input type="checkbox" className="mt-0.5 size-5 shrink-0 accent-[var(--brand-accent)]" checked={checked[i]} onChange={(e) => toggle(i, e.target.checked)} />
          <span><span className="font-medium">{item.title}</span>：<span className="text-[color:var(--text-secondary)]">{item.text}</span></span>
        </label>
      ))}
    </div>
  )
}

export function EditInstitutionDialog({ open, onOpenChange, session, institution }: Base) {
  const { institutions } = useStore()
  const [form, setForm] = useState<Profile>(EMPTY_PROFILE)
  const [busy, setBusy] = useState(false)
  const [password, setPassword] = useState('')
  const [passwordError, setPasswordError] = useState('')
  const reveal = useReveal<ProfileField>(open)
  const fieldsRef = useRef<HTMLDivElement>(null)
  useOnOpen(open, () => {
    setForm({ name: institution.name, taxId: institution.taxId, contactName: institution.contactName, contactEmail: institution.contactEmail, contactPhone: institution.contactPhone ?? '', note: institution.note ?? '' })
    setBusy(false)
    setPassword('')
    setPasswordError('')
  })
  const set = (patch: Partial<Profile>) => setForm((f) => ({ ...f, ...patch }))
  const profile = cleanProfile(form)
  const problems = profileProblems(profile, institutions.filter((t) => t.id !== institution.id).map((t) => t.taxId))
  // 聯絡 Email 是安全通知的收件人，改它要再驗密碼
  const emailChanged = profile.contactEmail !== institution.contactEmail

  async function save() {
    reveal.all()
    if (Object.keys(problems).length) { focusFirstInvalid(fieldsRef.current); return }
    // 成功後不解除：彈窗淡出時按鈕還按得到，解除了就能再送一次
    setBusy(true)
    setPasswordError('')
    try {
      await updateInstitution(session, institution.id, profile, emailChanged ? password : undefined)
    } catch (err) {
      if (emailChanged && err instanceof PasswordError) setPasswordError(err.message)
      else toast.error(errorText(err, '更新失敗，請稍後再試'))
      setPassword('')
      setBusy(false)
      return
    }
    toast.success('已更新客戶資料')
    onOpenChange(false)
  }

  return (
    <Dialog open={open} onOpenChange={(o) => { if (!busy) onOpenChange(o) }}>
      <DialogContent className="sm:max-w-lg">
        <DialogHeader>
          <DialogTitle>編輯客戶資料</DialogTitle>
          <DialogDescription className="sr-only">修改公司與聯絡資料</DialogDescription>
        </DialogHeader>
        <div ref={fieldsRef} className="grid grid-cols-2 gap-4">
          <InstitutionProfileFields draft={form} onChange={set} reveal={reveal} problems={problems} />
          <FormField label="備註" error={reveal.shown('note') ? problems.note : undefined} className="col-span-2">
            <Input value={form.note} onChange={(e) => set({ note: e.target.value })} onBlur={reveal.leave('note')} onFocus={reveal.enter('note', problems.note)} aria-invalid={reveal.shown('note') && !!problems.note} />
          </FormField>
          {emailChanged && (
            <div className="col-span-2 flex flex-col gap-4">
              <p className="rounded-md bg-[var(--surface-muted)] px-3.5 py-2.5 text-[13px] leading-relaxed text-[color:var(--text-secondary)]">
                改聯絡 Email 會寄通知到新、舊兩個信箱；舊信箱在冷卻期（{changeCooldownLabel(institution)}）內仍會收到簽名地址、憑證、API Key、簽核鎖等安全通知。
              </p>
              <PasswordField value={password} onChange={setPassword} error={passwordError || undefined} onEnter={() => { if (!busy) void save() }} />
            </div>
          )}
        </div>
        <DialogFooter>
          <Button size="lg" variant="outline" onClick={() => onOpenChange(false)} disabled={busy}>取消</Button>
          <Button size="lg" onClick={save} disabled={busy || (emailChanged && !password)}>{busy ? '處理中…' : '儲存'}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}

export function IpAllowlistDialog({ open, onOpenChange, session, institution }: Base) {
  const [text, setText] = useState('')
  const [password, setPassword] = useState('')
  const [error, setError] = useState('')
  const [listError, setListError] = useState('')
  const [busy, setBusy] = useState(false)
  useOnOpen(open, () => { setText(institution.ipAllowlist.join('\n')); setPassword(''); setError(''); setListError(''); setBusy(false) })
  const parsed = parseIpList(text)

  async function save() {
    const problem = ipListProblem(parsed)
    setListError(problem ?? '')
    if (problem) return
    setBusy(true)
    setError('')
    try {
      await updateIpAllowlist(session, institution.id, parsed.ips, password)
      toast.success(parsed.ips.length ? '已更新 IP 白名單' : '已清空 IP 白名單，目前不限制來源 IP')
      onOpenChange(false)
    } catch (e) {
      setError(errorText(e, '更新失敗，請稍後再試。'))
    } finally {
      setBusy(false)
      setPassword('')
    }
  }

  return (
    <Dialog open={open} onOpenChange={(o) => { if (!busy) onOpenChange(o) }}>
      <DialogContent className="sm:max-w-lg">
        <DialogHeader>
          <DialogTitle>設定允許連入的來源 IP</DialogTitle>
          <DialogDescription className="sr-only">管理員設定 IP 白名單</DialogDescription>
        </DialogHeader>
        <div className="flex flex-col gap-4">
          <p className="text-[13px] leading-relaxed text-[color:var(--text-secondary)]">只有名單內的來源 IP 能呼叫 API（包含啟用）。客戶變更對外 IP 時，由承辦人員核對身分後在此修改；客戶無法透過 API 自行變更。</p>
          <FormField label="來源 IP" hint="一行一筆，可填 IPv4 或 CIDR，最多 20 筆。" error={listError || undefined}>
            <Textarea value={text} onChange={(e) => setText(e.target.value)} rows={4} className="font-mono" placeholder={'203.0.113.10\n198.51.100.0/28'} />
          </FormField>
          {parsed.ips.length === 0 && !parsed.invalid.length && (
            <p className="text-xs text-[color:var(--warning-text)]">留空表示不限制來源 IP，任何地方都能用這家客戶的 API Key 呼叫，請避免。</p>
          )}
          <PasswordField value={password} onChange={setPassword} error={error || undefined} onEnter={() => { if (!busy) void save() }} />
        </div>
        <DialogFooter>
          <Button size="lg" variant="outline" onClick={() => onOpenChange(false)} disabled={busy}>取消</Button>
          <Button size="lg" onClick={save} disabled={busy || !password}>{busy ? '處理中…' : '儲存'}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}

export function SuspendDialog({ open, onOpenChange, session, institution }: Base) {
  const [reason, setReason] = useState('')
  const [password, setPassword] = useState('')
  const [error, setError] = useState('')
  const [busy, setBusy] = useState(false)
  useEffect(() => { if (open) { setReason(''); setPassword(''); setError(''); setBusy(false) } }, [open])
  // 對話框開著時客戶自己凍結了。管理員自己剛停用的不算：關閉的動畫中不換內容
  const alreadyFrozen = institution.status === 'suspended' && institution.suspendedBy === 'institution'

  async function run() {
    setBusy(true)
    setError('')
    try {
      await suspendInstitution(session, institution.id, reason, password)
      toast.success('已停用客戶')
      onOpenChange(false)
    } catch (e) {
      setError(errorText(e, '停用失敗，請稍後再試。'))
    } finally {
      setBusy(false)
      setPassword('')
    }
  }

  return (
    <Dialog open={open} onOpenChange={(o) => { if (!busy) onOpenChange(o) }}>
      <DialogContent className="sm:max-w-lg">
        <DialogHeader>
          <DialogTitle>停用客戶</DialogTitle>
          <DialogDescription className="sr-only">停止該客戶的 API 服務</DialogDescription>
        </DialogHeader>
        {alreadyFrozen ? (
          <p className={DONE_NOTE_CLASS}>這家客戶已在 {fmtDateTime(institution.suspendedAt)} 自助凍結，不需要再停用。</p>
        ) : (
          <div className="flex flex-col gap-4">
            <p className="text-[13px] leading-relaxed text-[color:var(--text-secondary)]">停用後「{institution.name}」所有 API 呼叫都會被拒絕，API Key 與地址保留，之後可隨時恢復。</p>
            <FormField label="停用原因" hint="會寫入操作紀錄。">
              <Textarea value={reason} onChange={(e) => setReason(e.target.value)} rows={3} placeholder="例：契約到期、資安事件處理中" />
            </FormField>
            <PasswordField value={password} onChange={setPassword} error={error || undefined} onEnter={() => { if (!busy) void run() }} />
          </div>
        )}
        <DialogFooter>
          <Button size="lg" variant="outline" onClick={() => onOpenChange(false)} disabled={busy}>{alreadyFrozen ? '關閉' : '取消'}</Button>
          {!alreadyFrozen && <Button size="lg" variant="danger" onClick={run} disabled={busy || !password}>{busy ? '處理中…' : '停用'}</Button>}
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}

/** isLast：沒有別的使用中 API Key；graceUntil：另一把還在寬限期內時它的到期時間（客戶到那時才連不進來）。 */
export function RevokeKeyDialog({ open, onOpenChange, session, institution, apiKey, isLast, graceUntil }: Base & { apiKey: ApiKey | null; isLast: boolean; graceUntil?: string }) {
  const [password, setPassword] = useState('')
  const [error, setError] = useState('')
  const [busy, setBusy] = useState(false)
  useEffect(() => { if (open) { setPassword(''); setError(''); setBusy(false) } }, [open])
  // 關閉的動畫中上一層已經把 apiKey 清掉：沿用最後一把，內容才不會換
  const [lastKey, setLastKey] = useState(apiKey)
  if (apiKey && apiKey !== lastKey) setLastKey(apiKey)
  // 對話框開著時這把已被客戶撤銷，或輪替後自動失效。管理員自己剛撤銷的不算：關閉的動畫中不換內容
  const alreadyRevoked = lastKey?.status === 'revoked' && lastKey.revokedBy !== 'admin'

  async function run() {
    if (!apiKey) return
    setBusy(true)
    setError('')
    try {
      await revokeApiKey(session, institution.id, apiKey.id, password)
      toast.success('已撤銷 API Key')
      onOpenChange(false)
    } catch (e) {
      setError(errorText(e, '撤銷失敗，請稍後再試。'))
    } finally {
      setBusy(false)
      setPassword('')
    }
  }

  return (
    <Dialog open={open} onOpenChange={(o) => { if (!busy) onOpenChange(o) }}>
      <DialogContent className="sm:max-w-lg">
        <DialogHeader>
          <DialogTitle>撤銷 API Key</DialogTitle>
          <DialogDescription className="sr-only">立即撤銷指定 API Key</DialogDescription>
        </DialogHeader>
        {alreadyRevoked ? (
          <p className={DONE_NOTE_CLASS}><code className="font-mono text-[12.5px]">{lastKey.hint}</code> 已在 {fmtDateTime(lastKey.revokedAt)} {lastKey.revokedBy === 'institution' ? '由客戶撤銷' : '輪替後自動失效'}。</p>
        ) : (
          <div className="flex flex-col gap-4">
            <p className={isLast ? 'rounded-lg border border-[color:var(--warning)]/40 bg-[var(--warning-bg)] px-3.5 py-3 text-[13px] leading-relaxed text-[color:var(--warning-text)]' : 'text-[13px] leading-relaxed text-[color:var(--text-secondary)]'}>
              {isLast && graceUntil
                ? <><code className="font-mono text-[12.5px]">{lastKey?.hint}</code> 是這家客戶唯一使用中的 API Key。撤銷後客戶只剩寬限中的那把，{fmtDateTime(graceUntil)} 到期後將無法呼叫 API，需重新產生啟用碼。</>
                : isLast
                ? <><code className="font-mono text-[12.5px]">{lastKey?.hint}</code> 是這家客戶唯一可用的 API Key，撤銷後客戶將無法呼叫 API，需重新產生啟用碼。</>
                : <>撤銷 <code className="font-mono text-[12.5px]">{lastKey?.hint}</code> 後，使用這把 API Key 的呼叫會立即被拒絕。</>}
            </p>
            <PasswordField value={password} onChange={setPassword} error={error || undefined} onEnter={() => { if (!busy) void run() }} />
          </div>
        )}
        <DialogFooter>
          <Button size="lg" variant="outline" onClick={() => onOpenChange(false)} disabled={busy}>{alreadyRevoked ? '關閉' : '取消'}</Button>
          {!alreadyRevoked && <Button size="lg" variant="danger" onClick={run} disabled={busy || !password}>{busy ? '處理中…' : '撤銷'}</Button>}
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}

/** 取消冷卻期內、還沒生效的變更。取消重發啟用碼時那組啟用碼作廢，已撤銷的 API Key 不會恢復。 */
export function CancelPendingChangeDialog({ open, onOpenChange, session, institution, change }: Base & { change: PendingChange | null }) {
  const [password, setPassword] = useState('')
  const [error, setError] = useState('')
  const [busy, setBusy] = useState(false)
  useEffect(() => { if (open) { setPassword(''); setError(''); setBusy(false) } }, [open])
  // 關閉的動畫中上一層已經把 change 清掉：沿用最後一筆，內容才不會換
  const [last, setLast] = useState(change)
  if (change && change !== last) setLast(change)

  async function run() {
    if (!change) return
    setBusy(true)
    setError('')
    try {
      await cancelPendingChange(session, institution.id, change.id, password)
      toast.success('已取消這筆變更')
      onOpenChange(false)
    } catch (e) {
      setError(errorText(e, '取消失敗，請稍後再試。'))
    } finally {
      setBusy(false)
      setPassword('')
    }
  }

  return (
    <Dialog open={open} onOpenChange={(o) => { if (!busy) onOpenChange(o) }}>
      <DialogContent className="sm:max-w-lg">
        <DialogHeader>
          <DialogTitle>取消待生效的變更</DialogTitle>
          <DialogDescription className="sr-only">在生效前取消這筆變更</DialogDescription>
        </DialogHeader>
        <div className="flex flex-col gap-4">
          <div className="flex flex-col gap-1 text-[13px] leading-relaxed">
            <span>{last?.summary}</span>
            <span className="text-xs text-[color:var(--text-muted)]">原訂 {fmtDateTime(last?.effectiveAt)} 生效・變更編號 <code className="font-mono">{last?.id}</code></span>
          </div>
          <p className="text-[13px] leading-relaxed text-[color:var(--text-secondary)]">
            {last?.kind === 'activation-reissue'
              ? '取消後這組啟用碼作廢；當初撤銷的 API Key 不會恢復，客戶要用 API 需要再重新產生啟用碼。'
              : '取消後維持現在的設定，這筆變更不會生效。'}
          </p>
          <PasswordField value={password} onChange={setPassword} error={error || undefined} onEnter={() => { if (!busy) void run() }} />
        </div>
        <DialogFooter>
          <Button size="lg" variant="outline" onClick={() => onOpenChange(false)} disabled={busy}>返回</Button>
          <Button size="lg" variant="danger" onClick={run} disabled={busy || !password}>{busy ? '處理中…' : '取消這筆變更'}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}

export function ResumeDialog({ open, onOpenChange, session, institution }: Base) {
  const { apiKeys } = useStore()
  const selfFrozen = institution.suspendedBy === 'institution'
  const [reissue, setReissue] = useState(selfFrozen)
  const [password, setPassword] = useState('')
  const [error, setError] = useState('')
  const [busy, setBusy] = useState(false)
  const [result, setResult] = useState<{ code: string; expiresAt: string; usableFrom?: string } | null>(null)
  const [acknowledged, setAcknowledged] = useState(false)
  useOnOpen(open, () => { setReissue(selfFrozen); setPassword(''); setError(''); setBusy(false); setResult(null); setAcknowledged(false) })
  const live = apiKeys.filter((k) => k.institutionId === institution.id && k.status !== 'revoked')

  async function run() {
    setBusy(true)
    setError('')
    try {
      const r = await resumeInstitution(session, institution.id, password, reissue)
      if (r) {
        setResult({ code: r.activationCode, expiresAt: r.expiresAt, usableFrom: r.usableFrom })
      } else {
        toast.success('已恢復客戶')
        onOpenChange(false)
      }
    } catch (e) {
      setError(errorText(e, '恢復失敗，請稍後再試。'))
    } finally {
      setBusy(false)
      setPassword('')
    }
  }

  return (
    <Dialog open={open} onOpenChange={(o) => { if (!o && result && !acknowledged) return; if (!busy) onOpenChange(o) }}>
      <DialogContent className="sm:max-w-lg" showCloseButton={!result && !busy}>
        <DialogHeader>
          <DialogTitle>恢復客戶</DialogTitle>
          <DialogDescription className="sr-only">恢復客戶的 API 服務</DialogDescription>
        </DialogHeader>
        {result ? (
          <div className="flex flex-col gap-3">
            <p className="text-[13px] leading-relaxed text-[color:var(--text-secondary)]">「{institution.name}」已恢復，原有 API Key 已全部撤銷。以下啟用碼交給客戶的技術聯絡人，由客戶以 <code className="font-mono text-[12px]">POST /v1/activate</code> 換取新的 API Key。</p>
            <DeliveryChecklist expiresAt={result.expiresAt} usableFrom={result.usableFrom} onAcknowledgedChange={setAcknowledged} />
            <SecretReveal secret={result.code} warning="啟用碼只會顯示這一次，只能用一次。" />
          </div>
        ) : (
          <div className="flex flex-col gap-4">
            <div className="flex flex-col gap-3 text-[13px] leading-relaxed text-[color:var(--text-secondary)]">
              {selfFrozen ? (
                <p>這家客戶是透過 API 自助凍結的（{fmtDateTime(institution.suspendedAt)}），原因：{institution.suspendReason || '未填寫'}。請先以約定方式核對客戶身分，再恢復。</p>
              ) : (
                <p>恢復後「{institution.name}」可立即呼叫 API。</p>
              )}
              <label className="flex cursor-pointer items-start gap-2 text-foreground">
                <input type="checkbox" className="mt-0.5 size-4 accent-[var(--brand-accent)]" checked={reissue} onChange={(e) => setReissue(e.target.checked)} />
                <span>
                  同時撤銷全部 API Key 並重發啟用碼（客戶須以新啟用碼重新啟用；新啟用碼冷卻期（{changeCooldownLabel(institution)}）過後才能用，客戶可以提早同意）
                  {selfFrozen && <span className="block text-xs text-[color:var(--text-secondary)]">客戶因懷疑外洩而凍結時，原有 API Key 不應再使用；取消勾選表示你已確認 API Key 未外洩。</span>}
                </span>
              </label>
              {reissue && live.length > 0 && (
                <ul className="rounded-lg border px-4 py-2.5">
                  {live.map((k) => (
                    <li key={k.id} className="flex items-center justify-between py-1 font-mono text-[12.5px]">
                      <span>{k.hint}</span>
                      <span className="font-sans text-xs text-[color:var(--text-muted)]">{k.status === 'grace' ? '輪替後寬限中' : '使用中'}</span>
                    </li>
                  ))}
                </ul>
              )}
            </div>
            <PasswordField value={password} onChange={setPassword} error={error || undefined} onEnter={() => { if (!busy && password) void run() }} />
          </div>
        )}
        <DialogFooter>
          {result ? (
            <Button size="lg" onClick={() => onOpenChange(false)} disabled={!acknowledged}>完成</Button>
          ) : (
            <>
              <Button size="lg" variant="outline" onClick={() => onOpenChange(false)} disabled={busy}>取消</Button>
              <Button size="lg" onClick={run} disabled={busy || !password}>{busy ? '處理中…' : reissue ? '恢復並重發啟用碼' : '恢復'}</Button>
            </>
          )}
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}
