import { useEffect, useRef, useState } from 'react'
import { toast } from 'sonner'
import { Button } from '@/components/ui/button'
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog'
import { Input } from '@/components/ui/input'
import { Textarea } from '@/components/ui/textarea'
import { Field, FieldGrid, FormField, Steps } from '@/components/shared/Detail'
import { Mono } from '@/components/shared/CopyButton'
import { SecretReveal } from '@/components/shared/SecretReveal'
import { cleanProfile, EMPTY_PROFILE, profileProblems, type Profile, type ProfileField } from '@/lib/institution-profile'
import { ipListProblem, parseIpList } from '@/lib/ip-list'
import { focusFirstInvalid, useReveal } from '@/lib/use-reveal'
import { ACTIVATION_HOURS, createInstitution, formatFingerprint, nextInstitutionCode, PasswordError, type NewInstitutionInput } from '@/api'
import { useStore } from '@/api'
import type { AdminSession } from '@/mock/types'
import { checkCert, ClientCertFields, EMPTY_CERT, type CertDraft, type CertField } from './ClientCertFields'
import { DeliveryChecklist } from './InstitutionDialogs'
import { InstitutionProfileFields } from './InstitutionProfileFields'

const STEPS = ['基本資料', '確認建立', '簽名地址', '交付啟用碼']

type Form = Profile & { ipText: string }

const EMPTY: Form = { ...EMPTY_PROFILE, ipText: '' }

export function NewInstitutionDialog({ open, onOpenChange, session, onCreated }: {
  open: boolean
  onOpenChange: (open: boolean) => void
  session: AdminSession
  onCreated: (institutionId: string) => void
}) {
  const { institutions } = useStore()
  const [step, setStep] = useState(0)
  const [form, setForm] = useState<Form>(EMPTY)
  const [cert, setCert] = useState<CertDraft>(EMPTY_CERT)
  const reveal = useReveal<ProfileField | CertField | 'ipText'>(open)
  const fieldsRef = useRef<HTMLDivElement>(null)
  /** 按下一步當下通過檢查的那一份資料；確認建立那一步顯示的、最後送出的都是它，不再讀表單 */
  const [checked, setChecked] = useState<NewInstitutionInput | null>(null)
  const [busy, setBusy] = useState(false)
  const [result, setResult] = useState<{ institutionId: string; code: string; address: string; activationCode: string; expiresAt: string } | null>(null)
  const [acknowledged, setAcknowledged] = useState(false)

  useEffect(() => {
    if (open) {
      setStep(0); setForm(EMPTY); setCert(EMPTY_CERT); setChecked(null); setBusy(false); setResult(null); setAcknowledged(false)
    }
  }, [open])

  const set = (patch: Partial<Form>) => setForm((f) => ({ ...f, ...patch }))
  const code = nextInstitutionCode(institutions)
  const profile = cleanProfile(form)
  const problems = profileProblems(profile, institutions.map((t) => t.taxId))
  const ipList = parseIpList(form.ipText)
  const ipProblem = ipListProblem(ipList)

  async function next() {
    reveal.all()
    const clientCert = await checkCert(cert)
    if (Object.keys(problems).length || ipProblem || !clientCert) { focusFirstInvalid(fieldsRef.current); return }
    setChecked({ ...profile, ipAllowlist: ipList.ips, clientCert })
    setStep(1)
  }

  /** 向 HSM 產生私鑰與建立客戶是同一次操作：HSM 沒有回應就整個沒建立，不會留下半成品。 */
  async function create() {
    if (!checked) return
    setBusy(true)
    try {
      const r = await createInstitution(session, checked)
      setResult({ institutionId: r.institution.id, code: r.institution.code, address: r.address.address, activationCode: r.activationCode, expiresAt: r.expiresAt })
      setStep(2)
    } catch (e) {
      // 真後端會說明原因（欄位不合、統一編號或憑證已登記在別家、HSM 沒有回應）；mock 說明前兩種，HSM 沒有回應丟的是一般錯誤
      toast.error(e instanceof PasswordError ? e.message : 'HSM 暫時無法回應，客戶尚未建立，請稍後重試。')
    } finally {
      setBusy(false)
    }
  }

  function close() {
    onOpenChange(false)
    if (result) onCreated(result.institutionId)
  }

  return (
    <Dialog open={open} onOpenChange={(o) => { if (!o && step >= 2 && !acknowledged) return; if (!o) close(); else onOpenChange(o) }}>
      <DialogContent className="max-h-[calc(100dvh-3rem)] overflow-y-auto sm:max-w-2xl" showCloseButton={step < 2}>
        <DialogHeader>
          <DialogTitle>新增客戶</DialogTitle>
          <DialogDescription className="sr-only">依步驟建立客戶</DialogDescription>
          <Steps steps={STEPS} current={step} />
        </DialogHeader>

        {step === 0 && (
          <div ref={fieldsRef} className="grid grid-cols-2 gap-4">
            <InstitutionProfileFields draft={form} onChange={set} reveal={reveal} problems={problems} />
            <ClientCertFields label="客戶端憑證" purpose="之後所有 API 連線都必須用這張憑證。" draft={cert} onChange={setCert} reveal={reveal} />
            <FormField label="允許連入的來源 IP" hint="客戶提供的對外 IP，一行一筆，可填 IPv4 或 CIDR；留空表示不檢查來源 IP，之後可在客戶資料中修改。" error={reveal.shown('ipText') ? ipProblem : undefined} className="col-span-2">
              <Textarea value={form.ipText} onChange={(e) => set({ ipText: e.target.value })} onBlur={reveal.leave('ipText')} onFocus={reveal.enter('ipText', ipProblem)} aria-invalid={reveal.shown('ipText') && !!ipProblem} rows={2} placeholder={'203.0.113.10\n198.51.100.0/28'} className="font-mono" />
            </FormField>
            <FormField label="備註" error={reveal.shown('note') ? problems.note : undefined} className="col-span-2">
              <Input value={form.note} onChange={(e) => set({ note: e.target.value })} onBlur={reveal.leave('note')} onFocus={reveal.enter('note', problems.note)} aria-invalid={reveal.shown('note') && !!problems.note} placeholder="例：串接系統名稱、專案代號" />
            </FormField>
          </div>
        )}

        {step === 1 && checked && (
          <div className="flex flex-col gap-4">
            <p className="text-[13px] leading-relaxed text-[color:var(--text-secondary)]">請確認以下資料。按下建立後，會在 HSM 內為這家客戶產生一把獨立的簽名私鑰（私鑰只存在 HSM，平台只登記地址，簽名地址會在建立完成後顯示），並產生一組一次性啟用碼，交給客戶自行換取 API Key；API Key 明文只有客戶看得到。</p>
            <div className="rounded-lg border px-4 py-3">
              <FieldGrid cols={2}>
                <Field label="客戶編號">{code}</Field>
                <Field label="公司名稱">{checked.name}</Field>
                <Field label="統一編號">{checked.taxId}</Field>
                <Field label="聯絡人">{checked.contactName}</Field>
                <Field label="聯絡 Email" span>{checked.contactEmail}</Field>
                <Field label="客戶端憑證指紋" span><Mono value={formatFingerprint(checked.clientCert.fingerprint)} short={`${formatFingerprint(checked.clientCert.fingerprint).slice(0, 23)}…`} /></Field>
                {checked.clientCert.subject && <Field label="憑證主體" span><code className="font-mono text-[12px] break-all">{checked.clientCert.subject}</code></Field>}
                <Field label="憑證到期日">{checked.clientCert.expiresAt}</Field>
                <Field label="允許連入的來源 IP">{checked.ipAllowlist.length ? checked.ipAllowlist.join('、') : '不檢查來源 IP'}</Field>
              </FieldGrid>
            </div>
          </div>
        )}

        {step === 2 && result && (
          <div className="flex flex-col gap-4">
            <p className="text-[13px] leading-relaxed text-[color:var(--text-secondary)]">
              客戶 <span className="font-medium text-foreground">{result.code}</span> 已建立，並已在 HSM 為這家客戶產生一把獨立的簽名私鑰。私鑰只存在 HSM，平台只登記地址；每個客戶一個地址，之後若需要更換，可在客戶資料中「變更地址」。
            </p>
            <div className="flex flex-col gap-2 rounded-lg border bg-[var(--surface-muted)] px-4 py-3">
              <p className="text-[13px] text-foreground">簽名地址：</p>
              <Mono value={result.address} className="text-foreground" />
            </div>
            <p className="text-[13px] leading-relaxed text-[color:var(--text-secondary)]">下一步會顯示一次性啟用碼，請在這個視窗內完成交付。</p>
          </div>
        )}

        {step === 3 && result && (
          <div className="flex flex-col gap-4">
            <p className="text-[13px] leading-relaxed text-[color:var(--text-secondary)]">
              以下啟用碼交給客戶的技術聯絡人，由客戶以 <code className="font-mono text-[12px]">POST /v1/activate</code> 換取 API Key；{ACTIVATION_HOURS} 小時內有效，只能用一次。
            </p>
            <DeliveryChecklist expiresAt={result.expiresAt} onAcknowledgedChange={setAcknowledged} />
            <SecretReveal secret={result.activationCode} warning="啟用碼只會顯示這一次。若客戶回報啟用碼已被使用，表示有人搶先啟用，請立即重新產生。" />
          </div>
        )}

        <DialogFooter>
          {step === 0 && (
            <>
              <Button size="lg" variant="outline" onClick={close}>取消</Button>
              <Button size="lg" onClick={() => { void next() }}>下一步</Button>
            </>
          )}
          {step === 1 && (
            <>
              <Button size="lg" variant="outline" onClick={() => setStep(0)} disabled={busy}>上一步</Button>
              <Button size="lg" onClick={create} disabled={busy}>{busy ? '建立中…' : '建立客戶並產生啟用碼'}</Button>
            </>
          )}
          {step === 2 && <Button size="lg" onClick={() => setStep(3)}>下一步</Button>}
          {step === 3 && <Button size="lg" onClick={close} disabled={!acknowledged}>完成</Button>}
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}
