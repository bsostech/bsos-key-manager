import { useEffect, useState, type Dispatch, type SetStateAction } from 'react'
import { Input } from '@/components/ui/input'
import { Textarea } from '@/components/ui/textarea'
import { CopyButton } from '@/components/shared/CopyButton'
import { FormField } from '@/components/shared/Detail'
import { DAY, readCertInput, type CertInput } from '@/lib/cert'
import { todayTpe } from '@/lib/format'
import type { Reveal } from '@/lib/use-reveal'
import { formatFingerprint, type NewInstitutionInput } from '@/api'

/**
 * 新增客戶與更換憑證共用的憑證欄位。
 * filledFrom：到期日與主體是從哪一張憑證（指紋）帶入的。換成另一張憑證的指紋時，先前帶入的值清掉，由管理員自己填，
 * 免得把別張憑證的到期日送出去。
 * lastCert：憑證欄上一次讀到的是哪一張憑證。貼上憑證就帶入，蓋掉原本填的；同一張憑證接著重讀（多一個換行、從確認那一步回來）
 * 不再帶入，管理員改過的值不會被蓋掉。欄位清空或內容看不懂就歸零，之後再貼同一張也會重新帶入。
 */
export interface CertDraft { text: string; expiresOn: string; subject: string; filledFrom?: string; lastCert?: string }
/** 沒填時要等離開欄位或送出才提示的兩個必填欄位 */
export type CertField = 'certText' | 'expiresOn'
export const EMPTY_CERT: CertDraft = { text: '', expiresOn: '', subject: '' }

const UNREADABLE = '無法辨識：請貼上一張憑證的完整內容，或 64 碼的 SHA-256 指紋。'
const EMPTY = '請貼上客戶端憑證或 SHA-256 指紋'

/** 到期日填了卻不能登記的原因；可以登記回 undefined。貼上憑證帶入的日期也一樣檢查，已過期的憑證當場就看得到。 */
function expiryProblem(expiresOn: string): string | undefined {
  if (!DAY.test(expiresOn)) return '請填寫正確的日期，西元年四位數。'
  if (expiresOn < todayTpe()) return '憑證到期日不可早於今天；貼上的憑證若已過期，請客戶換發後再登記。'
  return undefined
}

/** 與後端相同的上限（字串長度） */
function subjectProblem(subject: string): string | undefined {
  return subject.trim().length > 500 ? '憑證主體最多 500 個字' : undefined
}

/** 送出前用目前的文字重新讀一次，不沿用畫面上的讀取結果；不能登記回 null（原因由欄位自己顯示）。 */
export async function checkCert(draft: CertDraft): Promise<NewInstitutionInput['clientCert'] | null> {
  const input = await readCertInput(draft.text)
  if (!input || !draft.expiresOn || expiryProblem(draft.expiresOn) || subjectProblem(draft.subject)) return null
  return { fingerprint: input.fingerprint, expiresAt: draft.expiresOn, subject: draft.subject.trim() }
}

export function ClientCertFields({ label, purpose, draft, onChange, reveal }: {
  label: string
  /** 接在欄位說明後面的一句用途 */
  purpose?: string
  draft: CertDraft
  onChange: Dispatch<SetStateAction<CertDraft>>
  reveal: Reveal<CertField>
}) {
  // 結果連同讀的是哪段文字一起存：文字改了，舊的結果就不顯示，也不會在新的結果之後才回來把它蓋掉
  const [reading, setReading] = useState<{ text: string; input: CertInput | null } | null>(null)
  useEffect(() => {
    const text = draft.text
    const forget = (d: CertDraft) => (d.text !== text || d.lastCert === undefined ? d : { ...d, lastCert: undefined })
    if (!text.trim()) { onChange(forget); return }
    let current = true
    void readCertInput(text).then((input) => {
      if (!current) return
      setReading({ text, input })
      // 看不懂的內容多半是還在改，已帶入的值先不動
      if (!input) { onChange(forget); return }
      onChange((d) => {
        if (d.text !== text) return d
        if (input.kind === 'certificate') {
          if (d.lastCert === input.fingerprint) return d
          return { ...d, expiresOn: input.expiresOn, subject: input.subject, filledFrom: input.fingerprint, lastCert: input.fingerprint }
        }
        const kept = forget(d)
        return kept.filledFrom && kept.filledFrom !== input.fingerprint ? { ...kept, expiresOn: '', subject: '', filledFrom: undefined } : kept
      })
    })
    return () => { current = false }
  }, [draft.text, onChange])

  // undefined：還沒貼或還在讀；null：看不懂
  const input = draft.text.trim() && reading?.text === draft.text ? reading.input : undefined
  // 填了卻不對的當場顯示；沒填的等離開欄位或送出才提示
  const textError = input === null ? UNREADABLE : !draft.text.trim() && reveal.shown('certText') ? EMPTY : undefined
  const expiryError = draft.expiresOn ? expiryProblem(draft.expiresOn) : reveal.shown('expiresOn') ? '請填寫憑證到期日' : undefined
  const subjectError = subjectProblem(draft.subject)
  const fingerprint = input ? formatFingerprint(input.fingerprint) : ''

  return (
    <div className="col-span-2 flex flex-col gap-4">
      <div className="flex flex-col gap-2">
        <FormField
          label={label}
          required
          hint={`可貼上憑證檔的完整內容（開頭的說明文字不用刪），或 64 碼的 SHA-256 指紋（有沒有冒號都可以）。${purpose ?? ''}`}
          error={textError}
        >
          <Textarea
            value={draft.text}
            onChange={(e) => { const text = e.target.value; onChange((d) => ({ ...d, text })) }}
            onBlur={reveal.leave('certText')}
            aria-invalid={!!textError}
            rows={4}
            // 固定高度：整份 easy-rsa 憑證檔有八十幾行、每行很長，隨內容長高長寬會把彈窗撐破
            className="field-sizing-fixed font-mono text-[12px] placeholder:font-sans md:text-[12px]"
            placeholder="憑證檔（.crt 或 .pem）的完整內容，或 64 碼的 SHA-256 指紋"
          />
        </FormField>
        {input && (
          <div className="flex items-start gap-2 rounded-lg bg-[var(--surface-muted)] px-3 py-2">
            <div className="flex min-w-0 flex-1 flex-col gap-0.5">
              <span className="text-xs text-[color:var(--text-muted)]">{input.kind === 'certificate' ? 'SHA-256 指紋（從憑證算出）' : 'SHA-256 指紋'}</span>
              {/* 每行 16 組，兩行剛好排完，不會在兩碼中間斷行 */}
              <code className="font-mono text-[12px]"><span className="block">{fingerprint.slice(0, 48)}</span><span className="block">{fingerprint.slice(48)}</span></code>
            </div>
            {/* 複製不帶冒號的 64 碼，與發憑證時印出的「後台登記的指紋」同一種寫法，可以直接比對 */}
            <CopyButton value={input.fingerprint} />
          </div>
        )}
      </div>
      <div className="grid grid-cols-2 gap-4">
        <FormField label="憑證到期日" required hint="台北日期；客戶列表的到期標示與到期提醒信都依這一天。" error={expiryError}>
          <Input type="date" max="9999-12-31" value={draft.expiresOn} onChange={(e) => { const expiresOn = e.target.value; onChange((d) => ({ ...d, expiresOn })) }} onBlur={reveal.leave('expiresOn')} aria-invalid={!!expiryError} />
        </FormField>
        <FormField label="憑證主體（選填）" error={subjectError}>
          <Input value={draft.subject} onChange={(e) => { const subject = e.target.value; onChange((d) => ({ ...d, subject })) }} aria-invalid={!!subjectError} placeholder="CN=…" />
        </FormField>
        {input?.kind === 'certificate' && draft.filledFrom === input.fingerprint && <p className="col-span-2 text-xs text-[color:var(--text-muted)]">到期日與憑證主體已從憑證帶入，需要時可以修改。</p>}
      </div>
    </div>
  )
}
