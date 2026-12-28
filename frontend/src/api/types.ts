/**
 * 畫面呼叫的後台操作。mock（瀏覽器裡的模擬後端）與 prod（真的後台 API）各實作一份，簽名必須一致，
 * 由 api/index.ts 的型別檢查保證。需要密碼的高風險操作，密碼錯誤丟 passwordWrong 為 true 的 PasswordError（訊息可直接顯示）。
 */
import type {
  CompleteLoginResult, LoginFailure, LoginResult, NewInstitutionInput, RescueKit, RescueStatus, SecondFactor, SystemHealth,
} from './shared'
import type { AdminSession, EndedChange, Institution, MailNotification, SigningAddress } from '@/mock/types'

/** usableFrom：重發的啟用碼要等冷卻期過了（或客戶提早同意）才能用；expiresAt 從那時起算。新增客戶時的啟用碼沒有這個欄位。 */
export interface ActivationIssued { activationCode: string; expiresAt: string; usableFrom?: string }

export interface AdminApi {
  /** 重新整理頁面後還原登入狀態；沒有就回 null。 */
  restoreSession(): Promise<AdminSession | null>
  login(username: string, password: string): Promise<LoginResult>
  startPasswordReset(username: string, resetCode: string): Promise<LoginFailure | { ok: true; next: 'verify' }>
  /** newPassword：首次綁定驗證器時一併設定自己的新密碼（只有 prod 需要）。 */
  completeLogin(code: string, factor?: SecondFactor, newPassword?: string): Promise<CompleteLoginResult>
  finishPasswordReset(next: string): Promise<AdminSession>
  /** 使用中定期呼叫，讓後端知道還在用（閒置 15 分鐘後端會登出）。mock 沒有後端，什麼都不做。 */
  keepAlive(): Promise<void>
  lockedUntil(): string | null
  logout(session: AdminSession, reason?: '使用者登出' | '閒置逾時' | '連續驗證失敗鎖定'): Promise<void>
  changePassword(session: AdminSession, current: string, next: string): Promise<void>

  /** 信封現況（已載入的資料；登入後與每次重新產生之後會更新）。 */
  rescueStatus(username: string): RescueStatus
  regenerateRescueKit(session: AdminSession, password: string, code: string, factor: SecondFactor): Promise<RescueKit>
  startMfaReset(session: AdminSession, password: string, code: string, factor: SecondFactor): Promise<{ secret: string; otpauth: string; via: string }>
  finishMfaReset(session: AdminSession, secret: string, code: string, via: string): Promise<RescueKit>

  createInstitution(session: AdminSession, input: NewInstitutionInput): Promise<{ institution: Institution; address: SigningAddress; activationCode: string; expiresAt: string }>
  /** 改了聯絡 Email 要帶 password（再驗一次密碼）；其他欄位不用。 */
  updateInstitution(session: AdminSession, id: string, patch: Pick<Institution, 'name' | 'taxId' | 'contactName' | 'contactEmail' | 'contactPhone' | 'note'>, password?: string): Promise<void>
  suspendInstitution(session: AdminSession, id: string, reason: string, password: string): Promise<void>
  resumeInstitution(session: AdminSession, id: string, password: string, reissue: boolean): Promise<ActivationIssued | null>
  changeAddress(session: AdminSession, institutionId: string, reason: string, password: string): Promise<{ previous: SigningAddress; next: SigningAddress }>
  replaceClientCert(session: AdminSession, institutionId: string, cert: { fingerprint: string; expiresAt: string; subject?: string }, password: string): Promise<void>
  regenerateActivationCode(session: AdminSession, institutionId: string, password: string): Promise<ActivationIssued>
  revokeApiKey(session: AdminSession, institutionId: string, keyId: string, password: string): Promise<void>
  updateIpAllowlist(session: AdminSession, institutionId: string, ips: string[], password: string): Promise<void>
  /** 取消冷卻期內、還沒生效的變更（換憑證、重發啟用碼、關閉簽核鎖、移除簽核鎖位址）。要再驗密碼。 */
  cancelPendingChange(session: AdminSession, institutionId: string, changeId: string, password: string): Promise<void>
  /** 已結束的變更（生效、取消、失敗），結束時間新的在前。只讀。 */
  listEndedChanges(institutionId: string): Promise<EndedChange[]>

  /** 新增簽核鎖位址：challenge 是綁定文字（lib/sign-lock.ts 的 bindingChallenge），signature 是持有人對它的 EIP-191 簽名。 */
  addSignLockKey(session: AdminSession, institutionId: string, input: { lockAddress: string; note?: string; challenge: string; signature: string }, password: string): Promise<void>
  removeSignLockKey(session: AdminSession, institutionId: string, keyId: string, password: string): Promise<void>
  /** 開啟或關閉簽核鎖；開啟時登記的每一個簽核鎖都要簽。 */
  updateSignLock(session: AdminSession, institutionId: string, input: { required: boolean }, password: string): Promise<void>

  /** 每日系統檢查的結果，後台頁首的提示列用。 */
  systemHealth(): Promise<SystemHealth>

  /** 啟用與否、收件人、主旨與內文都會影響通知送不送得到該收到的人，要再驗一次密碼。 */
  updateMailNotification(session: AdminSession, id: string, patch: Partial<Pick<MailNotification, 'enabled' | 'toInstitutionContact' | 'recipients' | 'subject' | 'body'>>, password: string): Promise<void>
  /** 主旨與內文還原成預設並儲存，啟用與否、收件人不動。要再驗一次密碼。 */
  restoreMailDefault(session: AdminSession, id: string, password: string): Promise<void>
  /** 寄一封固定內容的測試信；寄不出去丟 PasswordError（訊息可直接顯示）。寄信功能關閉時也是。 */
  sendTestMail(session: AdminSession, email: string): Promise<void>
}
