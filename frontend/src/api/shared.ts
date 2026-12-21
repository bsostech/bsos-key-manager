/**
 * 兩種資料來源（mock、prod）共用的常數、純函式與型別。這裡不碰任何儲存或網路。
 */
import type { ActivationCode, AdminSession, ApiKey, Institution, InstitutionDisplayStatus } from '@/mock/types'

export const ACTIVATION_HOURS = 72
export const IDLE_TIMEOUT_MINUTES = 15
/** 冷卻期的預設值（小時）。prod 由後端的部署設定決定（custody.security.change-cooldown），畫面不要拿它算時間；mock 用它。 */
export const CHANGE_COOLDOWN_HOURS = 24
/**
 * 畫面上冷卻期的寫法，跟後端信裡的相同：48 小時以上的整天數寫「N 天」，其他寫「N 小時」。
 * prod 用客戶詳情的 changeCooldownHours（部署時實際的設定）；mock 沒有這個欄位，用預設值。
 */
export function changeCooldownLabel(institution?: { changeCooldownHours?: number }): string {
  const hours = institution?.changeCooldownHours ?? CHANGE_COOLDOWN_HOURS
  return hours >= 48 && hours % 24 === 0 ? `${hours / 24} 天` : `${hours} 小時`
}
/** 登入鎖定：從第一次失敗起 15 分鐘內失敗 5 次，鎖 15 分鐘，時間到自動解鎖。 */
export const LOCK_POLICY = { maxFailures: 5, windowMinutes: 15, lockMinutes: 15 }
/** 救援信封：備援碼信封裡備援碼（代替驗證器）的組數；密碼重設碼信封固定 1 組密碼重設碼。 */
export const RESCUE_BACKUP_COUNT = 8
/** 備援碼剩餘不到這個數量就提醒重新產生。 */
export const RESCUE_LOW_WATERMARK = 2

/** 紀錄查詢的筆數只數到這裡，超過顯示「超過 N 筆」（後端 custody.logs.max-count）。 */
export const LOG_COUNT_CAP = 10_000
/** 呼叫紀錄的關鍵字（不是完整請求編號時）只能在這麼多天內或指定客戶時用：「包含」比對用不到索引。 */
export const KEYWORD_RANGE_DAYS = 31
/** 完整的請求編號：req_ 加 14 個小寫英數，直接用索引找，不受上面的限制。 */
export const isRequestId = (kw: string) => /^req_[0-9a-z]{14}$/i.test(kw.trim())

/** 密碼規則（畫面上先列出，不要送出才報錯）。 */
export const PASSWORD_RULES = ['至少 12 碼', '同時包含英文字母與數字', '不可與目前密碼相同']
export function passwordProblems(next: string, current: string): string[] {
  const out: string[] = []
  if (next.length < 12) out.push('至少 12 碼')
  if (!/[A-Za-z]/.test(next) || !/\d/.test(next)) out.push('同時包含英文字母與數字')
  if (next === current) out.push('不可與目前密碼相同')
  return out
}

/** 密碼、驗證碼這類使用者可以修正的錯誤；訊息可以直接顯示在畫面上。 */
export class PasswordError extends Error {
  /** 錯的是再輸入的管理員密碼（後端 PASSWORD_INVALID），不是驗證碼、鎖定或其他原因。 */
  readonly passwordWrong: boolean
  constructor(message: string, passwordWrong = false) {
    super(message)
    this.passwordWrong = passwordWrong
  }
}

/** 明文只在產生當下回傳一次；之後只剩雜湊。 */
export interface RescueKit { backupCodes: string[]; resetCode: string; issuedAt: string }
export interface RescueStatus { issued: boolean; issuedAt?: string; remainingBackup: number; resetAvailable: boolean }

export type LoginFailure =
  /** message：後端給的說明（例如初始密碼已過期）；沒有就用畫面上固定的文字。 */
  | { ok: false; reason: 'invalid'; message?: string }
  | { ok: false; reason: 'locked'; lockedUntil: string }

export type LoginResult =
  | LoginFailure
  | { ok: true; next: 'verify' }
  | { ok: true; next: 'enroll'; secret: string; otpauth: string }

/** 第二道驗證用什麼：驗證器 6 位數，或備援碼信封裡的備援碼。 */
export type SecondFactor = 'totp' | 'backup-code'

export type CompleteLoginResult =
  | LoginFailure
  | { ok: true; next: 'new-password' }
  | { ok: true; session: AdminSession; rescueKit?: RescueKit }

export interface NewInstitutionInput {
  name: string
  taxId: string
  contactName: string
  contactEmail: string
  contactPhone?: string
  note?: string
  ipAllowlist: string[]
  /** 客戶端憑證（mTLS） */
  clientCert: { fingerprint: string; expiresAt: string; subject?: string }
}

export function nextInstitutionCode(list: Institution[]): string {
  const max = list.reduce((m, t) => Math.max(m, Number(t.code.replace('IN-', '')) || 0), 0)
  return `IN-${String(max + 1).padStart(4, '0')}`
}

/** 憑證指紋正規化：去掉冒號與空白、大寫；顯示時再加冒號。管理員貼上的內容由 lib/cert.ts 的 readCertInput 讀。 */
export function normalizeFingerprint(s: string): string {
  return s.replace(/[^0-9a-fA-F]/g, '').toUpperCase()
}
export function formatFingerprint(hex: string): string {
  return normalizeFingerprint(hex).match(/.{1,2}/g)?.join(':') ?? hex
}

/** 啟用碼目前狀態（過期判斷在讀取時做）。 */
export function activationStatus(code: ActivationCode): ActivationCode['status'] {
  if (code.status === 'pending' && code.expiresAt < new Date().toISOString()) return 'expired'
  return code.status
}

/**
 * 輪替後的舊 API Key 寬限期一過就失效：不管資料裡的狀態寫什麼，過了寬限到期時間就當成「已撤銷，寬限到期」。
 * 與後端一致（後端在讀取時換算，不改資料也沒有排程）；prod 回來的資料本來就是換算後的，這裡不會再改動。
 */
export function expireGraceKey(k: ApiKey, nowMs: number): ApiKey {
  // 剛好等於到期時間還算寬限中，跟後端 ApiKeyGrace 一致
  if (k.status !== 'grace' || !k.graceUntil || Date.parse(k.graceUntil) >= nowMs) return k
  return { ...k, status: 'revoked', revokedAt: k.graceUntil, revokedBy: 'system', graceUntil: undefined }
}

/**
 * 列表與客戶資料顯示的客戶狀態：停用分「客戶凍結」（客戶透過 API 自助凍結）與「已停用」（管理員停用）；
 * 未停用但客戶還沒以啟用碼換到第一把 API Key 的是「待啟用」。
 */
export function institutionDisplayStatus(institution: Institution, apiKeys: ApiKey[]): InstitutionDisplayStatus {
  if (institution.status === 'suspended') return institution.suspendedBy === 'institution' ? 'self-suspended' : 'suspended'
  return apiKeys.some((k) => k.institutionId === institution.id && (k.status === 'active' || k.status === 'grace')) ? 'active' : 'pending'
}

/** 每日系統檢查的一項（後端自己檢查，見 deploy/README.md「每日系統檢查」）：依項目不同有到期日、用量、時間偏差或說明。 */
export interface SystemHealthItem {
  key: string
  name: string
  level: 'ok' | 'warning' | 'critical'
  expiresAt?: string
  daysLeft?: number
  usedPercent?: number
  offsetSeconds?: number
  message?: string
}

/**
 * 通知信寄送狀態（後端查資料庫算的，跟每日系統檢查分開）：有信超過 5 分鐘沒寄出、或 24 小時內有寄送失敗是 warning，
 * 有信超過 1 小時沒寄出是 critical。
 */
export interface MailDeliveryHealth {
  level: 'ok' | 'warning' | 'critical'
  /** 還沒寄出的收件人數 */
  pending: number
  /** 最舊一封還沒寄出的信產生的時間 */
  oldestPendingAt: string | null
  /** 最近 24 小時寄送失敗的收件人數 */
  failedLast24h: number
  /** 有信超過 5 分鐘還沒寄出（門檻在後端；提示文字與連到寄送紀錄時預帶的狀態看它） */
  overdue: boolean
}

/**
 * 系統檢查結果。status：最嚴重的等級；stale 是最近一次檢查超過 2 天前。
 * checkedAt 是最近一次跑完的時間；服務啟動後還沒跑完第一次時是 null（status 是 stale，平常在開始接請求之前就跑完了）。
 */
export interface SystemHealth {
  status: 'ok' | 'warning' | 'critical' | 'stale'
  checkedAt: string | null
  items: SystemHealthItem[]
  /** 通知信寄送狀態，不影響 status；寄信功能關閉時是 null。 */
  mailDelivery?: MailDeliveryHealth | null
}
