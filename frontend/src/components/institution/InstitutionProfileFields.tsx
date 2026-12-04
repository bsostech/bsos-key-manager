import { Input } from '@/components/ui/input'
import { FormField } from '@/components/shared/Detail'
import { PHONE_HINT, type Profile, type ProfileField } from '@/lib/institution-profile'
import type { Reveal } from '@/lib/use-reveal'

/**
 * 新增客戶與編輯客戶共用的五個基本資料欄位（公司名稱、統一編號、聯絡人、聯絡 Email、聯絡電話），
 * 回傳一組欄位，由對話框自己的格線排版；備註留在各對話框。problems 由對話框算好傳進來，送出時用的是同一份。
 */
export function InstitutionProfileFields({ draft, onChange, reveal, problems }: {
  draft: Profile
  onChange: (patch: Partial<Profile>) => void
  reveal: Reveal<ProfileField>
  problems: Partial<Record<ProfileField, string>>
}) {
  const error = (field: ProfileField) => (reveal.shown(field) ? problems[field] : undefined)
  const bind = (field: ProfileField) => ({ value: draft[field], onBlur: reveal.leave(field), onFocus: reveal.enter(field, problems[field]), 'aria-invalid': !!error(field) })

  return (
    <>
      <FormField label="公司名稱" required error={error('name')} className="col-span-2">
        <Input {...bind('name')} onChange={(e) => onChange({ name: e.target.value })} placeholder="例：○○股份有限公司" />
      </FormField>
      <FormField label="統一編號" required error={error('taxId')}>
        <Input {...bind('taxId')} onChange={(e) => onChange({ taxId: e.target.value.replace(/\D/g, '').slice(0, 8) })} inputMode="numeric" placeholder="8 碼數字" />
      </FormField>
      <FormField label="聯絡人" required error={error('contactName')}>
        <Input {...bind('contactName')} onChange={(e) => onChange({ contactName: e.target.value })} />
      </FormField>
      <FormField label="聯絡 Email" required error={error('contactEmail')}>
        <Input type="email" {...bind('contactEmail')} onChange={(e) => onChange({ contactEmail: e.target.value })} />
      </FormField>
      <FormField label="聯絡電話" hint={PHONE_HINT} error={error('contactPhone')}>
        <Input {...bind('contactPhone')} onChange={(e) => onChange({ contactPhone: e.target.value })} />
      </FormField>
    </>
  )
}
