/** 識別碼、API Key 與啟用碼產生（瀏覽器端模擬；正式系統由後端產生）。 */
const ALPHABET = '0123456789abcdefghjkmnpqrstvwxyz'
/** 啟用碼字元集：去掉 0／O、1／I，避免口述或抄寫時混淆。 */
const CODE_ALPHABET = 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789'

function randomFrom(alphabet: string, len: number): string {
  const bytes = new Uint8Array(len)
  crypto.getRandomValues(bytes)
  let out = ''
  for (const b of bytes) out += alphabet[b % alphabet.length]
  return out
}

export const randomString = (len: number) => randomFrom(ALPHABET, len)

export function randomHex(bytes: number): `0x${string}` {
  const arr = new Uint8Array(bytes)
  crypto.getRandomValues(arr)
  return `0x${Array.from(arr, (b) => b.toString(16).padStart(2, '0')).join('')}`
}

export const newId = (prefix: string, len = 14) => `${prefix}_${randomString(len)}`

/** API Key 明文格式：ak_live_ 前綴＋40 碼；只在換取或輪替當下回傳一次。 */
export const API_KEY_PREFIX = 'ak_live_'
export const newApiKeySecret = () => `${API_KEY_PREFIX}${randomString(40)}`

/** 遮罩顯示：前綴＋頭 4 碼…尾 4 碼，足以辨識但無法使用。 */
export const keyHint = (secret: string) => `${secret.slice(0, API_KEY_PREFIX.length + 4)}…${secret.slice(-4)}`

/** 一次性啟用碼：ACT-XXXX-XXXX-XXXX-XXXX。 */
export function newActivationCode(): string {
  return `ACT-${[0, 1, 2, 3].map(() => randomFrom(CODE_ALPHABET, 4)).join('-')}`
}
export const activationHint = (code: string) => `${code.slice(0, 8)}…${code.slice(-4)}`
/** 呼叫紀錄裡的啟用碼只留最後 4 碼（ACT-…XXXX）；去掉前後空白後不到 4 碼或不是字串就整個遮掉。 */
export function maskActivationCode(code: unknown): string {
  const trimmed = typeof code === 'string' ? code.trim() : ''
  return trimmed.length >= 4 ? `ACT-…${trimmed.slice(-4)}` : '…'
}
/** 啟用請求寫進呼叫紀錄的本文，跟後端一致：只留啟用碼（遮過）與統一編號（不是 8 位數字就換成「…」），其他欄位不記。 */
export function maskedActivationRequest(body: Record<string, unknown>): Record<string, unknown> {
  const masked: Record<string, unknown> = {}
  if ('activationCode' in body) masked.activationCode = maskActivationCode(body.activationCode)
  if ('taxId' in body) masked.taxId = typeof body.taxId === 'string' && /^[0-9]{8}$/.test(body.taxId.trim()) ? body.taxId.trim() : '…'
  return masked
}
/** 呼叫紀錄裡整個欄位都不留時的字樣，與後端 CallLogMask 相同。 */
export const LOG_MASKED = '（已遮罩）'
/** 任何文字裡的 API Key 與啟用碼明文（填錯位置）都遮掉，網址裡編碼過的也算，規則與後端 CallLogMask.secrets 相同。 */
export function maskSecrets(text: string): string {
  return text
    .replaceAll('\0', '␀') // 與後端相同：NUL 字元換成看得見的字，一個換一個
    .replace(/(ak(?:_|%(?:25)*5[Ff])live(?:_|%(?:25)*5[Ff])[0-9A-Za-z]{4})[0-9A-Za-z]+/g, '$1…')
    .replace(/(?:(?<![0-9A-Za-z])|(?<=\\[nrtbf])|(?<=\\u[0-9a-f]{4})|(?<=%(?:25){0,3}[0-9a-f]{2}))ACT(?:(?:-|%(?:25)*2D)[A-HJ-NP-Z2-9]{4}){4}(?![0-9A-Za-z])/gi, 'ACT-…')
}
/** 待生效變更的說明：移除簽核鎖位址時附的備註（常是人名）不進呼叫紀錄。 */
export function maskChangeSummary(kind: string, summary: string): string {
  const note = kind === 'sign-lock-key-remove' ? summary.indexOf('（') : -1
  return note < 0 ? summary : summary.slice(0, note) + LOG_MASKED
}
/** 比對前正規化：去空白、轉大寫，容忍抄寫時的大小寫。 */
export const normalizeActivationCode = (s: string) => s.replace(/\s+/g, '').toUpperCase()

/** 救援信封：備援碼信封的備援碼 XXXX-XXXX；密碼重設碼信封的密碼重設碼 RST-XXXXX-XXXXX-XXXXX-XXXXX。 */
export const newBackupCode = () => `${randomFrom(CODE_ALPHABET, 4)}-${randomFrom(CODE_ALPHABET, 4)}`
export const newResetCode = () => `RST-${[0, 1, 2, 3].map(() => randomFrom(CODE_ALPHABET, 5)).join('-')}`
/** 比對前正規化：去掉連字號與空白、轉大寫，容忍抄寫時的差異。 */
export const normalizeRescueCode = (s: string) => s.replace(/[^0-9A-Za-z]/g, '').toUpperCase()

export async function sha256Hex(input: string): Promise<string> {
  const buf = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(input))
  return Array.from(new Uint8Array(buf), (b) => b.toString(16).padStart(2, '0')).join('')
}

export const sleep = (ms: number) => new Promise((r) => setTimeout(r, ms))
