import { isValidEmail, isValidTaxId } from './format'

/**
 * 客戶基本資料的規則：新增客戶、編輯客戶兩個對話框與 mock 共用這一份。
 * 後端 InstitutionAdminService.validProfile 另有一份，長度上限相同（都以 JavaScript／Java 字串長度計），電話的正規表示式相同（`npm run check:phone` 會比對）。
 */
export interface Profile { name: string; taxId: string; contactName: string; contactEmail: string; contactPhone: string; note: string }
export type ProfileField = keyof Profile

export const EMPTY_PROFILE: Profile = { name: '', taxId: '', contactName: '', contactEmail: '', contactPhone: '', note: '' }

/**
 * 聯絡電話：去掉前後空白後 7 到 30 個字，只收半形數字、加號、減號、括號、空白（U+0020）與 #，其中數字至少 7 個。
 * 正規表示式與後端 InstitutionAdminService.PHONE 相同，改一邊要改另一邊（`npm run check:phone` 會比對，並用後端測試的同一組例子驗）；不用 \s（會收 tab、換行與全形空白）。
 * 兩邊去掉前後空白的範圍略有不同：JavaScript 的 trim() 另外去掉不換行空白（U+00A0）等，Java 的 strip() 不去。畫面送出的是這裡去過空白的值，後端一定收。
 */
export const PHONE = /^(?=(?:[^0-9]*[0-9]){7})[0-9+\-()# ]{7,30}$/
export const PHONE_HINT = '例：02-2345-6789 #123'

/** 每個欄位去掉前後空白；畫面檢查的與送出的都是這一份。沒填的選填欄位是空字串。 */
export function cleanProfile(p: Partial<Profile>): Profile {
  return {
    name: p.name?.trim() ?? '', taxId: p.taxId?.trim() ?? '', contactName: p.contactName?.trim() ?? '',
    contactEmail: p.contactEmail?.trim() ?? '', contactPhone: p.contactPhone?.trim() ?? '', note: p.note?.trim() ?? '',
  }
}

/** 每個欄位不能送出的原因，依欄位順序；可以送出的欄位不出現。takenTaxIds：已被其他客戶使用的統一編號。 */
export function profileProblems(p: Profile, takenTaxIds: readonly string[]): Partial<Record<ProfileField, string>> {
  const out: Partial<Record<ProfileField, string>> = {}
  if (!p.name) out.name = '請填寫公司名稱'
  else if (p.name.length > 200) out.name = '公司名稱最多 200 個字'
  if (!isValidTaxId(p.taxId)) out.taxId = '統一編號需為 8 碼數字且通過檢核'
  else if (takenTaxIds.includes(p.taxId)) out.taxId = '此統一編號已有客戶'
  if (!p.contactName) out.contactName = '請填寫聯絡人'
  else if (p.contactName.length > 100) out.contactName = '聯絡人最多 100 個字'
  if (!isValidEmail(p.contactEmail)) out.contactEmail = '請填寫正確的 Email'
  else if (/[^\x00-\x7f]/.test(p.contactEmail)) out.contactEmail = 'Email 只收半形字元'
  else if (p.contactEmail.length > 254) out.contactEmail = 'Email 最多 254 個字'
  if (p.contactPhone && !PHONE.test(p.contactPhone)) out.contactPhone = '格式不符，例：02-2345-6789 #123'
  if (p.note.length > 1000) out.note = '備註最多 1000 個字'
  // 與後端相同：資料庫的文字欄位存不了 NUL 字元
  if (p.name.includes('\0')) out.name = '公司名稱不可含 NUL 字元'
  if (p.contactName.includes('\0')) out.contactName = '聯絡人不可含 NUL 字元'
  if (p.contactEmail.includes('\0')) out.contactEmail = 'Email 不可含 NUL 字元'
  if (p.note.includes('\0')) out.note = '備註不可含 NUL 字元'
  return out
}
