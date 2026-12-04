/**
 * 登入、工作階段、救援信封、驗證器、密碼：呼叫後台 API。
 * 驗證器密鑰、備援碼、密碼重設碼與鎖定狀態都在後端，這裡不存任何祕密。
 */
import { PasswordError, type CompleteLoginResult, type LoginFailure, type LoginResult, type RescueKit, type RescueStatus, type SecondFactor } from '../shared'
import type { AdminApi } from '../types'
import type { AdminSession } from '@/mock/types'
import { ApiError, currentLock, markLogin, request } from './http'

type Auth = Pick<AdminApi, 'restoreSession' | 'login' | 'startPasswordReset' | 'completeLogin' | 'finishPasswordReset' | 'keepAlive' | 'lockedUntil' | 'logout' | 'changePassword'
  | 'rescueStatus' | 'regenerateRescueKit' | 'startMfaReset' | 'finishMfaReset'>

interface KitJson { backupCodes: string[]; resetCode: string; issuedAt: string }
interface RescueJson { issued: boolean; issuedAt: string | null; remainingBackup: number; resetAvailable: boolean }
interface PrincipalJson { username: string; displayName: string }

/** 登入進行到哪一步（只在這個分頁的記憶體裡）。 */
let enrolling = false
let resetStarted = false

let rescue: RescueStatus = { issued: false, remainingBackup: 0, resetAvailable: false }

function toRescue(j: RescueJson): RescueStatus {
  return { issued: j.issued, issuedAt: j.issuedAt ?? undefined, remainingBackup: j.remainingBackup, resetAvailable: j.resetAvailable }
}

async function refreshRescue() {
  try {
    rescue = toRescue(await request<unknown>('GET', '/admin/rescue') as RescueJson)
  } catch {
    /* 只是提醒用的資料，取不到不影響登入 */
  }
}

function session(p: PrincipalJson, loginMethod?: AdminSession['loginMethod']): AdminSession {
  return { username: p.username, displayName: p.displayName, loginAt: new Date().toISOString(), ip: '', ...(loginMethod ? { loginMethod } : {}) }
}

const factorBody = (code: string, factor: SecondFactor) => (factor === 'backup-code' ? { backupCode: code } : { code })

/** 使用者看得懂的訊息（後端的錯誤訊息本來就是給人看的）。其他錯誤照丟。 */
function userError(e: unknown): never {
  if (e instanceof ApiError) throw new PasswordError(e.message, e.code === 'PASSWORD_INVALID')
  throw e
}

/** 登入中途的失敗：鎖定要回解鎖時間，其餘讓畫面顯示固定文字（或後端說明）。 */
function loginFailure(e: unknown): LoginFailure {
  if (!(e instanceof ApiError)) throw e
  if (e.code === 'ACCOUNT_LOCKED' && e.lockedUntil) return { ok: false, reason: 'locked', lockedUntil: e.lockedUntil }
  const plain = e.code === 'INVALID_CREDENTIALS' || e.code === 'INVALID_CODE' || e.code === 'INVALID_RESET_CODE'
  return { ok: false, reason: 'invalid', ...(plain ? {} : { message: e.message }) }
}

export const auth: Auth = {
  async restoreSession() {
    try {
      const r = await request<PrincipalJson & { rescue: RescueJson }>('GET', '/admin/session')
      rescue = toRescue(r.rescue)
      return session(r)
    } catch (e) {
      if (e instanceof ApiError) return null
      throw e
    }
  },

  async login(username, password): Promise<LoginResult> {
    resetStarted = false
    try {
      const r = await request<{ next: 'verify' | 'enroll'; secret?: string; otpauth?: string }>('POST', '/admin/login', { username, password })
      enrolling = r.next === 'enroll'
      if (r.next === 'enroll') return { ok: true, next: 'enroll', secret: r.secret ?? '', otpauth: r.otpauth ?? '' }
      return { ok: true, next: 'verify' }
    } catch (e) {
      return loginFailure(e)
    }
  },

  async startPasswordReset(username, resetCode) {
    enrolling = false
    try {
      await request('POST', '/admin/password-reset', { username, resetCode })
      resetStarted = true
      return { ok: true, next: 'verify' }
    } catch (e) {
      return loginFailure(e)
    }
  },

  /**
   * 第二道驗證。首次綁定驗證器與忘記密碼，後端都要驗證碼與新密碼一起送（成功才作廢初始密碼或重設碼），
   * 所以畫面先收新密碼，最後這一步連同驗證碼一次送出：驗證碼只在輸入的當下有效，不能放著等。
   */
  async completeLogin(code, factor = 'totp', newPassword): Promise<CompleteLoginResult> {
    if ((enrolling || resetStarted) && !newPassword) throw new PasswordError(enrolling ? '首次綁定驗證器要同時設定自己的新密碼' : '請先設定新密碼')
    try {
      const r = await request<PrincipalJson & { rescueKit?: KitJson; usedBackupCode?: boolean }>('POST', '/admin/login/verify', {
        ...factorBody(code, enrolling ? 'totp' : factor),
        ...(enrolling || resetStarted ? { newPassword } : {}),
      })
      markLogin()
      const viaReset = resetStarted
      enrolling = false
      resetStarted = false
      await refreshRescue()
      return { ok: true, session: session(r, viaReset ? 'reset-code' : r.usedBackupCode ? 'backup-code' : undefined), rescueKit: r.rescueKit }
    } catch (e) {
      return loginFailure(e)
    }
  },

  /** prod 的忘記密碼在 completeLogin 一次完成，用不到這一步。 */
  async finishPasswordReset() {
    throw new PasswordError('流程已中斷，請從「忘記密碼」重新開始')
  },

  async keepAlive() {
    await request('GET', '/admin/session')
  },

  lockedUntil: currentLock,

  async logout() {
    try {
      await request('POST', '/admin/logout')
    } catch {
      /* 已經登出或鎖定時後端會拒絕，畫面照樣回到登入頁 */
    }
    rescue = { issued: false, remainingBackup: 0, resetAvailable: false }
  },

  async changePassword(_session, current, next) {
    try {
      await request('POST', '/admin/password', { current, next })
      // 後端作廢這個帳號所有的登入狀態並換發新的 cookie，等於重新登入；換之前送出的背景請求晚到回 401，不能把人踢回登入頁
      markLogin()
    } catch (e) {
      userError(e)
    }
  },

  rescueStatus: () => rescue,

  async regenerateRescueKit(_session, password, code, factor): Promise<RescueKit> {
    try {
      const r = await request<{ rescueKit: KitJson }>('POST', '/admin/rescue/regenerate', { password, ...factorBody(code, factor) })
      await refreshRescue()
      return r.rescueKit
    } catch (e) {
      return userError(e)
    }
  },

  async startMfaReset(_session, password, code, factor) {
    try {
      const r = await request<{ secret: string; otpauth: string }>('POST', '/admin/mfa/start', { password, ...factorBody(code, factor) })
      return { secret: r.secret, otpauth: r.otpauth, via: '' }
    } catch (e) {
      return userError(e)
    }
  },

  async finishMfaReset(_session, _secret, code): Promise<RescueKit> {
    try {
      const r = await request<{ rescueKit: KitJson }>('POST', '/admin/mfa/finish', { code })
      markLogin()   // 同改密碼：後端換發新的 cookie
      await refreshRescue()
      return r.rescueKit
    } catch (e) {
      return userError(e)
    }
  },
}
