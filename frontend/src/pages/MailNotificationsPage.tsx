import { useMemo, useRef, useState } from 'react'
import { ArrowRight, GearSix, ShieldWarning } from '@phosphor-icons/react'
import { toast } from 'sonner'
import { Button } from '@/components/ui/button'
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog'
import { Input } from '@/components/ui/input'
import { Textarea } from '@/components/ui/textarea'
import { Badge } from '@/components/shared/Badge'
import { Field, FieldGrid, FormField, Section } from '@/components/shared/Detail'
import { PageHeader } from '@/components/shared/PageHeader'
import { PasswordField } from '@/components/shared/PasswordField'
import { MailSettingsDialog } from '@/components/mail/MailSettingsDialog'
import { MAIL_SENDING_OFF, type DeliveriesPreset } from '@/lib/mail'
import { fmtDateTime, isValidEmail } from '@/lib/format'
import { PasswordError, restoreMailDefault, updateMailNotification } from '@/api'
import { renderTemplate, securityNotice, type SecurityNotice } from '@/lib/mail-preview'
import { useOnOpen } from '@/lib/use-on-open'
import { useStore } from '@/api'
import type { AdminSession, MailNotification } from '@/mock/types'

/** 會牽涉到某家客戶的信件才提供「寄給客戶技術聯絡人」選項；HSM 異常是內部事務。 */
const INSTITUTION_RELATED = new Set(['institution-created', 'activation-done', 'address-changed', 'cert-changed', 'sign-lock-changed', 'cert-expiring', 'key-revoked', 'institution-status', 'contact-email-changed', 'change-pending', 'change-not-applied', 'call-anomaly'])

/** 與後端相同：安全相關的信不能停用，也不能拿掉客戶技術聯絡人。 */
const SECURITY_NOTE = '安全相關的通知信，不能停用，也一定寄給客戶技術聯絡人。'

const hasNoRecipients = (m: MailNotification) => !m.toInstitutionContact && m.recipients.length === 0

/** 與後端 MailService 相同：安全通知寄出時，系統在範本外面加事件標籤與事件摘要。 */
function securityNoticeNote(n: SecurityNotice) {
  const tags = n.tags.length > 1 ? `依事件是 ${n.tags.join(' 或 ')}` : n.tags[0]
  return `寄出時，系統會在主旨前加事件標籤（${tags}）、內文最前面加事件摘要（發生什麼事、哪個客戶、時間，以及相關的指紋或地址）。這兩段不在範本裡，改範本也拿不掉；預覽以灰字顯示。`
}

/** 主旨與內文的預覽：安全通知連同系統加的標籤與事件摘要一起顯示（灰字）。 */
function MailPreview({ id, subject, body, boxed }: { id: string; subject: string; body: string; boxed?: boolean }) {
  const notice = securityNotice(id)
  const system = 'text-[color:var(--text-muted)]'
  return (
    <>
      <Field label="主旨">{notice && <span className={system}>{notice.subjectPrefix}</span>}{renderTemplate(subject)}</Field>
      <Field label="內文">
        <div className={boxed ? 'rounded-md bg-[var(--surface-muted)] px-3.5 py-3 text-[13px] leading-relaxed whitespace-pre-wrap [overflow-wrap:anywhere]' : 'text-[13px] leading-relaxed whitespace-pre-wrap [overflow-wrap:anywhere]'}>
          {notice && <span className={system}>{notice.summary}</span>}{renderTemplate(body)}
        </div>
      </Field>
    </>
  )
}

export function MailNotificationsPage({ session, onViewDeliveries }: { session: AdminSession; onViewDeliveries: (preset?: DeliveriesPreset) => void }) {
  const { mailSendingEnabled } = useStore()
  const [settingsOpen, setSettingsOpen] = useState(false)
  return (
    <div className="flex flex-col gap-4">
      <PageHeader title="郵件通知管理" actions={<Button size="lg" variant="outline" onClick={() => setSettingsOpen(true)}><GearSix /> 寄信設定</Button>} />
      {!mailSendingEnabled && (
        <p className="text-[13px] text-[color:var(--text-secondary)]">{MAIL_SENDING_OFF}</p>
      )}
      <MailTemplateTable session={session} sendingEnabled={mailSendingEnabled} onViewDeliveries={onViewDeliveries} />
      <MailSettingsDialog open={settingsOpen} onOpenChange={setSettingsOpen} session={session} onViewDeliveries={onViewDeliveries} />
    </div>
  )
}

/** 最近 7 天寄送失敗的收件人數：prod 由後端算好；mock 由寄送紀錄算。 */
function useFailedLast7Days(): (m: MailNotification) => number {
  const { mailDeliveries } = useStore()
  return useMemo(() => {
    const since = new Date(Date.now() - 7 * 86_400_000).toISOString()
    const counts = new Map<string, number>()
    for (const d of mailDeliveries) if (d.status === 'failed' && d.failedAt && d.failedAt >= since) counts.set(d.type, (counts.get(d.type) ?? 0) + 1)
    return (m: MailNotification) => m.failedLast7Days ?? counts.get(m.id) ?? 0
  }, [mailDeliveries])
}

/** 每一種通知信的清單與詳情（範本、收件人、啟用與否）。 */
function MailTemplateTable({ session, sendingEnabled, onViewDeliveries }: { session: AdminSession; sendingEnabled: boolean; onViewDeliveries: (preset?: DeliveriesPreset) => void }) {
  const { mailNotifications, institutions } = useStore()
  const [selectedId, setSelectedId] = useState<string | null>(null)
  const [editing, setEditing] = useState<'recipients' | 'content' | 'toggle' | null>(null)
  const selected = mailNotifications.find((m) => m.id === selectedId) ?? null
  const selectedNotice = selected ? securityNotice(selected.id) : null
  const activeInstitutions = useMemo(() => institutions.filter((i) => i.status === 'active').length, [institutions])
  const failed = useFailedLast7Days()

  function recipientsText(m: MailNotification) {
    const parts: string[] = []
    if (m.toInstitutionContact) parts.push('相關客戶技術聯絡人')
    parts.push(...m.recipients)
    return parts.length ? parts.join('、') : '（尚未設定）'
  }

  return (
    <>
      <div className="-mx-3 overflow-auto">
        <table className="data-table">
          <thead>
            <tr><th>信件</th><th>寄送時機</th><th>收件人</th><th>狀態</th><th>最近產生</th>{sendingEnabled && <th className="text-right">近 7 天寄送失敗</th>}</tr>
          </thead>
          <tbody>
            {mailNotifications.map((m) => (
              <tr key={m.id} data-clickable="true" data-selected={selectedId === m.id} onClick={() => setSelectedId(m.id)}>
                <td className="font-medium whitespace-nowrap">{m.name}</td>
                {/* 窄螢幕不讓這欄被擠成一兩個字一行；放不下時整張表左右捲動 */}
                <td className="max-md:min-w-48 text-[color:var(--text-secondary)]">{m.trigger}</td>
                <td className={hasNoRecipients(m) && m.enabled ? 'text-[color:var(--warning-text)]' : 'text-[color:var(--text-secondary)]'}>
                  {hasNoRecipients(m) && m.enabled ? (
                    <span className="inline-flex items-center gap-2">{recipientsText(m)}<Badge tone="warning">不會寄出</Badge></span>
                  ) : recipientsText(m)}
                </td>
                <td>{m.enabled ? <Badge tone="success">啟用</Badge> : <Badge tone="neutral">停用</Badge>}</td>
                <td className="whitespace-nowrap text-[color:var(--text-secondary)]">{fmtDateTime(m.lastSentAt)}</td>
                {sendingEnabled && (
                  <td className="text-right whitespace-nowrap tabular-nums">{failed(m) > 0 ? <span className="text-[color:var(--danger-text)]">{failed(m)} 封</span> : <span className="text-[color:var(--text-muted)]">0 封</span>}</td>
                )}
              </tr>
            ))}
          </tbody>
        </table>
      </div>

      <Dialog open={!!selected} onOpenChange={(o) => { if (!o) setSelectedId(null) }}>
        <DialogContent className="flex max-h-[calc(100dvh-4rem)] flex-col gap-0 p-0 sm:max-w-2xl">
          <DialogHeader className="border-b px-6 py-5">
            <DialogTitle>郵件通知</DialogTitle>
            <DialogDescription className="sr-only">檢視與修改通知信</DialogDescription>
          </DialogHeader>
          {selected && (
            <>
              <div className="flex min-h-0 flex-1 flex-col gap-4 overflow-auto p-6">
                <Section title="信件">
                  <FieldGrid cols={2}>
                    <Field label="名稱">{selected.name}</Field>
                    <Field label="狀態">
                      {selected.enabled ? <Badge tone="success">啟用</Badge> : <Badge tone="neutral">停用</Badge>}
                      {selected.security && <span className="mt-1 block text-xs text-[color:var(--text-muted)]">{SECURITY_NOTE}</span>}
                    </Field>
                    <Field label="寄送時機" span>{selected.trigger}</Field>
                    <Field label="用途" span>{selected.description}</Field>
                    <Field label="最近產生">{fmtDateTime(selected.lastSentAt)}</Field>
                    <Field label="最近修改">{fmtDateTime(selected.updatedAt)}</Field>
                    {sendingEnabled && (
                      <Field label="近 7 天寄送失敗">
                        {failed(selected) > 0 ? (
                          <span className="inline-flex flex-wrap items-center gap-2">
                            <span className="text-[color:var(--danger-text)]">{failed(selected)} 封</span>
                            <Button size="sm" variant="outline" onClick={() => { const type = selected.id; setSelectedId(null); onViewDeliveries({ type, status: 'failed' }) }}>查看寄送紀錄 <ArrowRight /></Button>
                          </span>
                        ) : '0 封'}
                      </Field>
                    )}
                  </FieldGrid>
                </Section>
                <Section title="收件人" actions={<Button size="sm" variant="outline" onClick={() => setEditing('recipients')}>編輯</Button>}>
                  <div className="flex flex-col gap-2">
                    {selected.toInstitutionContact && (
                      <div className="text-[13px]">該事件相關客戶的技術聯絡人（目前 {activeInstitutions} 家啟用中）</div>
                    )}
                    {selected.recipients.length > 0 && (
                      <div className="flex flex-wrap gap-1.5">
                        {selected.recipients.map((r) => <Badge key={r} tone="neutral" className="font-mono font-normal">{r}</Badge>)}
                      </div>
                    )}
                    {hasNoRecipients(selected) && (selected.enabled ? (
                      <div className="flex items-start gap-2 rounded-md bg-[var(--warning-bg)] px-3 py-2.5 text-[13px] text-[color:var(--warning-text)]">
                        <ShieldWarning size={18} weight="fill" className="mt-0.5 shrink-0" />
                        <span>尚未設定收件人，這封信不會寄出。請按「編輯」補上收件人。</span>
                      </div>
                    ) : (
                      <div className="text-[13px] text-[color:var(--warning-text)]">尚未設定收件人。</div>
                    ))}
                  </div>
                </Section>
                <Section title="信件內容" actions={<Button size="sm" variant="outline" onClick={() => setEditing('content')}>編輯內容</Button>}>
                  <div className="flex flex-col gap-3">
                    <MailPreview id={selected.id} subject={selected.subject} body={selected.body} boxed />
                    <p className="text-xs text-[color:var(--text-muted)]">以範例值帶入預覽；實際寄出時代入該事件的客戶名稱、時間等欄位。</p>
                    {selectedNotice && <p className="text-xs text-[color:var(--text-muted)]">{securityNoticeNote(selectedNotice)}</p>}
                  </div>
                </Section>
              </div>
              <DialogFooter className="mx-0 mb-0 items-center px-6 py-4 sm:justify-between">
                {selected.security ? <span /> : (
                  <Button size="lg" variant={selected.enabled ? 'danger' : 'outline'} onClick={() => setEditing('toggle')}>
                    {selected.enabled ? '停用通知' : '啟用通知'}
                  </Button>
                )}
                <Button size="lg" variant="outline" onClick={() => setSelectedId(null)}>關閉</Button>
              </DialogFooter>
              <EditRecipientsDialog open={editing === 'recipients'} onOpenChange={(o) => !o && setEditing(null)} session={session} mail={selected} />
              <EditContentDialog open={editing === 'content'} onOpenChange={(o) => !o && setEditing(null)} session={session} mail={selected} />
              <ToggleDialog open={editing === 'toggle'} onOpenChange={(o) => !o && setEditing(null)} session={session} mail={selected} />
            </>
          )}
        </DialogContent>
      </Dialog>
    </>
  )
}

function EditRecipientsDialog({ open, onOpenChange, session, mail }: { open: boolean; onOpenChange: (o: boolean) => void; session: AdminSession; mail: MailNotification }) {
  const [toContact, setToContact] = useState(true)
  const [text, setText] = useState('')
  const [error, setError] = useState('')
  const [password, setPassword] = useState('')
  const [passwordError, setPasswordError] = useState('')
  const [busy, setBusy] = useState(false)
  useOnOpen(open, () => { setToContact(mail.toInstitutionContact); setText(mail.recipients.join('\n')); setError(''); setPassword(''); setPasswordError(''); setBusy(false) })
  const toInstitutionContact = !!mail.security || (INSTITUTION_RELATED.has(mail.id) && toContact)
  const recipients = Array.from(new Set(text.split(/[\n,，、;]+/).map((s) => s.trim()).filter(Boolean)))
  // 和後端的比對一樣：收件人不看順序
  const unchanged = toInstitutionContact === mail.toInstitutionContact && [...recipients].sort().join('\n') === [...mail.recipients].sort().join('\n')

  async function save() {
    const invalid = recipients.filter((s) => !isValidEmail(s))
    setError('')
    if (invalid.length) { setError(`格式不正確：${invalid.join('、')}`); return }
    setBusy(true)
    setPasswordError('')
    try {
      await updateMailNotification(session, mail.id, { toInstitutionContact, recipients }, password)
      toast.success('已更新收件人')
      onOpenChange(false)
    } catch (e) {
      setPasswordError(e instanceof PasswordError ? e.message : '更新失敗，請稍後再試。')
    } finally {
      setBusy(false)
      setPassword('')
    }
  }

  return (
    <Dialog open={open} onOpenChange={(o) => { if (!busy) onOpenChange(o) }}>
      <DialogContent className="sm:max-w-lg">
        <DialogHeader>
          <DialogTitle>設定收件人</DialogTitle>
          <DialogDescription className="sr-only">修改這封通知信的收件人</DialogDescription>
        </DialogHeader>
        <div className="flex flex-col gap-4">
          <p className="text-[13px] text-[color:var(--text-secondary)]">{mail.name}・{mail.trigger}</p>
          {INSTITUTION_RELATED.has(mail.id) ? (
            <label className="flex cursor-pointer items-start gap-2 text-[13px]">
              <input type="checkbox" className="mt-0.5 size-4 accent-[var(--brand-accent)]" checked={toContact || !!mail.security} disabled={mail.security} onChange={(e) => setToContact(e.target.checked)} />
              <span>寄給該事件相關客戶的技術聯絡人<span className="block text-xs text-[color:var(--text-muted)]">{mail.security ? SECURITY_NOTE : '聯絡人以客戶資料中的「聯絡 Email」為準。'}</span></span>
            </label>
          ) : (
            <p className="text-xs text-[color:var(--text-muted)]">這封信只給內部人員，不會寄給客戶。</p>
          )}
          <FormField label="其他收件人" hint="可輸入多筆 Email，一行一筆 Email。" error={error || undefined}>
            <Textarea value={text} onChange={(e) => setText(e.target.value)} rows={4} className="font-mono" placeholder={'audit@bank.example\nops-custody@bank.example'} />
          </FormField>
          <PasswordField value={password} onChange={setPassword} error={passwordError || undefined} onEnter={() => { if (!busy && !unchanged) void save() }} />
        </div>
        <DialogFooter>
          <Button size="lg" variant="outline" onClick={() => onOpenChange(false)} disabled={busy}>取消</Button>
          <Button size="lg" onClick={save} disabled={busy || unchanged || !password}>{busy ? '處理中…' : '儲存'}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}

function EditContentDialog({ open, onOpenChange, session, mail }: { open: boolean; onOpenChange: (o: boolean) => void; session: AdminSession; mail: MailNotification }) {
  const [subject, setSubject] = useState('')
  const [body, setBody] = useState('')
  const [preview, setPreview] = useState(false)
  const [error, setError] = useState('')
  const [password, setPassword] = useState('')
  const [passwordError, setPasswordError] = useState('')
  const [busy, setBusy] = useState(false)
  const subjectRef = useRef<HTMLInputElement>(null)
  const bodyRef = useRef<HTMLTextAreaElement>(null)
  // 代入欄位插在最後點過的那一欄；兩欄都還沒點過（剛開啟、剛從預覽回來）就接在內文最後
  const target = useRef<'subject' | 'body' | null>(null)
  useOnOpen(open, () => { setSubject(mail.subject); setBody(mail.body); setPreview(false); setError(''); setPassword(''); setPasswordError(''); setBusy(false); target.current = null })
  const unchanged = subject.trim() === mail.subject && body === mail.body
  const notice = securityNotice(mail.id)

  function insert(key: string) {
    const token = `{{${key}}}`
    if (!target.current) { setBody((b) => b + token); return }
    const [el, value, setValue] = target.current === 'subject' ? [subjectRef.current, subject, setSubject] as const : [bodyRef.current, body, setBody] as const
    if (!el) return
    const start = el.selectionStart ?? value.length
    const end = el.selectionEnd ?? value.length
    setValue(value.slice(0, start) + token + value.slice(end))
    requestAnimationFrame(() => { el.focus(); el.setSelectionRange(start + token.length, start + token.length) })
  }

  // 送出並驗密碼；成功就關閉。密碼錯、鎖定等訊息顯示在密碼欄
  async function submit(action: () => Promise<void>, done: string, fallback: string) {
    setBusy(true)
    setPasswordError('')
    try {
      await action()
      toast.success(done)
      onOpenChange(false)
    } catch (e) {
      setPasswordError(e instanceof PasswordError ? e.message : fallback)
    } finally {
      setBusy(false)
      setPassword('')
    }
  }

  // 直接還原並儲存（預設內容在後端），完成就關閉，和「儲存」一樣
  function restore() {
    setError('')
    void submit(() => restoreMailDefault(session, mail.id, password), '已還原預設內容', '還原失敗，請稍後再試。')
  }

  function save() {
    setError('')
    if (!subject.trim()) { setError('主旨不可空白'); return }
    if (!body.trim()) { setError('內文不可空白'); return }
    const used = Array.from(`${subject}\n${body}`.matchAll(/\{\{\s*([^}]+?)\s*\}\}/g), (m) => m[1])
    const unknown = used.filter((k) => !mail.placeholders.includes(k))
    if (unknown.length) { setError(`含不支援的欄位：${Array.from(new Set(unknown)).map((k) => `{{${k}}}`).join('、')}`); return }
    void submit(() => updateMailNotification(session, mail.id, { subject: subject.trim(), body }, password), '已更新信件內容', '更新失敗，請稍後再試。')
  }

  return (
    <Dialog open={open} onOpenChange={(o) => { if (!busy) onOpenChange(o) }}>
      <DialogContent className="max-h-[calc(100dvh-3rem)] overflow-y-auto sm:max-w-2xl">
        <DialogHeader>
          <DialogTitle>編輯信件內容</DialogTitle>
          <DialogDescription className="sr-only">修改主旨與內文</DialogDescription>
        </DialogHeader>
        <div className="flex flex-col gap-4">
          <p className="text-[13px] text-[color:var(--text-secondary)]">{mail.name}・{mail.trigger}</p>
          <div className="flex flex-wrap items-center gap-1.5 text-xs text-[color:var(--text-secondary)]">
            <span>可代入的欄位（點一下插入游標處）：</span>
            {mail.placeholders.map((k) => (
              <button key={k} type="button" disabled={preview} onClick={() => insert(k)} className="rounded-full border bg-card px-2 py-0.5 font-mono text-[12px] text-foreground hover:bg-muted disabled:pointer-events-none disabled:opacity-50">{`{{${k}}}`}</button>
            ))}
          </div>
          {notice && <p className="text-xs text-[color:var(--text-muted)]">{securityNoticeNote(notice)}</p>}
          {preview ? (
            <div className="flex flex-col gap-3 rounded-lg border bg-[var(--surface-muted)] px-4 py-3">
              <MailPreview id={mail.id} subject={subject} body={body} />
            </div>
          ) : (
            <>
              <FormField label="主旨" required>
                <Input ref={subjectRef} value={subject} onChange={(e) => setSubject(e.target.value)} onFocus={() => { target.current = 'subject' }} />
              </FormField>
              <FormField label="內文" required error={error || undefined}>
                <Textarea ref={bodyRef} value={body} onChange={(e) => setBody(e.target.value)} onFocus={() => { target.current = 'body' }} rows={12} className="text-[13px] leading-relaxed md:text-[13px]" />
              </FormField>
            </>
          )}
          <PasswordField value={password} onChange={setPassword} error={passwordError || undefined} onEnter={() => { if (!busy && !unchanged) save() }} />
        </div>
        <DialogFooter className="sm:justify-between">
          <div className="flex gap-2">
            <Button size="lg" variant="outline" onClick={restore} disabled={busy || !password}>還原預設並儲存</Button>
            <Button size="lg" variant="outline" onClick={() => { setPreview((p) => !p); target.current = null }} disabled={busy}>{preview ? '回到編輯' : '預覽'}</Button>
          </div>
          <div className="flex gap-2">
            <Button size="lg" variant="outline" onClick={() => onOpenChange(false)} disabled={busy}>取消</Button>
            <Button size="lg" onClick={save} disabled={busy || unchanged || !password}>{busy ? '處理中…' : '儲存'}</Button>
          </div>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}

/** 停用或啟用一種通知信：停用後這種事件不再產生信，要再驗一次密碼。 */
function ToggleDialog({ open, onOpenChange, session, mail }: { open: boolean; onOpenChange: (o: boolean) => void; session: AdminSession; mail: MailNotification }) {
  const [password, setPassword] = useState('')
  const [error, setError] = useState('')
  const [busy, setBusy] = useState(false)
  useOnOpen(open, () => { setPassword(''); setError(''); setBusy(false) })
  const disabling = mail.enabled

  async function run() {
    setBusy(true)
    setError('')
    try {
      await updateMailNotification(session, mail.id, { enabled: !disabling }, password)
      toast.success(disabling ? '已停用這封通知' : '已啟用這封通知')
      onOpenChange(false)
    } catch (e) {
      setError(e instanceof PasswordError ? e.message : '更新失敗，請稍後再試。')
    } finally {
      setBusy(false)
      setPassword('')
    }
  }

  return (
    <Dialog open={open} onOpenChange={(o) => { if (!busy) onOpenChange(o) }}>
      <DialogContent className="sm:max-w-lg">
        <DialogHeader>
          <DialogTitle>{disabling ? '停用通知' : '啟用通知'}</DialogTitle>
          <DialogDescription className="sr-only">{disabling ? '停用這封通知信' : '啟用這封通知信'}</DialogDescription>
        </DialogHeader>
        <div className="flex flex-col gap-4">
          <p className="text-[13px] text-[color:var(--text-secondary)]">{mail.name}・{mail.trigger}</p>
          <p className="text-[13px] leading-relaxed">
            {disabling
              ? '停用後，發生這類事件時不會產生這封信，收件人也不會收到通知；已產生的信不受影響。'
              : '啟用後，之後發生這類事件時會產生這封信，寄給設定的收件人。'}
          </p>
          <PasswordField value={password} onChange={setPassword} error={error || undefined} autoFocus onEnter={() => { if (!busy) void run() }} />
        </div>
        <DialogFooter>
          <Button size="lg" variant="outline" onClick={() => onOpenChange(false)} disabled={busy}>取消</Button>
          <Button size="lg" variant={disabling ? 'danger' : 'default'} onClick={run} disabled={busy || !password}>{busy ? '處理中…' : disabling ? '停用' : '啟用'}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}
