import { useMemo, useState } from 'react'
import { ArrowRight, CheckCircle, WarningCircle } from '@phosphor-icons/react'
import { Button } from '@/components/ui/button'
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog'
import { Input } from '@/components/ui/input'
import { Badge } from '@/components/shared/Badge'
import { Field, FieldGrid, Section } from '@/components/shared/Detail'
import { fmtDateTime, isValidEmail } from '@/lib/format'
import { MAIL_SENDING_OFF_DETAIL, type DeliveriesPreset } from '@/lib/mail'
import { useOnOpen } from '@/lib/use-on-open'
import { cn } from '@/lib/utils'
import { PasswordError, sendTestMail, useStore } from '@/api'
import type { AdminSession, MailSmtpConfig } from '@/mock/types'

const SECURITY = { starttls: 'STARTTLS', tls: 'TLS', none: '不加密' }
const CERTIFICATE = { system: '系統內建的 CA', 'ca-file': '系統內建的 CA 與自訂 CA', 'skip-verify': '不驗證', none: '' }
/** 失敗只看近 7 天的，跟表格的「近 7 天寄送失敗」一致；更早的已經不代表現況。 */
const FAILED_WITHIN_MS = 7 * 86_400_000
const ERROR_SHOWN = 120

/** 最近一次寄出與失敗：prod 由後端給；示範模式由寄送紀錄算。 */
function useSmtp(): MailSmtpConfig | undefined {
  const { mailSmtp, mailDeliveries } = useStore()
  return useMemo(() => {
    if (!mailSmtp || mailSmtp.lastSentAt || mailSmtp.lastFailedAt || !mailDeliveries.length) return mailSmtp
    const lastSent = mailDeliveries.filter((d) => d.sentAt).sort((a, b) => b.sentAt!.localeCompare(a.sentAt!))[0]
    const lastFailed = mailDeliveries.filter((d) => d.failedAt).sort((a, b) => b.failedAt!.localeCompare(a.failedAt!))[0]
    return { ...mailSmtp, lastSentAt: lastSent?.sentAt, lastFailedAt: lastFailed?.failedAt, lastError: lastFailed?.lastError }
  }, [mailSmtp, mailDeliveries])
}

/**
 * 「郵件通知管理」的寄信設定：目前生效的 SMTP 設定（唯讀，部署設定決定）、最近寄送，以及寄測試信。
 * 版型同其他詳情彈窗（Section 卡片、標籤在上）。測試信的結果直接顯示在彈窗裡，可以對照上面的設定；寄信功能未開啟時只說明怎麼開。
 */
export function MailSettingsDialog({ open, onOpenChange, session, onViewDeliveries }: {
  open: boolean
  onOpenChange: (o: boolean) => void
  session: AdminSession
  onViewDeliveries: (preset?: DeliveriesPreset) => void
}) {
  const { mailSendingEnabled } = useStore()
  const smtp = useSmtp()
  const [email, setEmail] = useState('')
  const [sending, setSending] = useState(false)
  const [result, setResult] = useState<{ ok: boolean; text: string } | null>(null)
  useOnOpen(open, () => { setResult(null); setSending(false) })

  const on = mailSendingEnabled && !!smtp
  const recentFailure = smtp?.lastFailedAt && Date.now() - Date.parse(smtp.lastFailedAt) <= FAILED_WITHIN_MS ? smtp : null
  const shortError = (e?: string) => (e && e.length > ERROR_SHOWN ? `${e.slice(0, ERROR_SHOWN)}…` : e)

  async function send() {
    const to = email.trim()
    if (!isValidEmail(to)) { setResult({ ok: false, text: '收件信箱格式不正確。' }); return }
    setSending(true)
    setResult(null)
    try {
      await sendTestMail(session, to)
      setResult({ ok: true, text: `已寄出到 ${to}，請到信箱確認（也看一下垃圾郵件匣）。` })
    } catch (e) {
      setResult({ ok: false, text: e instanceof PasswordError ? e.message : '寄送失敗，請稍後再試。' })
    } finally {
      setSending(false)
    }
  }

  function viewDeliveries() {
    onOpenChange(false)
    onViewDeliveries(recentFailure ? { status: 'failed' } : undefined)
  }

  return (
    <Dialog open={open} onOpenChange={(o) => { if (!sending) onOpenChange(o) }}>
      <DialogContent className={cn('max-h-[calc(100dvh-3rem)] overflow-y-auto', on ? 'sm:max-w-2xl' : 'sm:max-w-lg')}>
        <DialogHeader>
          <DialogTitle>寄信設定</DialogTitle>
          <DialogDescription className="sr-only">目前的寄信設定、最近寄送狀況與寄測試信</DialogDescription>
        </DialogHeader>
        {!on ? (
          <p className="text-[13px] leading-relaxed text-[color:var(--text-secondary)]">{MAIL_SENDING_OFF_DETAIL}</p>
        ) : (
          <div className="flex flex-col gap-4">
            <Section title="伺服器資訊">
              <div className="flex flex-col gap-3">
                <FieldGrid cols={2}>
                  <Field label="SMTP 伺服器"><span className="font-mono text-[12px] break-all">{smtp.host}:{smtp.port}</span></Field>
                  <Field label="加密方式">
                    {smtp.security === 'none' ? <span className="text-[color:var(--warning-text)]">不加密</span> : SECURITY[smtp.security]}
                  </Field>
                  <Field label="認證帳號">
                    {smtp.username
                      ? <><span className="font-mono text-[12px] break-all">{smtp.username}</span><span className="ml-2 text-[color:var(--text-secondary)]">（密碼已設定）</span></>
                      : <span className="text-[color:var(--text-secondary)]">不認證</span>}
                  </Field>
                  {smtp.security !== 'none' && (
                    <Field label="憑證驗證">
                      {CERTIFICATE[smtp.certificate]}
                      {smtp.certificate === 'skip-verify' && <Badge tone="warning" className="ml-2">有風險</Badge>}
                    </Field>
                  )}
                  <Field label="寄件人" span>{smtp.from}</Field>
                </FieldGrid>
                <p className="text-xs text-[color:var(--text-muted)]">由維運人員在部署設定中設定，後台無法修改。</p>
              </div>
            </Section>

            <Section title="最近寄送" actions={<Button size="sm" variant="outline" onClick={viewDeliveries}>查看寄送紀錄 <ArrowRight /></Button>}>
              <FieldGrid cols={2}>
                <Field label="最近一次寄出">{smtp.lastSentAt ? fmtDateTime(smtp.lastSentAt) : <span className="text-[color:var(--text-muted)]">尚未寄出過</span>}</Field>
                <Field label="近 7 天寄送失敗" span>
                  {recentFailure
                    ? <span title={recentFailure.lastError}>{fmtDateTime(recentFailure.lastFailedAt)}：<span className="text-[color:var(--danger-text)]">{shortError(recentFailure.lastError)}</span></span>
                    : <span className="text-[color:var(--text-muted)]">無</span>}
                </Field>
              </FieldGrid>
            </Section>

            <Section title="寄測試信">
              <div className="flex flex-col gap-2">
                <div className="flex gap-2">
                  <Input
                    type="email"
                    aria-label="測試信的收件信箱"
                    value={email}
                    onChange={(e) => { setEmail(e.target.value); setResult(null) }}
                    onKeyDown={(e) => { if (e.key === 'Enter' && !sending && email.trim()) void send() }}
                    placeholder="輸入收件信箱"
                    className="flex-1 font-mono"
                  />
                  <Button size="lg" onClick={send} disabled={sending || !email.trim()}>{sending ? '寄送中…' : '寄出'}</Button>
                </div>
                {result && (
                  <p role={result.ok ? 'status' : 'alert'} className={cn('flex items-start gap-1.5 text-[13px]', result.ok ? 'text-[color:var(--success-text)]' : 'text-[color:var(--danger-text)]')}>
                    {result.ok ? <CheckCircle size={16} weight="fill" className="mt-0.5 shrink-0" /> : <WarningCircle size={16} weight="fill" className="mt-0.5 shrink-0" />}
                    <span className="break-words">{result.text}</span>
                  </p>
                )}
                <p className="text-xs text-[color:var(--text-muted)]">內容固定、不含客戶資料，不會出現在寄送紀錄。</p>
              </div>
            </Section>
          </div>
        )}
        <DialogFooter>
          <Button size="lg" variant="outline" onClick={() => onOpenChange(false)} disabled={sending}>關閉</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}
